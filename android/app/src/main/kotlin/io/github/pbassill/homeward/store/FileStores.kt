package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.contract.ValueStore
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.randomBytes
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/**
 * [Stores] as JSON files. Files in the private area are sealed with a data key, which is itself wrapped
 * by the Keystore, so a copy of the files is useless on another device.
 */
class FileStores(
    private val deviceDir: File,
    private val privateDir: File,
    private val vault: KeyVault,
    private val problems: Problems,
) : Stores {
    private val open = LinkedHashMap<String, FileValueStore<*>>()
    private var dataKey: ByteArray? = null

    override fun <T> open(name: String, area: StoreArea, serializer: KSerializer<T>, default: T): ValueStore<T> =
        synchronized(this) {
            require(validName.matches(name)) { "bad store name" }
            val existing = open[name]
            if (existing != null) {
                check(existing.area == area) { "$name is already open in another area" }
                @Suppress("UNCHECKED_CAST")
                return existing as ValueStore<T>
            }
            val dir = if (area == StoreArea.DEVICE) deviceDir else privateDir
            val store = FileValueStore(name, area, DurableFile(File(dir, "$name.store")), serializer, default)
            open[name] = store
            if (area == StoreArea.DEVICE || dataKey != null) store.load()
            return store
        }

    /** Call once the user has unlocked the phone. Safe to repeat. Returns false if the private area cannot be used. */
    fun unlock(): Boolean = synchronized(this) {
        if (dataKey != null) return true
        dataKey = loadDataKey() ?: return false
        open.values.filter { it.area == StoreArea.PRIVATE }.forEach { it.load() }
        true
    }

    /**
     * Deletes every saved value and the key to them. Used when leaving a family. Call [unlock] again
     * before opening the private area.
     */
    fun eraseAll(): Boolean = synchronized(this) {
        dataKey = null
        val gone = open.values.map { it.erase() } + dataKeyFile.delete()
        val files = listOf(deviceDir, privateDir).flatMap { dir -> dir.listFiles { f -> f.isFile && ".store" in f.name }.orEmpty().toList() }
        (gone + files.map { it.delete() }).all { it }
    }

    private val dataKeyFile get() = DurableFile(File(privateDir, "data-key"))

    private fun loadDataKey(): ByteArray? = try {
        savedDataKey() ?: randomBytes(AesGcm.KEY_BYTES).also { dataKeyFile.write(vault.wrap(it)) }
    } catch (e: IOException) {
        noDataKey(e)
    } catch (e: GeneralSecurityException) {
        noDataKey(e)
    } catch (e: ProviderException) {
        noDataKey(e)
    }

    /** Null if there is none, or if nobody could ever read it again. A failure that may pass is thrown. */
    private fun savedDataKey(): ByteArray? = when (val read = dataKeyFile.read()) {
        is DurableFile.Read.Found -> try {
            vault.unwrap(read.content)
        } catch (e: ProtocolException) {
            Logs.warn("the saved data key is unusable", e)
            problems.set(StatusProblem.STORAGE_DAMAGED, true)
            null
        }
        DurableFile.Read.Damaged -> null.also { problems.set(StatusProblem.STORAGE_DAMAGED, true) }
        DurableFile.Read.Missing -> null
    }

    private fun noDataKey(e: Exception): ByteArray? {
        Logs.warn("the data key is not available", e)
        problems.set(StatusProblem.KEYS_UNAVAILABLE, true)
        return null
    }

    private inner class FileValueStore<T>(
        private val name: String,
        val area: StoreArea,
        private val file: DurableFile,
        private val serializer: KSerializer<T>,
        private val default: T,
    ) : ValueStore<T> {
        private val state = MutableStateFlow(default)
        private val isReady = MutableStateFlow(false)
        private val lock = Mutex()
        override val value = state.asStateFlow()
        override val ready = isReady.asStateFlow()

        fun load() {
            val read = file.read()
            state.value = when (read) {
                DurableFile.Read.Missing -> default
                DurableFile.Read.Damaged -> default.also { problems.set(StatusProblem.STORAGE_DAMAGED, true) }
                is DurableFile.Read.Found -> decode(read.content) ?: default.also { problems.set(StatusProblem.STORAGE_DAMAGED, true) }
            }
            if (read is DurableFile.Read.Found && read.recovered) Logs.warn("used the spare copy of $name")
            isReady.value = true
        }

        override suspend fun update(change: (T) -> T): Boolean = lock.withLock {
            check(isReady.value) { "$name cannot be changed before the first unlock" }
            val next = change(state.value)
            if (next == state.value) return true
            state.value = next
            withContext(Dispatchers.IO) { save(next) }
        }

        private fun save(next: T): Boolean = try {
            file.write(encode(next))
            problems.set(StatusProblem.STORAGE_LOW, false)
            true
        } catch (e: IOException) {
            Logs.warn("could not save $name", e)
            problems.set(StatusProblem.STORAGE_LOW, true)
            false
        }

        fun erase(): Boolean {
            if (area == StoreArea.PRIVATE) isReady.value = false
            state.value = default
            return file.delete()
        }

        private fun encode(next: T): ByteArray {
            val json = HomewardJson.encodeToString(serializer, next).toByteArray()
            if (area == StoreArea.DEVICE) return json
            val nonce = AesGcm.newNonce()
            return nonce + AesGcm.seal(checkNotNull(dataKey), nonce, name.toByteArray(), json)
        }

        private fun decode(content: ByteArray): T? = try {
            val json = if (area == StoreArea.DEVICE) content else unseal(content)
            HomewardJson.decodeFromString(serializer, json.decodeToString())
        } catch (e: IllegalArgumentException) {
            Logs.warn("could not read $name", e)
            null
        } catch (e: ProtocolException) {
            Logs.warn("could not unseal $name", e)
            null
        }

        private fun unseal(content: ByteArray): ByteArray {
            if (content.size < AesGcm.NONCE_BYTES) throw ProtocolException("sealed file is too short")
            val nonce = content.copyOf(AesGcm.NONCE_BYTES)
            return AesGcm.open(checkNotNull(dataKey), nonce, name.toByteArray(), content.copyOfRange(nonce.size, content.size))
        }
    }

    private companion object {
        val validName = Regex("[a-z0-9-]+")
    }
}
