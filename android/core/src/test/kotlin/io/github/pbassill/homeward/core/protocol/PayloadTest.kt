package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.assertRefused
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadTest {
    private val id = Ids.random()
    private val loc = Loc(51.5, -0.12, 8.0, speed = 1.5, at = 10, src = "gps", battery = 80)
    private val samples = listOf(
        Payload.Broadcast("Tea", urgent = true),
        Payload.BroadcastAck(id, seen = false),
        Payload.SetPolicy(Policy(1, 2)),
        Payload.PolicyCopy(id, Policy(1, 2, sosSms = listOf("+447700900123"))),
        Payload.CheckIn(5),
        Payload.Watch(5),
        Payload.Location(loc),
        Payload.LocationTrack(loc),
        Payload.Status(PhoneStatus(1, 2, FilterState.BLOCKED, listOf("FROM_THE_FUTURE", StatusProblem.LOCATION_OFF.name), 50, "0.1.0")),
        Payload.Status(PhoneStatus(1, 2, FilterState.ON, emptyList(), 50, "0.1.0", SosNow(Ids.random(), drill = true))),
        Payload.SosStart(id, 1, null, drill = false),
        Payload.SosLocation(id, loc),
        Payload.SosSafe(id),
        Payload.SosSeen(id),
        Payload.SosEnd(id, 9),
    )

    private fun decode(json: String) = PayloadCodec.decode(json.toByteArray(), ts = 77)
    private fun known(json: String) = (decode(json) as ParsedPayload.Known).payload

    @Test
    fun `every type round trips`() {
        assertEquals(PayloadType.entries.toSet(), samples.map { it.type }.toSet())
        for (payload in samples) {
            val json = PayloadCodec.encode(payload).decodeToString()
            assertTrue(json, json.startsWith("{\"t\":\"${payload.type.wire}\""))
            assertEquals(payload, known(json))
        }
    }

    @Test
    fun `unknown types are ignored, and none of them can start a recording`() {
        for (type in listOf("sos.record", "camera", "listen", "BROADCAST", "")) {
            assertEquals(ParsedPayload.Unknown(type), decode("""{"t":"$type","on":true}"""))
        }
    }

    @Test
    fun `malformed payloads are refused`() {
        for (bad in listOf("", "[]", "{}", "{\"t\":1}", "{\"t\":\"broadcast\"}", "{\"t\":\"broadcast\",\"text\":\"\"}", "{\"t\":\"sos.end\",\"sosId\":\"x\",\"endedAt\":1}", "{\"t\":\"checkin\",\"at\":\"soon\"}")) {
            assertRefused(bad) { decode(bad) }
        }
    }

    @Test
    fun `a damaged SOS alert still gets through`() {
        val bare = Payload.SosStart(id, 77, null, drill = false)
        assertEquals(bare, known("""{"t":"sos.start","sosId":"$id"}"""))
        assertEquals(bare, known("""{"t":"sos.start","sosId":"$id","startedAt":"x","loc":{"lat":999},"drill":"true"}"""))
        assertRefused { decode("""{"t":"sos.start"}""") }
    }

    @Test
    fun `broadcast length counts characters, not bytes`() {
        PayloadCodec.encode(Payload.Broadcast("🍝".repeat(500)))
        assertRefused { PayloadCodec.encode(Payload.Broadcast("a".repeat(501))) }
        assertRefused { PayloadCodec.encode(Payload.Broadcast("  ")) }
    }

    @Test
    fun `children may only report to parents`() {
        assertTrue(Permissions.maySend(Role.CHILD, Address.PARENTS, "P"))
        assertFalse(Permissions.maySend(Role.CHILD, Address.PARENTS, "F"))
        assertFalse(Permissions.maySend(Role.CHILD, Address.ALL, "P"))
        assertFalse(Permissions.maySend(Role.CHILD, id, "P"))
        assertTrue(Permissions.maySend(Role.PARENT, id, "F") && Permissions.maySend(Role.PARENT, Address.PARENTS, "P"))
        assertFalse(Permissions.maySend(Role.PARENT, Address.ALL, "P"))
    }

    @Test
    fun `only a parent can end an SOS or change a policy`() {
        for (type in listOf(PayloadType.SOS_END, PayloadType.POLICY, PayloadType.BROADCAST, PayloadType.WATCH, PayloadType.SOS_SEEN)) {
            assertFalse(type.wire, Permissions.maySay(Role.CHILD, type, Address.PARENTS))
        }
        assertTrue(Permissions.maySay(Role.PARENT, PayloadType.SOS_END, id))
        assertFalse(Permissions.maySay(Role.PARENT, PayloadType.SOS_START, Address.PARENTS))
        assertFalse(Permissions.maySay(Role.PARENT, PayloadType.POLICY, Address.CHILDREN))
    }

    @Test
    fun `retention follows the table`() {
        val child = "A43GqpQNiEoufiGjIyQ3wQ"
        val kept = samples.associate { it.type to Permissions.retainFor(it) }
        assertEquals("latest:policy", kept[PayloadType.POLICY])
        assertEquals("live", kept[PayloadType.WATCH])
        assertEquals("live", kept[PayloadType.LOCATION_TRACK])
        assertEquals("latest:location", kept[PayloadType.LOCATION])
        assertEquals("latest:status", kept[PayloadType.STATUS])
        assertTrue(PayloadType.entries.filter { it.isSos }.all { kept[it] == "queue" })
        val copy = Permissions.retainFor(Payload.PolicyCopy(child, Policy(1, 2)))
        assertTrue(copy, Regex("latest:policy\\.[0-9a-f]{16}").matches(copy) && Retain.isValid(copy))
    }

    @Test
    fun `watching stops after ten minutes whatever the message says`() {
        assertEquals(600_100, Payload.Watch(Long.MAX_VALUE).leaseEnd(100))
        assertEquals(50, Payload.Watch(50).leaseEnd(100))
    }

    @Test
    fun `printing never shows content`() {
        val printed = listOf(Payload.Broadcast("Tea"), Payload.SosLocation(id, loc), Payload.SetPolicy(Policy(1, 2, sosSms = listOf("+447700900123")))).joinToString()
        assertFalse(printed, "Tea" in printed || "51.5" in printed || "900123" in printed)
        assertNull(StatusProblem.of("FROM_THE_FUTURE"))
    }
}
