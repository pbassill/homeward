package io.github.pbassill.homeward.guard.dns

import io.github.pbassill.homeward.core.net.DnsMessage
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class DohUpstreamTest {
    private val first = MockWebServer()
    private val second = MockWebServer()
    private val health = ArrayList<Boolean>()
    private var now = 0L
    private val query = DnsPackets.query("example.org", id = 0)
    private val client = OkHttpClient()
    private lateinit var upstream: DohUpstream

    @Before
    fun start() {
        first.start()
        second.start()
        second.answer(good(2))
        val resolvers = listOf(first, second).map { Resolver(it.url("/dns-query"), emptyList()) }
        upstream = DohUpstream(resolvers, { now }, client, headStartMillis = 300) { health += it }
    }

    @After
    fun stop() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        first.close()
        second.close()
    }

    private fun MockWebServer.answer(response: MockResponse) {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = response
        }
    }

    private fun dns(packet: ByteArray) = MockResponse.Builder()
        .addHeader("Content-Type", "application/dns-message").body(Buffer().write(packet)).build()

    private fun good(last: Int) = dns(DnsPackets.answer(query, "example.org", listOf(DnsPackets.address(last))))

    private fun lastByte(answer: ByteArray?) = DnsMessage.parseResponse(checkNotNull(answer))!!.answers.single().data.last().toInt()

    private fun resolve() = runBlocking { upstream.resolve(query) }

    @Test
    fun `asks the first resolver in the standard way, and only that one`() {
        first.answer(good(1))
        assertEquals(1, lastByte(resolve()))
        val request = first.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("application/dns-message", request.headers["Content-Type"])
        assertArrayEquals(query, request.body?.toByteArray())
        assertEquals(0, second.requestCount)
        assertEquals(listOf(true), health)
    }

    @Test
    fun `uses the second whenever the first gives no real answer`() {
        val signInPage = MockResponse.Builder().addHeader("Content-Type", "text/html").body("<html>Sign in</html>").build()
        val otherSite = dns(DnsPackets.answer(DnsPackets.query("example.com", id = 0), "example.com", listOf(DnsPackets.address(9))))
        val unsure = dns(DnsPackets.answer(query, "example.org", emptyList(), rcode = DnsMessage.RCODE_SERVFAIL))
        for (bad in listOf(MockResponse(code = 500), MockResponse(code = 302), signInPage, otherSite, unsure, dns(byteArrayOf(1, 2, 3)))) {
            now += 61_000
            first.answer(bad)
            assertEquals(2, lastByte(resolve()))
        }
        assertTrue(health.all { it })
    }

    @Test
    fun `does not wait long for a slow first resolver`() {
        first.answer(MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).build())
        val began = System.nanoTime()
        assertEquals(2, lastByte(resolve()))
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began) < 6)
    }

    @Test
    fun `rests a resolver that has failed, then tries it again`() {
        first.answer(MockResponse(code = 503))
        resolve()
        first.answer(good(1))
        val before = first.requestCount
        assertEquals(2, lastByte(resolve()))
        assertEquals(before, first.requestCount)
        now += 61_000
        assertEquals(1, lastByte(resolve()))
    }

    @Test
    fun `a blocked site is an answer, not a failure`() {
        first.answer(dns(DnsPackets.answer(query, "example.org", emptyList(), rcode = DnsMessage.RCODE_NXDOMAIN)))
        assertEquals(DnsMessage.RCODE_NXDOMAIN, DnsMessage.parseResponse(resolve()!!)?.rcode)
        assertEquals("the second must not be asked to overrule it", 0, second.requestCount)
    }

    @Test
    fun `says when neither answers`() {
        first.answer(MockResponse(code = 500))
        second.answer(MockResponse(code = 500))
        assertNull(resolve())
        assertEquals(listOf(false), health)
    }

    @Test
    fun `finds a resolver by number when its name cannot be looked up`() {
        val dns = WithSpareAddresses(mapOf("family.example" to listOf("192.0.2.7", "2001:db8::7"))) { throw UnknownHostException(it) }
        assertEquals(listOf("192.0.2.7", "2001:db8:0:0:0:0:0:7"), dns.lookup("family.example").map { it.hostAddress })
        assertThrows(UnknownHostException::class.java) { dns.lookup("other.example") }
    }

    @Test
    fun `the shipped resolvers are encrypted and have addresses of their own`() {
        assertEquals(2, Resolver.family.size)
        for (resolver in Resolver.family) {
            assertTrue(resolver.url.isHttps)
            assertTrue(resolver.addresses.size >= 2)
        }
    }
}
