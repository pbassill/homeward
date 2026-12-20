package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.flow.StateFlow

/** One phone in the family. [name] is null before the first unlock after a reboot, because names are sealed. */
data class Peer(val id: String, val role: Role, val name: String?)

/**
 * A phone that came into the family or left it, kept until somebody here has seen it.
 *
 * @property by the phone of the parent who signed the change.
 * @property at by the clock of that phone.
 */
data class FamilyChange(val phone: Peer, val added: Boolean, val by: Peer, val at: Long)

/**
 * @property others every phone in the verified roster except this one.
 * @property joinedAt when this phone joined, by the relay's clock. Null until it has first logged in.
 */
data class FamilyInfo(
    val family: String,
    val self: Peer,
    val others: List<Peer>,
    val rosterVersion: Long,
    val relayUrl: String,
    val joinedAt: Long? = null,
    val changes: List<FamilyChange> = emptyList(),
) {
    val everyone: List<Peer> get() = listOf(self) + others
    val children: List<Peer> get() = everyone.filter { it.role == Role.CHILD }
    val parents: List<Peer> get() = everyone.filter { it.role == Role.PARENT }

    fun peer(id: String): Peer? = everyone.firstOrNull { it.id == id }
}

interface Family {
    /** Null until this phone is paired. Readable before the first unlock, apart from names. */
    val info: StateFlow<FamilyInfo?>

    /** Takes a phone out of the family. Parent phones only. Throws [PairingException]. */
    suspend fun remove(peerId: String)

    /** Somebody has seen these [FamilyInfo.changes], so they need not be shown any more. */
    suspend fun acknowledge(changes: List<FamilyChange>)
}
