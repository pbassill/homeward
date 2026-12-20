package io.github.pbassill.homeward.sos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    private val none = emptySet<Part>()
    private val video = setOf(Part.VIDEO)
    private val both = setOf(Part.VIDEO, Part.AUDIO)

    @Test
    fun `video goes before sound, at the limits`() {
        assertEquals(none, Economy.droppedAt(Strain(heat = 2, battery = 16), none))
        assertEquals(video, Economy.droppedAt(Strain(battery = 15), none))
        assertEquals(video, Economy.droppedAt(Strain(heat = 3), none))
        assertEquals(video, Economy.droppedAt(Strain(battery = 6), none))
        assertEquals(both, Economy.droppedAt(Strain(battery = 5), none))
        assertEquals(both, Economy.droppedAt(Strain(heat = 4), none))
    }

    @Test
    fun `what was dropped comes back only when things are clearly better`() {
        assertEquals(video, Economy.droppedAt(Strain(battery = 19), video))
        assertEquals(none, Economy.droppedAt(Strain(battery = 20), video))
        assertEquals(video, Economy.droppedAt(Strain(heat = 2), video))
        assertEquals(none, Economy.droppedAt(Strain(heat = 1), video))
        assertEquals(both, Economy.droppedAt(Strain(battery = 7), both))
        assertEquals(video, Economy.droppedAt(Strain(battery = 8), both))
    }

    @Test
    fun `a charger makes up for a low battery but not for heat`() {
        assertEquals(none, Economy.droppedAt(Strain(battery = 2, charging = true), both))
        assertEquals(both, Economy.droppedAt(Strain(heat = 5, battery = 90, charging = true), none))
    }

    @Test
    fun `places go every three seconds, and are thinned without a connection`() {
        assertTrue(TrackRules.isDue(null, 0.0, connected = false))
        assertFalse(TrackRules.isDue(2_999, 500.0, connected = true))
        assertTrue(TrackRules.isDue(3_000, 0.0, connected = true))
        assertFalse(TrackRules.isDue(9_999, 500.0, connected = false))
        assertTrue(TrackRules.isDue(10_000, 25.0, connected = false))
        assertFalse(TrackRules.isDue(29_999, 24.0, connected = false))
        assertTrue(TrackRules.isDue(30_000, 0.0, connected = false))
    }
}
