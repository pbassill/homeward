package io.github.pbassill.homeward.alert.recording

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.LinkException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

sealed interface ExportState {
    data class Working(val done: Int, val total: Int) : ExportState
    data class Finished(val report: ExportReport) : ExportState
    data object Offline : ExportState
    data object Refused : ExportState

    /** The place the parent chose could not be written to. */
    data object CannotWrite : ExportState
}

/** Saves recordings where the parent chooses. It carries on if the screen is left. */
class EvidenceJobs(private val files: ContentResolver, private val graph: Graph) {
    private val states = MutableStateFlow(emptyMap<String, ExportState>())

    /** By SOS id. */
    val state = states.asStateFlow()

    fun save(sosId: String, device: String, alert: Alert?, to: Uri) {
        if (states.value[sosId] is ExportState.Working) return
        show(sosId, ExportState.Working(0, 0))
        graph.scope.launch { show(sosId, write(sosId, device, alert, to)) }
    }

    private suspend fun write(sosId: String, device: String, alert: Alert?, to: Uri): ExportState {
        val failure = try {
            val out = files.openOutputStream(to, "wt") ?: throw IOException("no stream")
            val report = out.use {
                EvidenceExport(graph.mediaDownload).write(sosId, device, alert, it) { done, total ->
                    show(sosId, ExportState.Working(done, total))
                }
            }
            return ExportState.Finished(report)
        } catch (e: LinkException) {
            Logs.warn("the recordings could not be saved", e)
            if (e.reason == LinkException.Reason.OFFLINE) ExportState.Offline else ExportState.Refused
        } catch (e: IOException) {
            Logs.warn("the recordings could not be written", e)
            ExportState.CannotWrite
        } catch (e: SecurityException) {
            Logs.warn("the recordings could not be written", e)
            ExportState.CannotWrite
        }
        discard(to)
        return failure
    }

    /** Half a file looks like a whole one. */
    private fun discard(uri: Uri) {
        try {
            DocumentsContract.deleteDocument(files, uri)
        } catch (e: Exception) {
            // Some places cannot delete, and say so in many ways. The parent has been told it failed.
            Logs.warn("the unfinished file could not be deleted", e)
        }
    }

    private fun show(sosId: String, state: ExportState) = states.update { it + (sosId to state) }
}
