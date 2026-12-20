package io.github.pbassill.homeward.guard.policy

import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.Schedule
import io.github.pbassill.homeward.core.web.WebAllowList
import io.github.pbassill.homeward.guard.vpn.TunnelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class DecisionTest {
    private fun at(text: String) = Instant.parse(text).toEpochMilli()

    private val bedtime = Schedule(Ids.random(), "Bedtime", (1..7).toList(), "20:00", "07:00")
    private val policy = Policy(version = 1, updatedAt = 0, schedules = listOf(bedtime))

    @Test
    fun `without a policy the internet is on, no site is allowed and nothing can be installed`() {
        assertEquals(Decision(TunnelMode.FILTER, installsAllowed = false, until = null, nextLook = null), decide(null, 0))
        assertEquals(WebDecision(WebAllowList(emptyList(), emptyList()), tooLong = false), decideWeb(null, null))
    }

    @Test
    fun `bedtime blocks, and says when it ends`() {
        val evening = decide(policy, at("2026-12-20T21:00:00Z"))
        assertEquals(TunnelMode.BLOCK, evening.mode)
        assertEquals(at("2026-12-21T07:00:00Z"), evening.until)
        assertEquals(evening.until, evening.nextLook)
        assertEquals(TunnelMode.FILTER, decide(policy, at("2026-12-20T12:00:00Z")).mode)
    }

    @Test
    fun `the end of an install window is also a time to look again`() {
        val noon = at("2026-12-20T12:00:00Z")
        val open = policy.copy(installsUntil = noon + 60_000)
        val during = decide(open, noon)
        assertTrue(during.installsAllowed)
        assertEquals(noon + 60_000, during.nextLook)
        assertEquals(at("2026-12-20T20:00:00Z"), during.until)
        assertFalse(decide(open, noon + 60_000).installsAllowed)
    }

    @Test
    fun `a list that is too long leaves the last good one in force`() {
        val long = policy.copy(allowDomains = (0..1_000).map { "site$it.example.org" })
        val before = WebAllowList(listOf("example.org"), emptyList())
        assertEquals(WebDecision(before, tooLong = true), decideWeb(long, before))
        assertEquals(WebDecision(WebAllowList(emptyList(), emptyList()), tooLong = true), decideWeb(long, null))
    }

    @Test
    fun `the browser is told to block everything but the list`() {
        val sites = WebAllowList(listOf("example.org"), listOf("chat.example.org"))
        val browser = BrowserPolicy.forBrowser(sites)
        assertEquals(listOf("*", "chat.example.org"), browser["URLBlocklist"])
        assertEquals(listOf("example.org"), browser["URLAllowlist"])
        assertEquals(1, browser["IncognitoModeAvailability"])
        assertEquals(true, browser["ForceGoogleSafeSearch"])
        assertEquals(2, browser["ForceYouTubeRestrict"])
        assertEquals("off", browser["DnsOverHttpsMode"])
    }

    @Test
    fun `other apps get the same two lists under their own names, within Chromium's limit`() {
        val full = WebAllowList((1..1_000).map { "site$it.example.org" }, emptyList())
        val apps = BrowserPolicy.forApps(full)
        assertEquals(setOf("com.android.browser:URLBlocklist", "com.android.browser:URLAllowlist"), apps.keys)
        assertEquals(listOf("*"), apps["com.android.browser:URLBlocklist"])
        assertEquals(1_000, (apps["com.android.browser:URLAllowlist"] as List<*>).size)
    }
}
