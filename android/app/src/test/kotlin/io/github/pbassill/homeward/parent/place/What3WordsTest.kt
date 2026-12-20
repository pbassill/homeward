package io.github.pbassill.homeward.parent.place

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class What3WordsTest {
    private val server = MockWebServer()
    private val place = Point(51.520847, -0.195521)

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun ask(key: String = "TESTKEY1") = runBlocking { What3Words(server.url("/")).wordsAt(place, key) }

    private fun answer(code: Int, body: String = "{}") = server.enqueue(MockResponse(code = code, body = body))

    @Test
    fun `the key is sent in a header and never in the address`() {
        answer(200, """{"country":"GB","words":"one.two.three","language":"en"}""")
        assertEquals(WordsResult.Words("one.two.three"), ask())
        val request = server.takeRequest()
        assertEquals("/v3/convert-to-3wa", request.url.encodedPath)
        assertEquals("51.520847,-0.195521", request.url.queryParameter("coordinates"))
        assertEquals("TESTKEY1", request.headers["X-Api-Key"])
        assertFalse(request.url.toString().contains("TESTKEY1"))
    }

    @Test
    fun `refusals and failures are told apart`() {
        for (code in listOf(401, 402, 403)) {
            answer(code)
            assertEquals(WordsResult.KeyRefused, ask())
        }
        for (code in listOf(302, 400, 429, 500)) {
            answer(code)
            assertEquals(WordsResult.Unavailable, ask())
        }
    }

    @Test
    fun `nothing that is not three words is shown as words`() {
        for (body in listOf("", "not json", "{}", """{"words":""}""", """{"words":"one.two"}""", """{"words":"call 01632 960123"}""")) {
            answer(200, body)
            assertEquals(body, WordsResult.Unavailable, ask())
        }
    }

    @Test
    fun `a key that cannot be one is not sent`() {
        assertEquals(WordsResult.KeyRefused, ask("bad key\n"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `no connection is not a crash`() {
        server.close()
        assertEquals(WordsResult.Unavailable, ask())
    }

    @Test
    fun `the website link holds the position and no key`() {
        assertEquals("https://what3words.com/51.520847,-0.195521", What3Words.website(place).toString())
    }
}
