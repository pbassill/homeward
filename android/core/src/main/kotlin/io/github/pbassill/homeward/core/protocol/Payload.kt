package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.policy.Policy
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One location fix. Optional members are left out when the phone did not report them. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Loc(
    val lat: Double,
    val lon: Double,
    val acc: Double,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val alt: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val speed: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bearing: Double? = null,
    val at: Long,
    val src: String,
    val battery: Int,
) {
    fun isValid(): Boolean = lat in -90.0..90.0 && lon in -180.0..180.0 && acc >= 0 && at >= 0 && battery in 0..100

    /** Coordinates must never reach a log by accident. */
    override fun toString(): String = "Loc(src=$src)"
}

@Serializable
enum class FilterState {
    @SerialName("on") ON,
    @SerialName("off") OFF,
    @SerialName("blocked") BLOCKED,
}

/** The SOS that a phone is recording now. */
@Serializable
data class SosNow(val sosId: String, val drill: Boolean)

/**
 * What a child phone says about itself. [problems] holds [StatusProblem] codes as text, so that a
 * code from a newer version still reaches the parent.
 *
 * @property sos null if it is not recording an SOS.
 */
@Serializable
data class PhoneStatus(
    val at: Long,
    val policyVersion: Long,
    val filter: FilterState,
    val problems: List<String>,
    val battery: Int,
    val appVersion: String,
    val sos: SosNow? = null,
)

/** The plaintext of an envelope (PROTOCOL 6). Nothing here can start a microphone or camera. */
sealed interface Payload {
    val type: PayloadType

    @Serializable
    data class Broadcast(val text: String, val urgent: Boolean = false) : Payload {
        override val type get() = PayloadType.BROADCAST
        override fun toString() = "Broadcast(urgent=$urgent)"
    }

    /** [seen] is false when the phone has only saved the message, and true once somebody has opened it. */
    @Serializable
    data class BroadcastAck(val ref: String, val seen: Boolean = true) : Payload {
        override val type get() = PayloadType.BROADCAST_ACK
    }

    @Serializable
    data class SetPolicy(val policy: Policy) : Payload {
        override val type get() = PayloadType.POLICY
    }

    @Serializable
    data class PolicyCopy(val child: String, val policy: Policy) : Payload {
        override val type get() = PayloadType.POLICY_COPY
    }

    @Serializable
    data class CheckIn(val at: Long) : Payload {
        override val type get() = PayloadType.CHECKIN
    }

    @Serializable
    data class Watch(val until: Long) : Payload {
        override val type get() = PayloadType.WATCH

        /** When to stop, whatever the message says: never more than ten minutes from [now]. */
        fun leaseEnd(now: Long): Long = minOf(until, now + MAX_LEASE_MILLIS)

        companion object {
            const val MAX_LEASE_MILLIS = 10 * 60_000L
        }
    }

    @Serializable
    data class Location(val loc: Loc) : Payload {
        override val type get() = PayloadType.LOCATION
    }

    @Serializable
    data class LocationTrack(val loc: Loc) : Payload {
        override val type get() = PayloadType.LOCATION_TRACK
    }

    @Serializable
    data class Status(val status: PhoneStatus) : Payload {
        override val type get() = PayloadType.STATUS
    }

    @Serializable
    data class SosStart(val sosId: String, val startedAt: Long, val loc: Loc?, val drill: Boolean) : Payload {
        override val type get() = PayloadType.SOS_START
    }

    @Serializable
    data class SosLocation(val sosId: String, val loc: Loc) : Payload {
        override val type get() = PayloadType.SOS_LOCATION
    }

    @Serializable
    data class SosSafe(val sosId: String) : Payload {
        override val type get() = PayloadType.SOS_SAFE
    }

    @Serializable
    data class SosSeen(val sosId: String) : Payload {
        override val type get() = PayloadType.SOS_SEEN
    }

    @Serializable
    data class SosEnd(val sosId: String, val endedAt: Long) : Payload {
        override val type get() = PayloadType.SOS_END
    }
}
