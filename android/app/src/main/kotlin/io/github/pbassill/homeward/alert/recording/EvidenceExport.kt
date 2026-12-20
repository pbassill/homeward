package io.github.pbassill.homeward.alert.recording

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.MediaDownload
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.core.protocol.MediaTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** @property missing segments the relay holds that could not be saved. */
data class ExportReport(val saved: Int, val missing: Int)

/**
 * Writes one SOS to a ZIP file: every recording as it was received, the places, and a list with the SHA-256
 * of each file. All times inside are UTC. The file is not encrypted, and the screen says so.
 */
class EvidenceExport(private val media: MediaDownload) {
    /** Throws [LinkException] if the recordings cannot be listed, or [java.io.IOException] if [out] fails. */
    suspend fun write(
        sosId: String,
        device: String,
        alert: Alert?,
        out: OutputStream,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ExportReport = withContext(Dispatchers.IO) {
        val items = media.list(sosId).filter { it.device == device }
        val contents = StringBuilder("file,recorded_at_utc,bytes,sha256\n")
        val lost = ArrayList<String>()
        ZipOutputStream(out).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            items.forEachIndexed { done, item ->
                onProgress(done, items.size)
                val name = nameOf(item)
                val bytes = open(item)
                if (bytes == null) {
                    lost += name
                } else {
                    zip.file(name, bytes)
                    contents.append("$name,${utc(item.startedAt)},${bytes.size},${sha256(bytes)}\n")
                }
            }
            zip.file("recordings.csv", contents.toString().toByteArray())
            if (alert != null) zip.file("places.csv", places(alert).toByteArray())
            zip.file("summary.txt", summary(sosId, alert, items.size - lost.size, lost).toByteArray())
        }
        onProgress(items.size, items.size)
        ExportReport(items.size - lost.size, lost.size)
    }

    private suspend fun open(item: MediaItem): ByteArray? {
        repeat(ATTEMPTS) { attempt ->
            if (attempt > 0) delay(RETRY_MILLIS)
            try {
                return media.open(item)
            } catch (e: LinkException) {
                Logs.warn("a segment could not be saved", e)
                if (e.reason == LinkException.Reason.DAMAGED || e.reason == LinkException.Reason.REFUSED) return null
            }
        }
        return null
    }

    private fun ZipOutputStream.file(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun places(alert: Alert): String = buildString {
        append("at_utc,latitude,longitude,accuracy_metres,source,battery_percent\n")
        alert.locations.forEach {
            // The source is text from the child's phone.
            val source = it.src.filter(Char::isLetterOrDigit)
            append("${utc(it.at)},${it.lat},${it.lon},${it.acc},$source,${it.battery}\n")
        }
    }

    private fun summary(sosId: String, alert: Alert?, saved: Int, lost: List<String>): String = buildString {
        appendLine("Homeward SOS record. All times are UTC.")
        appendLine("SOS id: $sosId")
        if (alert != null) {
            appendLine(if (alert.drill) "This was a drill." else "This was a real SOS.")
            appendLine("Started, by the child's phone: ${alert.startedAt?.let(::utc) ?: "not known"}")
            appendLine("First received by the relay: ${utc(alert.receivedAt)}")
            alert.safeAt?.let { appendLine("Child pressed I'm OK: ${utc(it)}") }
            appendLine("Ended by a parent: ${alert.endedAt?.let(::utc) ?: "not ended when this was saved"}")
        }
        appendLine("Recordings saved: $saved")
        appendLine("Recordings that could not be saved: ${lost.size}")
        lost.forEach { appendLine("  $it") }
    }

    private fun nameOf(item: MediaItem): String {
        val (kind, extension) = when (item.track) {
            MediaTrack.AV -> "video" to "mp4"
            MediaTrack.AUDIO -> "sound" to "m4a"
            MediaTrack.PHOTO -> "photo" to "jpg"
        }
        return "$kind-${item.seq.toString().padStart(5, '0')}-${fileTime.format(Instant.ofEpochMilli(item.startedAt))}.$extension"
    }

    private fun utc(millis: Long): String = Instant.ofEpochMilli(millis).toString()

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val RETRY_MILLIS = 2_000L
        private const val ATTEMPTS = 3
        private val fileTime = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    }
}
