package io.github.pbassill.homeward.device

import android.content.Context
import io.github.pbassill.homeward.SystemClock
import io.github.pbassill.homeward.contract.AddPhoneState
import io.github.pbassill.homeward.contract.DeviceOwnership
import io.github.pbassill.homeward.contract.MediaDownload
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.contract.Pairing
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.PrivateKeySigner
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.EnvelopeCrypto
import io.github.pbassill.homeward.core.protocol.Header
import io.github.pbassill.homeward.core.protocol.ParsedPayload
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadCodec
import io.github.pbassill.homeward.core.protocol.Permissions
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.link.Connection
import io.github.pbassill.homeward.link.MediaReader
import io.github.pbassill.homeward.link.RelayApi
import io.github.pbassill.homeward.link.Sessions
import io.github.pbassill.homeward.pairing.PairingManager
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.FileStores
import io.github.pbassill.homeward.store.KeyVault
import io.github.pbassill.homeward.store.ProblemBoard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Somebody else's phone in the same family, with the app's own classes for pairing, the relay, sealing and recordings,
 * but no screens, siren or guard. There is only one emulator, so it lives in the same process, in files of its own,
 * and a later step finds it again there.
 */
internal class OtherPhone(context: Context, name: String, scope: CoroutineScope) {
    private val dir = File(context.filesDir, "other-phones/$name")
    private val vault = PlainVault(File(dir, "signing-key"))
    private val problems = ProblemBoard()
    private val stores = FileStores(File(dir, "device"), File(dir, "private"), vault, problems).also { check(it.unlock()) }
    private val family = FamilyStore(stores, problems, scope)
    private val me get() = checkNotNull(family.identity.value) { "this phone is not paired" }

    private val connection by lazy {
        val api = RelayApi(me.relayUrl)
        Connection(api, Sessions(api, me.family, me.device, vault.signer, SystemClock))
    }

    val pairing: Pairing = PairingManager(
        family,
        vault,
        // This one is not under test. Whether the emulator itself is Device Owner, the real app asks Android.
        object : DeviceOwnership {
            override fun isDeviceOwner() = true
        },
        SystemClock,
        allowLoopbackHttp = true,
        newApi = ::RelayApi,
        connection = { connection },
        refreshRoster = {},
        wipe = { family.forget() },
    )
    val recordings: MediaDownload = MediaReader(family) { connection }

    val child: String get() = me.roster.devices.single { it.role == Role.CHILD }.id

    /** For run.py, which has no keys. It is good for an hour. */
    suspend fun token(): String = connection.sessions.with { it }

    /** Says [payload] without sending it. run.py posts it later, when the app has nobody to help it. */
    fun seal(payload: Payload, to: String): Envelope {
        check(Permissions.maySay(me.role, payload.type, to)) { "this phone may not say that" }
        val keys = checkNotNull(family.contentKeys())
        val header = Header(me.family, me.device, to, Permissions.retainFor(payload), SystemClock.now())
        val plain = PayloadCodec.encode(payload)
        return if (to == Address.PARENTS) {
            EnvelopeCrypto.sealToParents(header, plain, keys.parents.public, vault.signer)
        } else {
            EnvelopeCrypto.sealWithFamilyKey(header, plain, checkNotNull(keys.familyKey), vault.signer)
        }
    }

    /** Everything that the relay holds for this phone, after the checks in PROTOCOL 4.3 that matter here. */
    suspend fun received(): List<Payload> {
        val keys = checkNotNull(family.contentKeys())
        val all = ArrayList<Payload>()
        var after = 0L
        while (true) {
            val page = connection.sessions.with { page(it, after) }
            for (envelope in page.items.map { it.envelope }) {
                val from = checkNotNull(me.roster.device(envelope.from)) { "the sender is not in the family" }
                check(EnvelopeCrypto.verify(envelope, from.publicKey())) { "the signature is wrong" }
                val said = PayloadCodec.decode(EnvelopeCrypto.open(envelope, keys), envelope.ts)
                all += (said as ParsedPayload.Known).payload
            }
            if (page.items.isEmpty()) return all
            after = checkNotNull(page.next)
        }
    }

    /** What the relay itself sees of a recording. */
    suspend fun sealedBytes(item: MediaItem): ByteArray =
        connection.sessions.with { connection.api.getMedia(it, item.sosId, item.device, item.track.wire, item.seq) }

    private suspend fun page(token: String, after: Long): Page = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${me.relayUrl}/v1/envelopes?after=$after&limit=200").header("Authorization", "Bearer $token")
        OkHttpClient().newCall(request.build()).execute().use {
            check(it.code == 200) { "the relay said ${it.code}" }
            HomewardJson.decodeFromString(Page.serializer(), it.body.string())
        }
    }

    @Serializable
    private data class Item(val envelope: Envelope)

    @Serializable
    private data class Page(val items: List<Item>, val next: Long? = null)
}

/** Shows a code on this phone, and lets [scan] read it, as the two people would. */
internal suspend fun Pairing.add(role: Role, name: String, scan: suspend (code: String) -> Unit): Unit = coroutineScope {
    var added = false
    addPhone(role, name).collect { state ->
        when (state) {
            is AddPhoneState.ShowCode -> launch { scan(state.qrText) }
            is AddPhoneState.Added -> added = true
            is AddPhoneState.Failed -> throw AssertionError("pairing failed: ${state.error}")
        }
    }
    check(added) { "pairing stopped early" }
}

/** Keys in an ordinary file. They protect nothing: they belong to a phone that exists only in this test. */
private class PlainVault(private val file: File) : KeyVault {
    override fun createSigningKey(): String {
        val pair = P256.generate()
        file.parentFile?.mkdirs()
        file.writeText(B64u.encode(P256.encodePrivate(pair.private)))
        return B64u.encode(P256.encodePublic(pair.public))
    }

    override val signer = Signer { message ->
        PrivateKeySigner(P256.decodePrivate(checkNotNull(B64u.decode(file.readText())))).sign(message)
    }

    override fun wrap(plain: ByteArray) = plain.copyOf()

    override fun unwrap(wrapped: ByteArray) = wrapped.copyOf()

    override fun deleteAll() {
        file.delete()
    }
}
