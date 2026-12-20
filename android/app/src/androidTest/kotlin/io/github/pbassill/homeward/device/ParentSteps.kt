package io.github.pbassill.homeward.device

import android.app.NotificationManager
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The emulator becomes a parent's phone, and a child's phone has an SOS ready for it. run.py does the rest. */
@OrderedStep
class ParentSetUp {
    @Test
    fun startsAFamilyWithOneChild() = runBlocking {
        val graph = app.graph
        assertFalse("a parent's phone is nobody's to control", graph.ownership.isDeviceOwner())
        val notifications = app.getSystemService(NotificationManager::class.java)
        assertTrue("Android lets this app cover the lock screen", notifications.canUseFullScreenIntent())

        graph.pairing.createFamily(argument("relay"), argument("setupToken"), "Parent 1")
        val child = OtherPhone(app, "child", this)
        graph.pairing.add(Role.CHILD, "Child 1") { child.pairing.join(it) }
        assertEquals(1, graph.family.info.value?.children?.size)

        // A drill makes the same noise, and nothing on its screen leads to 999.
        for (number in 1..2) {
            val sos = Payload.SosStart(Ids.random(), System.currentTimeMillis(), loc = null, drill = true)
            Handover.put("sos-start-$number.json", child.seal(sos, Address.PARENTS))
        }
        Handover.put("token", child.token())
        coroutineContext.cancelChildren()
    }
}
