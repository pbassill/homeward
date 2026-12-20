package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.contract.Sighting

/**
 * Which of two places a phone is at now. Its own clock decides for as long as that makes sense. If the clock was
 * put back, every new place looks older than the last good one, and then the order of arrival must decide, or the
 * parents would look at the same old place for ever.
 */
internal object LatestPlace {
    /** Places this close together may have changed places on the way. */
    private const val SHUFFLED_MILLIS = 10_000L

    /** A place that was saved while offline arrives soon after newer ones that took a faster way. */
    private const val CATCHING_UP_MILLIS = 2 * 60_000L

    /** @param inOrder these places are sent one after another, so that the last to arrive is the last one taken. */
    fun of(known: Sighting?, next: Sighting, inOrder: Boolean): Sighting {
        if (known == null || next.loc.at >= known.loc.at) return next
        val later = next.receivedAt - known.receivedAt
        val trusted = if (inOrder) {
            later >= 0 && known.loc.at - next.loc.at > SHUFFLED_MILLIS
        } else {
            later >= CATCHING_UP_MILLIS
        }
        return if (trusted) next else known
    }
}
