package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.core.crypto.sha256
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * A small file that is always either the old version or the new one, never half of each. The version
 * before is kept as a spare, and each copy carries a checksum, so damage is noticed and survived.
 */
class DurableFile(private val file: File) {
    private val spare = File(file.path + ".old")
    private val draft = File(file.path + ".new")

    sealed interface Read {
        data object Missing : Read

        /** [recovered] is true when the main copy was damaged and the spare was used. */
        class Found(val content: ByteArray, val recovered: Boolean) : Read

        /** Something was saved here, but neither copy can be read. */
        data object Damaged : Read
    }

    fun read(): Read {
        val main = readCopy(file)
        if (main != null) return Read.Found(main, recovered = false)
        val old = readCopy(spare)
        if (old != null) return Read.Found(old, recovered = true)
        return if (file.exists() || spare.exists()) Read.Damaged else Read.Missing
    }

    @Throws(IOException::class)
    fun write(content: ByteArray) {
        val parent = checkNotNull(file.parentFile)
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("cannot create folder")
        FileOutputStream(draft).use {
            it.write(sha256(content))
            it.write(content)
            it.flush()
            it.fd.sync()
        }
        // Only a readable copy may become the spare, or damage would push out the last good version.
        if (readCopy(file) != null) Files.move(file.toPath(), spare.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        Files.move(draft.toPath(), file.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
    }

    fun delete(): Boolean {
        val copies = listOf(draft, spare, file)
        copies.forEach { it.delete() }
        return copies.none { it.exists() }
    }

    private fun readCopy(copy: File): ByteArray? {
        if (!copy.isFile) return null
        return try {
            val bytes = copy.readBytes()
            if (bytes.size < HASH_BYTES) return null
            val content = bytes.copyOfRange(HASH_BYTES, bytes.size)
            content.takeIf { sha256(it).contentEquals(bytes.copyOf(HASH_BYTES)) }
        } catch (e: IOException) {
            Logs.warn("could not read a saved file", e)
            null
        }
    }

    private companion object {
        const val HASH_BYTES = 32
    }
}
