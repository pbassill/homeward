package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.SosState
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException

/**
 * Saves the active SOS twice, in different ways. An empty marker file says in its own name that an SOS
 * is active, which needs no free blocks and cannot be half written. A [DurableFile] holds the details.
 * The marker decides: if the details are lost, the SOS resumes from the marker alone.
 */
class SosStateFile(private val dir: File, private val problems: Problems) : SosState {
    private val details = DurableFile(File(dir, "details"))
    private val state = MutableStateFlow(load())
    override val active = state.asStateFlow()

    override fun begin(sos: ActiveSos): Boolean = synchronized(this) {
        require(Ids.isValid(sos.sosId))
        state.value = sos
        val marked = saved { if (!markerOf(sos).createNewFile() && !markerOf(sos).exists()) throw IOException("no marker") }
        val detailed = saved { details.write(encode(sos)) }
        // The earlier one goes last. If the phone stops before that, the newest of the two is the one that counts.
        markers().filter { it != markerOf(sos) }.forEach { if (!it.delete()) Logs.warn("could not remove an earlier SOS") }
        marked || detailed
    }

    override fun update(sosId: String, change: (ActiveSos) -> ActiveSos): Boolean = synchronized(this) {
        val current = state.value?.takeIf { it.sosId == sosId } ?: return false
        val next = change(current).copy(sosId = current.sosId, startedAt = current.startedAt, drill = current.drill)
        state.value = next
        saved { details.write(encode(next)) }
    }

    override fun end(sosId: String): Boolean = synchronized(this) {
        if (state.value?.sosId != sosId) return false
        state.value = null
        val gone = details.delete() and markers().map { it.delete() || !it.exists() }.all { it }
        if (!gone) Logs.warn("could not remove the saved SOS")
        true
    }

    private fun load(): ActiveSos? {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) Logs.warn("could not create the SOS folder")
        val marker = markers().mapNotNull(::parse).maxByOrNull { it.startedAt }
        val read = details.read()
        val saved = (read as? DurableFile.Read.Found)?.let { decode(it.content) }
        if (read == DurableFile.Read.Damaged || (read is DurableFile.Read.Found && saved == null)) {
            problems.set(StatusProblem.STORAGE_DAMAGED, true)
        }
        return when {
            marker == null -> saved
            saved?.sosId == marker.sosId -> saved
            else -> marker
        }
    }

    private fun saved(write: () -> Unit): Boolean = try {
        write()
        true
    } catch (e: IOException) {
        Logs.warn("could not save the SOS state", e)
        problems.set(StatusProblem.STORAGE_LOW, true)
        false
    }

    private fun markers(): List<File> = dir.listFiles { file -> file.name.startsWith(MARKER) }.orEmpty().sortedBy { it.name }

    private fun markerOf(sos: ActiveSos) = File(dir, "$MARKER${sos.sosId}.${sos.startedAt}.${if (sos.drill) "drill" else "real"}")

    private fun parse(file: File): ActiveSos? {
        val parts = file.name.removePrefix(MARKER).split('.')
        if (parts.size != 3 || !Ids.isValid(parts[0])) return null
        return ActiveSos(parts[0], parts[1].toLongOrNull() ?: return null, drill = parts[2] == "drill")
    }

    private fun encode(sos: ActiveSos) = HomewardJson.encodeToString(ActiveSos.serializer(), sos).toByteArray()

    private fun decode(content: ByteArray): ActiveSos? = try {
        HomewardJson.decodeFromString(ActiveSos.serializer(), content.decodeToString()).takeIf { Ids.isValid(it.sosId) }
    } catch (e: IllegalArgumentException) {
        Logs.warn("could not read the saved SOS", e)
        null
    }

    private companion object {
        const val MARKER = "active."
    }
}
