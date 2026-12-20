package io.github.pbassill.homeward.sos

/** How often to send the child's place during an SOS. */
object TrackRules {
    private const val CONNECTED_MILLIS = 3_000L
    private const val MOVING_MILLIS = 10_000L
    private const val STILL_MILLIS = 30_000L
    private const val MOVED_METRES = 25.0

    /**
     * With no connection every point is saved until there is one, perhaps for hours, so the path is thinned.
     *
     * @param sinceLast milliseconds since the last point was sent, or null if none has been.
     * @param movedMetres how far this point is from that one.
     */
    fun isDue(sinceLast: Long?, movedMetres: Double, connected: Boolean): Boolean =
        sinceLast == null || sinceLast >= interval(movedMetres, connected)

    private fun interval(movedMetres: Double, connected: Boolean): Long = when {
        connected -> CONNECTED_MILLIS
        movedMetres >= MOVED_METRES -> MOVING_MILLIS
        else -> STILL_MILLIS
    }
}
