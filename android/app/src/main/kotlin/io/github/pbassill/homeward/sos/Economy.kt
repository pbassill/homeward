package io.github.pbassill.homeward.sos

/**
 * How hard the phone is finding it.
 *
 * @property heat one of Android's `PowerManager.THERMAL_STATUS_*` values, from 0 (cool) to 6 (shutting down).
 * @property battery in per cent.
 */
data class Strain(val heat: Int = 0, val battery: Int = 100, val charging: Boolean = false)

/**
 * What to give up so that the alert and the location last longest: video first, then sound. Each comes back
 * only when things are clearly better, so that a phone on the edge does not keep starting and stopping.
 */
object Economy {
    private const val SEVERE = 3
    private const val CRITICAL = 4

    fun droppedAt(strain: Strain, before: Set<Part>): Set<Part> = buildSet {
        val videoWasOff = Part.VIDEO in before
        val audioWasOff = Part.AUDIO in before
        if (tooHot(strain.heat, SEVERE, videoWasOff) || tooLow(strain, 15, 20, videoWasOff)) add(Part.VIDEO)
        if (tooHot(strain.heat, CRITICAL, audioWasOff) || tooLow(strain, 5, 8, audioWasOff)) add(Part.AUDIO)
    }

    private fun tooHot(heat: Int, limit: Int, wasOff: Boolean) = heat >= if (wasOff) limit - 1 else limit

    private fun tooLow(strain: Strain, limit: Int, backAt: Int, wasOff: Boolean) =
        !strain.charging && strain.battery <= if (wasOff) backAt - 1 else limit
}
