package io.github.pbassill.homeward.core.web

import io.github.pbassill.homeward.core.policy.Policy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebTest {
    private val categories = SiteCategories(
        listOf(SiteCategory("a", "A"), SiteCategory("b", "B")),
        listOf(CategorySite("school.example", "a", "", embedHosts = listOf("cdn.example.net")), CategorySite("games.example", "b", "")),
    )

    private fun build(vararg categories: String, allow: List<String> = emptyList(), block: List<String> = emptyList()) =
        WebAllowListBuilder.build(Policy(1, 0, categories = categories.toList(), allowDomains = allow, blockDomains = block), this.categories)

    private fun bad(text: String) = (Domains.parseEntry(text) as DomainResult.Bad).problem

    @Test
    fun `tidies what a parent types`() {
        val same = listOf("example.org", "EXAMPLE.org.", "www.example.org", "https://www.Example.org/page?q=1#x", " *.example.org ", "example.org:443", "http://user@example.org/")
        for (text in same) assertEquals(text, DomainResult.Ok("example.org"), Domains.parseEntry(text))
        assertEquals(DomainResult.Ok("xn--mnchen-3ya.example"), Domains.parseEntry("München.example"))
        assertEquals(DomainResult.Ok("bbc.co.uk"), Domains.parseEntry("bbc.co.uk"))
        assertEquals(DomainResult.Ok("primary.leeds.sch.uk"), Domains.parseEntry("primary.leeds.sch.uk"))
    }

    @Test
    fun `refuses entries that would open far too much`() {
        for (text in listOf("uk", "com", "co.uk", "CO.UK.", "*.co.uk", "https://co.uk/", "www.co.uk", "com.au", "leeds.sch.uk", "nhs.uk", "github.io", "blogspot.com")) {
            assertEquals(text, DomainProblem.COVERS_MANY_SITES, bad(text))
        }
    }

    @Test
    fun `refuses things that are not sites`() {
        for (text in listOf("", "   ", "https://")) assertEquals(text, DomainProblem.EMPTY, bad(text))
        for (text in listOf("not a site", "a..b", "-x.org", "x.org-", "exa_mple!.org", "a".repeat(64) + ".org", "*")) {
            assertEquals(text, DomainProblem.NOT_A_DOMAIN, bad(text))
        }
        for (text in listOf("192.168.0.1", "http://10.0.0.1:80/", "[::1]", "2001:db8::1", "1.2.3")) {
            assertEquals(text, DomainProblem.IP_ADDRESS, bad(text))
        }
    }

    @Test
    fun `an entry covers its subdomains and nothing that only looks similar`() {
        assertTrue(Domains.covers("example.org", "example.org"))
        assertTrue(Domains.covers("example.org", "a.b.example.org"))
        assertFalse(Domains.covers("example.org", "notexample.org"))
        assertFalse(Domains.covers("example.org", "example.org.evil.example"))
        assertFalse(Domains.covers("a.example.org", "example.org"))
    }

    @Test
    fun `joins categories and extra sites, less the blocked ones`() {
        val result = build("a", "b", allow = listOf("www.extra.example", "sub.extra.example"), block = listOf("games.example", "chat.school.example", "elsewhere.example"))
        val list = checkNotNull(result.list)
        assertEquals(listOf("cdn.example.net", "extra.example", "school.example"), list.allow)
        assertEquals(listOf("chat.school.example"), list.block)
        assertTrue(list.allows("Maths.School.example."))
        assertFalse(list.allows("chat.school.example"))
        assertFalse(list.allows("x.chat.school.example"))
        assertFalse(list.allows("games.example"))
        assertFalse(list.allows("other.example"))
    }

    @Test
    fun `blocking a parent name removes everything below it`() =
        assertEquals(emptyList<String>(), build(allow = listOf("a.example.org", "b.example.org"), block = listOf("example.org")).list?.allow)

    @Test
    fun `reports what it left out`() {
        val result = build("a", "nonsense", allow = listOf("co.uk"), block = listOf("10.0.0.1"))
        assertEquals(mapOf("10.0.0.1" to DomainProblem.IP_ADDRESS, "co.uk" to DomainProblem.COVERS_MANY_SITES), result.unusable)
        assertEquals(listOf("nonsense"), result.unknownCategories)
        assertNotNull(result.list)
    }

    @Test
    fun `refuses a list the browser would cut`() {
        val exactly = build(allow = List(1_000) { "site$it.example" })
        assertEquals(1_000, exactly.list?.allow?.size)
        val over = build(allow = List(1_001) { "site$it.example" })
        assertNull(over.list)
        assertEquals(1_001, over.size)
        assertNotNull("repeats do not count", build(allow = List(3_000) { "a$it.example.org" } + "example.org").list)
    }

    @Test
    fun `the built-in list is sound`() {
        val list = SiteCategories.builtIn
        assertTrue("${list.sites.size}", list.sites.size in 100..200)
        assertEquals("no site twice", list.sites.size, list.sites.map { it.host }.toSet().size)
        for (site in list.sites) {
            assertTrue(site.host, list.has(site.category))
            assertTrue(site.host, site.reason.isNotBlank())
            for (host in listOf(site.host) + site.embedHosts) assertEquals(DomainResult.Ok(host), Domains.parseEntry(host))
            assertTrue(site.host, !site.reviewed || (site.reviewer != null && site.reviewedOn != null))
        }
        assertTrue(list.categories.all { list.sitesIn(it.id).isNotEmpty() })
        val everything = WebAllowListBuilder.build(Policy(1, 0, categories = list.categories.map { it.id }), list)
        assertNotNull("all categories together must fit", everything.list)
        for (host in listOf("google.com", "bing.com", "youtube.com", "facebook.com", "tiktok.com", "discord.com", "reddit.com")) {
            assertFalse(host, everything.list!!.allows(host))
        }
    }
}
