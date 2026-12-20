package io.github.pbassill.homeward.guard.dns

import io.github.pbassill.homeward.core.net.DnsMessage
import io.github.pbassill.homeward.core.net.DnsResponse
import io.github.pbassill.homeward.core.web.WebAllowList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

private const val TCP = 65_535
private const val UDP = 1_452

@OptIn(ExperimentalCoroutinesApi::class)
class DnsFilterTest {
    private var now = 0L
    private var rules = DnsRules(internetOn = true)
    private val forwarded = ArrayList<ByteArray>()
    private var upstream: suspend (ByteArray) -> ByteArray? = {
        DnsPackets.answer(it, checkNotNull(DnsMessage.parseQuery(it)).name, listOf(DnsPackets.address(1)))
    }

    private fun TestScope.filter(maxWaiting: Int = 64) = DnsFilter(
        this,
        { rules },
        {
            forwarded += it
            upstream(it)
        },
        DnsCache({ now }),
        maxWaiting,
    )

    private fun TestScope.ask(filter: DnsFilter, query: ByteArray, room: Int = UDP): ByteArray? {
        var answers = 0
        var got: ByteArray? = null
        filter.ask(query, room) {
            answers++
            got = it
        }
        advanceUntilIdle()
        assertEquals("exactly one reply", 1, answers)
        return got
    }

    private fun parsed(packet: ByteArray?): DnsResponse = checkNotNull(DnsMessage.parseResponse(checkNotNull(packet)))

    @Test
    fun `an ordinary question goes to the family resolver without its id`() = runTest {
        val reply = parsed(ask(filter(), DnsPackets.query("example.org", id = 77)))
        assertEquals(77, reply.id)
        assertEquals(1, reply.answers.size)
        assertEquals("RFC 8484 asks for id 0", 0, DnsMessage.parseQuery(forwarded.single())?.id)
    }

    @Test
    fun `while the internet is off every question is refused at once, even a remembered one`() = runTest {
        val filter = filter()
        ask(filter, DnsPackets.query("example.org"))
        rules = DnsRules(internetOn = false)
        assertEquals(DnsMessage.RCODE_REFUSED, parsed(ask(filter, DnsPackets.query("example.org"))).rcode)
        assertEquals(1, forwarded.size)
    }

    @Test
    fun `strict DNS lets through only the list`() = runTest {
        rules = DnsRules(internetOn = true, onlyThese = WebAllowList(listOf("example.org"), listOf("bad.example.org")))
        val filter = filter()
        assertEquals(DnsMessage.RCODE_OK, parsed(ask(filter, DnsPackets.query("www.example.org"))).rcode.also { forwarded.clear() })
        for (name in listOf("example.com", "bad.example.org", "a.bad.example.org", "notexample.org", "org")) {
            assertEquals(name, DnsMessage.RCODE_NXDOMAIN, parsed(ask(filter, DnsPackets.query(name))).rcode)
        }
        assertTrue(forwarded.isEmpty())
    }

    @Test
    fun `strict DNS does not keep the phone from finding out where it is`() = runTest {
        val strict = DnsRules(internetOn = true, onlyThese = WebAllowList(listOf("example.org"), emptyList()))
        val names = listOf("gs-loc.apple.grapheneos.org", "gs-loc.apple.com", "samsung.psds.grapheneos.org", "supl.grapheneos.org", "time.grapheneos.org")
        for (name in names) {
            rules = strict
            assertEquals(name, DnsMessage.RCODE_OK, parsed(ask(filter(), DnsPackets.query(name))).rcode)
            rules = strict.copy(internetOn = false)
            assertEquals(name, DnsMessage.RCODE_REFUSED, parsed(ask(filter(), DnsPackets.query(name))).rcode)
        }
        rules = strict
        for (name in listOf("apple.com", "grapheneos.org", "google.com")) {
            assertEquals(name, DnsMessage.RCODE_NXDOMAIN, parsed(ask(filter(), DnsPackets.query(name))).rcode)
        }
    }

    @Test
    fun `records that could get round the filter are said not to exist`() = runTest {
        val filter = filter()
        for (type in listOf(DnsMessage.TYPE_HTTPS, DnsWire.TYPE_SVCB, DnsWire.TYPE_ANY)) {
            val reply = parsed(ask(filter, DnsPackets.query("example.org", type)))
            assertEquals(DnsMessage.RCODE_OK, reply.rcode)
            assertTrue(reply.answers.isEmpty())
        }
        for (name in listOf("_dns.resolver.arpa", "use-application-dns.net", "dns.google", "Chrome.Cloudflare-DNS.com", "doh.cleanbrowsing.org")) {
            assertEquals(name, DnsMessage.RCODE_NXDOMAIN, parsed(ask(filter, DnsPackets.query(name))).rcode)
        }
        assertTrue(forwarded.isEmpty())
    }

    @Test
    fun `an answer to another question is not passed on`() = runTest {
        upstream = { DnsPackets.answer(it, "example.com", listOf(DnsPackets.address(1))) }
        assertEquals(DnsMessage.RCODE_SERVFAIL, parsed(ask(filter(), DnsPackets.query("example.org"))).rcode)
    }

    @Test
    fun `an answer is reused for its lifetime, counting down, and spelt as asked`() = runTest {
        val filter = filter()
        ask(filter, DnsPackets.query("example.org"))
        now = 100_000
        val query = DnsPackets.query("eXaMpLe.OrG", id = 9)
        val reply = checkNotNull(ask(filter, query))
        assertEquals(1, forwarded.size)
        assertEquals(200L, parsed(reply).answers.single().ttl)
        assertEquals(9, parsed(reply).id)
        val end = checkNotNull(DnsWire.questionEnd(query))
        assertArrayEquals(query.copyOfRange(12, end), reply.copyOfRange(12, end))
        now = 300_000
        ask(filter, query)
        assertEquals(2, forwarded.size)
    }

    @Test
    fun `failures are not remembered`() = runTest {
        val filter = filter()
        upstream = { null }
        assertEquals(DnsMessage.RCODE_SERVFAIL, parsed(ask(filter, DnsPackets.query("example.org"))).rcode)
        upstream = { DnsPackets.answer(it, "example.org", emptyList(), rcode = DnsMessage.RCODE_SERVFAIL) }
        assertEquals(DnsMessage.RCODE_SERVFAIL, parsed(ask(filter, DnsPackets.query("example.org"))).rcode)
        upstream = { DnsPackets.answer(it, "example.org", listOf(DnsPackets.address(1))) }
        assertEquals(DnsMessage.RCODE_OK, parsed(ask(filter, DnsPackets.query("example.org"))).rcode)
    }

    @Test
    fun `an answer too long for UDP says so, and TCP gets all of it`() = runTest {
        upstream = { DnsPackets.answer(it, "example.org", (1..60).map(DnsPackets::address)) }
        val filter = filter()
        val short = checkNotNull(ask(filter, DnsPackets.query("example.org")))
        assertTrue(short.size <= 512)
        assertTrue(parsed(short).truncated)
        val larger = parsed(ask(filter, DnsPackets.query("example.org", udpSize = 1_232)))
        assertFalse("60 addresses take less than 1,232 bytes", larger.truncated)
        assertEquals(60, parsed(ask(filter, DnsPackets.query("example.org"), TCP)).answers.size)
    }

    @Test
    fun `too many questions at once are turned away, and the places come back`() = runTest {
        val gate = CompletableDeferred<Unit>()
        upstream = {
            gate.await()
            DnsPackets.answer(it, "example.org", emptyList())
        }
        val filter = filter(maxWaiting = 2)
        val codes = ArrayList<Int>()
        repeat(5) { n -> filter.ask(DnsPackets.query("site$n.example.org"), UDP) { codes += parsed(it).rcode } }
        assertEquals(List(3) { DnsMessage.RCODE_SERVFAIL }, codes)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(5, codes.size)
        assertEquals(DnsMessage.RCODE_OK, parsed(ask(filter, DnsPackets.query("example.org"))).rcode)
    }

    @Test
    fun `every app is answered even if the filter is stopped`() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val filter = DnsFilter(scope, { rules }, { CompletableDeferred<ByteArray>().await() }, DnsCache({ now }))
        var replies = 0
        repeat(3) { filter.ask(DnsPackets.query("example.org"), UDP) { replies++ } }
        scope.cancel()
        advanceUntilIdle()
        assertEquals(3, replies)
    }

    @Test
    fun `malformed questions get no answer and break nothing`() = runTest {
        val filter = filter()
        val good = DnsPackets.query("www.example.org", udpSize = 1_232)
        val random = Random(7)
        val end = checkNotNull(DnsWire.questionEnd(good))
        for (length in 0 until end) assertNull(ask(filter, good.copyOf(length)))
        repeat(20_000) {
            val bad = good.copyOf(random.nextInt(good.size + 1))
            if (bad.isNotEmpty()) repeat(random.nextInt(1, 5)) { bad[random.nextInt(bad.size)] = random.nextInt().toByte() }
            filter.ask(bad, UDP) {}
        }
        advanceUntilIdle()
        assertNotNull(ask(filter, good))
    }

    @Test
    fun `malformed answers break nothing`() {
        val query = DnsPackets.query("example.org")
        val good = DnsPackets.answer(query, "example.org", (1..4).map(DnsPackets::address), authority = listOf(DnsPackets.soa(60, 60)))
        val random = Random(8)
        for (length in 0..good.size) {
            val cut = good.copyOf(length)
            if (length < good.size) assertEquals(0, DnsWire.lifetimeSeconds(cut))
            DnsWire.aged(cut, 5)
            DnsWire.addressedTo(query, cut)
            DnsWire.truncated(cut)
        }
        repeat(50_000) {
            val bad = good.copyOf()
            repeat(random.nextInt(1, 6)) { bad[random.nextInt(bad.size)] = random.nextInt().toByte() }
            assertTrue(DnsWire.lifetimeSeconds(bad) in 0..3_600)
            DnsWire.aged(bad, 5)
            DnsWire.addressedTo(query, bad)
            DnsWire.udpLimit(bad)
        }
    }

    @Test
    fun `how long an answer lasts`() {
        val query = DnsPackets.query("example.org")
        fun life(records: List<DnsPackets.Rr>, rcode: Int = 0, authority: List<DnsPackets.Rr> = emptyList()) =
            DnsWire.lifetimeSeconds(DnsPackets.answer(query, "example.org", records, rcode, authority))
        assertEquals("the shortest wins", 20, life(listOf(DnsPackets.address(1, 300), DnsPackets.address(2, 20))))
        assertEquals("never more than an hour", 3_600, life(listOf(DnsPackets.address(1, 90_000))))
        assertEquals(0, life(listOf(DnsPackets.address(1, 0))))
        assertEquals("a negative number means zero", 0, life(listOf(DnsPackets.address(1, -1))))
        assertEquals(40, life(emptyList(), DnsMessage.RCODE_NXDOMAIN, listOf(DnsPackets.soa(900, 40))))
        assertEquals("five minutes at most", 300, life(emptyList(), DnsMessage.RCODE_NXDOMAIN, listOf(DnsPackets.soa(900, 900))))
        assertEquals("no limit given", 0, life(emptyList(), DnsMessage.RCODE_NXDOMAIN))
        assertEquals(0, life(listOf(DnsPackets.address(1)), DnsMessage.RCODE_REFUSED))
    }

    @Test
    fun `the cache is bounded and drops what was used longest ago`() {
        val cache = DnsCache({ now }, maxEntries = 3)
        val answer = DnsPackets.answer(DnsPackets.query("example.org"), "example.org", listOf(DnsPackets.address(1)))
        for (key in listOf("a", "b", "c")) cache.put(key, answer)
        cache.get("a")
        cache.put("d", answer)
        assertEquals(3, cache.size)
        assertNull(cache.get("b"))
        assertNotNull(cache.get("a"))
        now = 400_000
        assertNull(cache.get("a"))
    }

    @Test
    fun `parents hear of a dead resolver, not of a weak signal`() {
        val heard = ArrayList<Boolean>()
        var online = false
        val health = ResolverHealth({ online }, heard::add)
        repeat(10) { health.record(false) }
        assertTrue(heard.isEmpty())
        online = true
        health.record(false)
        repeat(5) { health.record(false) }
        assertEquals(listOf(false), heard)
        health.record(true)
        health.record(false)
        health.record(false)
        assertEquals(listOf(false, true), heard)
    }
}
