package io.github.pbassill.homeward.location

import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.core.protocol.Loc
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** The decisions about location, without Android. */
object LocationRules {
    private const val IDLE_SEND_MILLIS = 10 * 60_000L
    private const val WATCHED_SEND_MILLIS = 60_000L
    private const val LIVE_MILLIS = 5_000L
    private const val MOVED_METRES = 100.0
    private const val OLD_FIX_MILLIS = 15_000L

    fun modeOf(sos: Boolean, watched: Boolean): LocationMode = when {
        sos -> LocationMode.SOS
        watched -> LocationMode.WATCHED
        else -> LocationMode.IDLE
    }

    /** Whether to replace the place the relay keeps for parents who are not looking right now. */
    fun shouldSave(previous: Loc?, sinceLast: Long?, next: Loc, watched: Boolean): Boolean {
        if (previous == null || sinceLast == null) return true
        if (sinceLast >= if (watched) WATCHED_SEND_MILLIS else IDLE_SEND_MILLIS) return true
        // Within its accuracy a phone seems to move while it lies on a table.
        return metresBetween(previous, next) >= maxOf(MOVED_METRES, previous.acc, next.acc)
    }

    /** Whether to send to a map that is open now. */
    fun shouldSendLive(sinceLast: Long?, watched: Boolean): Boolean = watched && (sinceLast == null || sinceLast >= LIVE_MILLIS)

    /** Two providers report in turn. A rough fix must not hide a good one from a moment ago. */
    fun isBetter(current: Loc?, next: Loc): Boolean {
        if (current == null || next.at - current.at >= OLD_FIX_MILLIS) return true
        // A clock that has been put back makes every later fix look old.
        if (current.at - next.at >= OLD_FIX_MILLIS) return true
        return next.acc <= current.acc * 3
    }
}

/** Along the surface of a round Earth, which is right to within half a per cent. */
fun metresBetween(a: Loc, b: Loc): Double {
    val lat1 = Math.toRadians(a.lat)
    val lat2 = Math.toRadians(b.lat)
    val h = sin((lat2 - lat1) / 2).pow(2) + cos(lat1) * cos(lat2) * sin(Math.toRadians(b.lon - a.lon) / 2).pow(2)
    return 2 * EARTH_RADIUS_METRES * asin(sqrt(h.coerceIn(0.0, 1.0)))
}

private const val EARTH_RADIUS_METRES = 6_371_000.0
