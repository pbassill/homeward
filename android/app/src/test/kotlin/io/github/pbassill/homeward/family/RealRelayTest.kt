package io.github.pbassill.homeward.family

import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.SystemClock
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.link.RelayApi
import io.github.pbassill.homeward.link.Sessions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/**
 * Everything in [FamilyTest] again, and more, against the relay itself: set HOMEWARD_RELAY_BIN to the built program.
 * Without it, nothing here runs.
 */
class RealRelayTest : FamilyTest() {
    @get:Rule
    val relayFolder = TemporaryFolder()
    override var realRelay: RealRelay? = null
        private set

    /** A rule runs before the set-up of the class that this one extends. */
    @get:Rule(order = Int.MAX_VALUE)
    val relayRuns = object : ExternalResource() {
        override fun before() {
            assumeNotNull(RealRelay.program)
            realRelay = RealRelay(checkNotNull(RealRelay.program), relayFolder.newFolder()).start()
        }

        override fun after() {
            realRelay?.close()
        }
    }

    private val real get() = checkNotNull(realRelay)

    private fun Phone.roster() = graph.family.info.value?.rosterVersion

    @Test
    fun `four phones, and both parents change the family at once`() = inFamily {
        val child2 = newPhone()
        val parent3 = newPhone()
        coroutineScope {
            launch { add(child2, Role.CHILD, "Child 2", by = parent2) }
            launch { add(parent3, Role.PARENT, "Parent 3", by = parent1) }
        }
        val all = listOf(parent1, parent2, parent3, child, child2)
        until("everybody knows everybody") {
            all.all { it.graph.family.info.value?.everyone?.size == 5 } && all.mapTo(HashSet()) { it.roster() }.size == 1
        }
        until("everybody is connected") { all.all { it.graph.link.state.value == LinkState.Connected } }
        parent2.graph.messages.send("Who is there?", urgent = false, to = Address.ALL)
        until("everybody hears") { (all - parent2).all { phone -> phone.graph.messages.messages.value.any { it.text == "Who is there?" } } }

        // Both take somebody out at once, and both are out in the end.
        coroutineScope {
            launch { parent1.graph.family.remove(child2.id) }
            launch { parent2.graph.family.remove(parent3.id) }
        }
        until("three are left") { listOf(parent1, parent2, child).all { it.graph.family.info.value?.everyone?.size == 3 } }
        child2.die()
        parent3.die()
    }

    @Test
    fun `a relay restored from an old backup learns the family again`() = inFamily {
        val old = real.rosterFile().readBytes()
        val child2 = newPhone()
        add(child2, Role.CHILD, "Child 2")
        val all = listOf(parent1, parent2, child, child2)
        until("everybody knows everybody") { all.all { it.graph.family.info.value?.everyone?.size == 4 } }

        real.stop()
        real.rosterFile().writeBytes(old)
        real.start()
        until("the phone that the backup did not know can connect again", millis = 90_000) {
            jump(1_000)
            parent1.graph.messages.let { if (it.messages.value.isEmpty()) it.send("Back again", urgent = false, to = Address.ALL) }
            all.all { it.graph.link.state.value == LinkState.Connected } && child2.graph.messages.messages.value.isNotEmpty()
        }
        assertEquals("nobody was lost", 4, parent2.graph.family.info.value?.everyone?.size)
        child2.die()
    }

    @Test
    fun `two recordings under one number are both kept`() = inFamily {
        val sosId = Ids.random()
        val upload = child.graph.mediaUpload
        assertTrue(upload.submit(sosId, MediaTrack.AUDIO, 0, 1_000, "the first".toByteArray()))
        until("the first is there") { recorded(parent1, sosId, MediaTrack.AUDIO).size == 1 }
        // As after a crash that forgot which number came next.
        assertTrue(upload.submit(sosId, MediaTrack.AUDIO, 0, 2_000, "the second".toByteArray()))
        val both = untilRecorded(parent1, sosId, MediaTrack.AUDIO, atLeast = 2)
        val said = both.map { parent1.graph.mediaDownload.open(it).decodeToString() }
        assertEquals(setOf("the first", "the second"), said.toSet())
    }

    /** Without it a phone in an SOS would take its own busy connection for a dead one, or a dead one for a busy one. */
    @Test
    fun `a stream that others keep awake still hears the relay`() = inFamily {
        val info = checkNotNull(parent2.graph.family.info.value)
        val to = child.id
        parent2.die()
        // Its receipts would go to parent 2 as well, and then there would be no silence to break.
        child.die()
        val api = RelayApi(real.url)
        val sessions = Sessions(api, info.family, info.self.id, parent2.vault.signer, SystemClock)
        coroutineScope {
            val heard = CompletableDeferred<Unit>()
            val stream = async {
                sessions.with { token -> api.stream(token, 0, onOpen = {}) { if (it.type == PING) heard.complete(Unit) } }
            }
            val others = launch {
                while (true) {
                    // It is not for parent 2, but it wakes every stream in the relay.
                    parent1.graph.messages.send("Are you there?", urgent = false, to = to)
                    delay(3_000)
                }
            }
            assertNotNull(withTimeout(60_000) { heard.await() })
            others.cancelAndJoin()
            stream.cancelAndJoin()
        }
    }

    private companion object {
        const val PING = "ping"
    }
}
