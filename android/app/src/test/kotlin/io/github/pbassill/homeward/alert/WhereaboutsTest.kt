package io.github.pbassill.homeward.alert

import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.contract.Sighting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WhereaboutsTest {
    private val began = 1_760_000_000_000
    private val alert = Alert("sos", "child", startedAt = began, receivedAt = began + 500)

    private fun at(millis: Long, received: Long = millis) = Sighting(loc(began + millis), began + received)

    private fun state(millis: Long) = PeerState(began, location = loc(began + millis), locationReceivedAt = began + millis)

    @Test
    fun `the place that came with the alert is from before it, however fresh it looks`() {
        val where = Whereabouts.of(alert.copy(latest = at(-5_000, received = 500)), null, began + 1_000)
        assertEquals(Freshness.BEFORE, where?.freshness)
    }

    @Test
    fun `a place sent during the SOS is new until it is two minutes old`() {
        val moving = alert.copy(latest = at(60_000))
        assertEquals(Freshness.NOW, Whereabouts.of(moving, null, began + 100_000)?.freshness)
        assertEquals(Freshness.OLD, Whereabouts.of(moving, null, began + 200_000)?.freshness)
    }

    @Test
    fun `a place that was held up on the way is old when it arrives`() {
        val late = alert.copy(latest = at(60_000, received = 1_000_000))
        assertEquals(Freshness.OLD, Whereabouts.of(late, null, began + 1_000_000)?.freshness)
    }

    @Test
    fun `something newer that is known of the phone is better than what the SOS began with`() {
        val old = alert.copy(latest = at(-600_000, received = 500))
        val where = Whereabouts.of(old, state(-1_000), began + 1_000)
        assertEquals(began - 1_000, where?.sighting?.loc?.at)
        assertEquals("but it is still from before", Freshness.BEFORE, where?.freshness)
    }

    @Test
    fun `without any place there is none`() {
        assertNull(Whereabouts.of(alert, PeerState(began), began))
        assertEquals(Freshness.BEFORE, Whereabouts.of(alert, state(-9_000), began)?.freshness)
    }

    @Test
    fun `an alert whose beginning has not arrived does not call an old place new`() {
        val unknown = Alert("sos", "child", startedAt = null, receivedAt = began)
        assertEquals(Freshness.BEFORE, Whereabouts.of(unknown.copy(latest = at(-900_000, received = 0)), null, began)?.freshness)
        assertEquals(Freshness.NOW, Whereabouts.of(unknown.copy(latest = at(-1_000, received = 0)), null, began)?.freshness)
    }
}
