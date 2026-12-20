package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.crypto.sha256
import io.github.pbassill.homeward.core.protocol.Audience.ALL
import io.github.pbassill.homeward.core.protocol.Audience.CHILDREN
import io.github.pbassill.homeward.core.protocol.Audience.DEVICE
import io.github.pbassill.homeward.core.protocol.Audience.PARENTS

enum class Audience {
    ALL, PARENTS, CHILDREN, DEVICE;

    companion object {
        fun of(to: String): Audience = when (to) {
            Address.ALL -> ALL
            Address.PARENTS -> PARENTS
            Address.CHILDREN -> CHILDREN
            else -> DEVICE
        }
    }
}

/** Who may send each payload, and to whom: the table in PROTOCOL 6. */
enum class PayloadType(val wire: String, val senders: Set<Role>, val audiences: Set<Audience>) {
    BROADCAST("broadcast", setOf(Role.PARENT), setOf(ALL, CHILDREN, DEVICE)),
    BROADCAST_ACK("broadcast.ack", setOf(Role.PARENT, Role.CHILD), setOf(PARENTS)),
    POLICY("policy", setOf(Role.PARENT), setOf(DEVICE)),
    POLICY_COPY("policy.copy", setOf(Role.PARENT), setOf(PARENTS)),
    CHECKIN("checkin", setOf(Role.CHILD), setOf(PARENTS)),
    WATCH("watch", setOf(Role.PARENT), setOf(DEVICE)),
    LOCATION("location", setOf(Role.CHILD), setOf(PARENTS)),
    LOCATION_TRACK("location.track", setOf(Role.CHILD), setOf(PARENTS)),
    STATUS("status", setOf(Role.CHILD), setOf(PARENTS)),
    SOS_START("sos.start", setOf(Role.CHILD), setOf(PARENTS)),
    SOS_LOCATION("sos.location", setOf(Role.CHILD), setOf(PARENTS)),
    SOS_SAFE("sos.safe", setOf(Role.CHILD), setOf(PARENTS)),
    SOS_SEEN("sos.seen", setOf(Role.PARENT), setOf(PARENTS)),
    SOS_END("sos.end", setOf(Role.PARENT), setOf(DEVICE, PARENTS));

    val isSos: Boolean get() = wire.startsWith("sos.")

    companion object {
        fun of(wire: String): PayloadType? = entries.firstOrNull { it.wire == wire }
    }
}

object Permissions {
    /** PROTOCOL 4.2: what a role may address, and with which key. The relay checks this too. */
    fun maySend(role: Role, to: String, key: String): Boolean = when (role) {
        Role.PARENT -> key == SealKey.F.name || (key == SealKey.P.name && to == Address.PARENTS)
        Role.CHILD -> key == SealKey.P.name && to == Address.PARENTS
    }

    /** PROTOCOL 6: what a role may say, and to whom. Only receivers can check this. */
    fun maySay(role: Role, type: PayloadType, to: String): Boolean = role in type.senders && Audience.of(to) in type.audiences

    /** How the relay should keep this payload. */
    fun retainFor(payload: Payload): String = when (payload) {
        is Payload.SetPolicy -> Retain.latest("policy")
        is Payload.PolicyCopy -> Retain.latest("policy." + policySlot(payload.child))
        is Payload.Watch, is Payload.LocationTrack -> Retain.LIVE
        is Payload.Location -> Retain.latest("location")
        is Payload.Status -> Retain.latest("status")
        else -> Retain.QUEUE
    }

    private fun policySlot(child: String): String =
        sha256(child.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
}
