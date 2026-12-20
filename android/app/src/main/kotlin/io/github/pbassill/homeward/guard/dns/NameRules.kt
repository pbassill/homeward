package io.github.pbassill.homeward.guard.dns

import io.github.pbassill.homeward.core.net.DnsMessage
import io.github.pbassill.homeward.core.net.DnsQuery
import io.github.pbassill.homeward.core.web.Domains
import io.github.pbassill.homeward.core.web.WebAllowList

/** @property onlyThese when parents have turned on strict DNS, the only sites that any app may look up. */
data class DnsRules(val internetOn: Boolean, val onlyThese: WebAllowList? = null) {
    /** The names are sites, so they stay out of logs. */
    override fun toString(): String = "DnsRules(internetOn=$internetOn, strict=${onlyThese != null})"
}

internal sealed interface Verdict {
    /** Ask the family resolver. */
    data object Forward : Verdict

    /** Reply ourselves, with no records. */
    data class Reply(val rcode: Int) : Verdict
}

internal object NameRules {
    /**
     * Names of well-known encrypted resolvers. An app that finds one could ask it for blocked names. This
     * does not stop an app that has an address built in, which no DNS filter can.
     */
    private val otherResolvers = listOf(
        "cloudflare-dns.com", "one.one.one.one", "dns.google", "dns.google.com", "8888.google", "quad9.net",
        "doh.opendns.com", "dns.opendns.com", "doh.cleanbrowsing.org", "dns.adguard-dns.com", "adguard-dns.com",
        "dns.adguard.com", "nextdns.io", "controld.com", "doh.dns.sb", "dns0.eu", "mullvad.net",
        "doh.libredns.gr", "dns.alidns.com", "doh.pub", "dns.joindns4.eu",
    )

    /** Names that ask "may I use another resolver?". No such name means no. */
    private val resolverDiscovery = listOf("use-application-dns.net", "resolver.arpa")

    /**
     * What the phone itself asks for to know where it is and what time it is. With strict DNS a parent could not
     * know that these are needed, and an SOS indoors would have no place. They are not websites.
     */
    private val forThePhone = listOf(
        "gs-loc.apple.grapheneos.org", "gs-loc.apple.com",
        "psds.grapheneos.org", "agnss.goog", "1.ssiloc.com", "path1.xtracloud.net", "path2.xtracloud.net", "path3.xtracloud.net",
        "supl.grapheneos.org", "supl.google.com", "time.grapheneos.org", "time.xtracloud.net",
    )

    fun verdict(query: DnsQuery, rules: DnsRules): Verdict = when {
        !rules.internetOn -> Verdict.Reply(DnsMessage.RCODE_REFUSED)
        query.qclass != DnsMessage.CLASS_IN -> Verdict.Reply(DnsMessage.RCODE_REFUSED)
        resolverDiscovery.any { Domains.covers(it, query.name) } -> Verdict.Reply(DnsMessage.RCODE_NXDOMAIN)
        otherResolvers.any { Domains.covers(it, query.name) } -> Verdict.Reply(DnsMessage.RCODE_NXDOMAIN)
        rules.onlyThese?.allows(query.name) == false && forThePhone.none { Domains.covers(it, query.name) } ->
            Verdict.Reply(DnsMessage.RCODE_NXDOMAIN)
        // These records carry addresses of their own, which the family resolver might not have filtered, and keys that
        // hide the site's name. "There are none" makes apps use the ordinary address, which is filtered.
        query.type in setOf(DnsMessage.TYPE_HTTPS, DnsWire.TYPE_SVCB, DnsWire.TYPE_ANY) -> Verdict.Reply(DnsMessage.RCODE_OK)
        else -> Verdict.Forward
    }
}
