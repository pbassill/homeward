package io.github.pbassill.homeward.parent

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.parent.internet.PolicyBook
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer

/**
 * PROTOCOL 4.1: when a parent has joined or left, each parent's phone sends again in its own name what the family must
 * not lose. A new parent has none of it, and everything that a removed phone sent is dropped, even what is still on
 * its way.
 */
class ParentsChange(private val graph: Graph, private val policies: PolicyBook) {
    private val sharedWith = graph.stores.open("parent-shared-with", StoreArea.PRIVATE, SetSerializer(String.serializer()).nullable, null)

    /** Call once the phone has been unlocked. Never returns. */
    suspend fun run() = graph.family.info
        .mapNotNull { info -> info?.takeIf { it.self.role == Role.PARENT }?.parents?.mapTo(sortedSetOf()) { it.id }?.toSet() }
        .distinctUntilChanged()
        .collectLatest { parents ->
            val before = sharedWith.value.value
            if (before == parents) return@collectLatest
            // Null on a phone that has only just joined, which has nothing to give.
            if (before != null) while (!sendAgain()) delay(AGAIN_MILLIS)
            sharedWith.update { parents }
        }

    private suspend fun sendAgain(): Boolean = try {
        policies.sendAgain()
        graph.alerts.shareEnds()
        true
    } catch (e: IllegalStateException) {
        Logs.warn("the family's rules could not be sent again yet", e)
        false
    }

    companion object {
        const val AGAIN_MILLIS = 60_000L
    }
}
