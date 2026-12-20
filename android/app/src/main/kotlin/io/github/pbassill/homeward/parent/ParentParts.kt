package io.github.pbassill.homeward.parent

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import io.github.pbassill.homeward.alert.AlarmSiren
import io.github.pbassill.homeward.alert.AlertCentre
import io.github.pbassill.homeward.alert.AlertNotices
import io.github.pbassill.homeward.alert.Siren
import io.github.pbassill.homeward.alert.recording.EvidenceJobs
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.relayNow
import io.github.pbassill.homeward.parent.internet.Draft
import io.github.pbassill.homeward.parent.internet.PolicyBook
import io.github.pbassill.homeward.parent.place.What3Words
import io.github.pbassill.homeward.parent.place.WordsFinder
import io.github.pbassill.homeward.ui.LocalGraph
import kotlinx.serialization.Serializable

/**
 * Settings of this parent phone. Kept in the private area, because of the key.
 *
 * @property phrases quick phrases the parent has added.
 */
@Serializable
data class ParentSettings(val what3wordsKey: String? = null, val phrases: List<String> = emptyList()) {
    override fun toString(): String = "ParentSettings"
}

/**
 * What the parent's screens share for as long as the process runs. Everything the siren does not need is
 * made only when a screen first asks for it, so a fault there cannot stop an alert.
 */
class ParentParts private constructor(val app: Context, val graph: Graph, siren: Siren) {
    val alertNotices = AlertNotices(app, graph.family, graph.clock)
    val alerts = AlertCentre(graph, siren, alertNotices)

    val messageNotices by lazy { MessageNotices(app, graph.family, graph.clock, graph::relayNow) }
    val policies by lazy { PolicyBook(graph.stores, graph.family, graph.link, graph.peerStates, graph.clock) }
    val settings by lazy { graph.stores.open("parent-settings", StoreArea.PRIVATE, ParentSettings.serializer(), ParentSettings()) }
    val words by lazy { WordsFinder(graph.clock, What3Words()::wordsAt) }
    val crashGuard by lazy { CrashGuard(graph.stores, graph.scope) }
    /** Unsaved edits of the rules, by screen and children. */
    val drafts = HashMap<String, Draft>()
    val evidence by lazy { EvidenceJobs(app.contentResolver, graph) }

    companion object {
        /** The same parts for the same graph. */
        fun of(context: Context, graph: Graph, siren: (Context) -> Siren = ::AlarmSiren): ParentParts =
            graph.shared.once(ParentParts::class.java) {
                val app = context.applicationContext
                ParentParts(app, graph, siren(app))
            }
    }
}

@Composable
fun parentParts(): ParentParts = ParentParts.of(LocalContext.current, LocalGraph.current)
