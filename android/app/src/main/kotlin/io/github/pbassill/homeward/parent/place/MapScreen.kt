package io.github.pbassill.homeward.parent.place

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.parent.Choice
import io.github.pbassill.homeward.parent.CrashGuard
import io.github.pbassill.homeward.parent.Guarded
import io.github.pbassill.homeward.parent.childrenOfFamily
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.parent.peerName
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.SectionTitle

/** Dots for up to four children, dark enough to stand out on the map. */
private val colours = listOf(0xFFB3261E, 0xFF1F4E79, 0xFF6A1B9A, 0xFF9A5B00).map { it.toInt() }

@Composable
fun MapScreen() {
    val graph = LocalGraph.current
    val children = childrenOfFamily()
    val states by graph.peerStates.states.collectAsStateWithLifecycle()
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val child = children.firstOrNull { it.id == chosen } ?: children.firstOrNull()
    KeepWatching(children.map { it.id })

    Page(stringResource(R.string.parent_map_tab)) {
        if (child == null) {
            Body(stringResource(R.string.parent_no_children))
            return@Page
        }
        fun colourOf(id: String) = colours[children.indexOfFirst { it.id == id }.coerceAtLeast(0) % colours.size]
        if (children.size > 1) {
            Choice(children.map { it.id to peerName(it) }, child.id, colourOf = { Color(colourOf(it)) }) { chosen = it }
        }
        val places = children.mapNotNull { peer ->
            states[peer.id]?.location?.let { MapPlace(peer.id, peerName(peer), it, colourOf(peer.id)) }
        }
        if (places.isNotEmpty()) {
            Guarded(parentParts().crashGuard, CrashGuard.MAP, stringResource(R.string.parent_map_stopped)) {
                FamilyMap(places, child.id)
            }
        }
        ChildPlace(child, states[child.id])
        Body(stringResource(R.string.parent_map_privacy))
    }
}

@Composable
private fun ChildPlace(child: Peer, state: PeerState?) {
    SectionTitle(peerName(child))
    val sighting = state?.sighting
    if (sighting == null) {
        Notice(stringResource(R.string.parent_map_no_place))
    } else {
        PlaceTabs(sighting)
        Fact(stringResource(R.string.parent_battery), stringResource(R.string.parent_percent, sighting.loc.battery))
    }
}

/** While this is on screen, the children's phones send their positions often. */
@Composable
private fun KeepWatching(children: List<String>) {
    val graph = LocalGraph.current
    val owner = LocalLifecycleOwner.current
    val lease = remember(graph) { WatchLease(graph.link, graph.clock) }
    LaunchedEffect(children, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { lease.keep(children) }
    }
}
