package io.github.pbassill.homeward.parent

import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Two warnings about a child's phone go away when somebody holding it says so: that no recovery code has been saved,
 * and that nobody has checked the website list. A child could do that too, so the parents are told each time.
 */
class SettledWarnings(private val graph: Graph, private val tell: (child: Peer, warning: StatusProblem) -> Unit) {
    private val open = graph.stores.open(
        "parent-open-warnings", StoreArea.PRIVATE, MapSerializer(String.serializer(), SetSerializer(String.serializer())), emptyMap(),
    )

    /** Call once the phone has been unlocked. Never returns. */
    suspend fun run() = combine(graph.peerStates.states, graph.family.info) { states, family -> states to family }
        .collect { (states, family) ->
            if (family?.self?.role != Role.PARENT) return@collect
            for (child in family.children) {
                val now = states[child.id]?.status?.problems?.filterTo(HashSet()) { it in watched } ?: continue
                val before = open.value.value[child.id]
                if (before == now) continue
                // Nothing is known of what a phone said before its first word.
                before?.minus(now)?.forEach { tell(child, StatusProblem.valueOf(it)) }
                open.update { it + (child.id to now) }
            }
        }

    private companion object {
        val watched = setOf(StatusProblem.RECOVERY_CODE_NOT_SAVED.name, StatusProblem.WEB_FILTER_UNCONFIRMED.name)
    }
}
