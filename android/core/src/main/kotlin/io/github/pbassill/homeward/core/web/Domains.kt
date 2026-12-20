package io.github.pbassill.homeward.core.web

import java.net.IDN

/** Why a site cannot go on a list. */
enum class DomainProblem {
    EMPTY,
    NOT_A_DOMAIN,
    IP_ADDRESS,

    /** "co.uk", "com" or a shared host such as "github.io": it would cover many unrelated sites. */
    COVERS_MANY_SITES,
}

sealed interface DomainResult {
    data class Ok(val domain: String) : DomainResult
    data class Bad(val problem: DomainProblem) : DomainResult
}

object Domains {
    private val label = Regex("[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?")
    private val scheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val ipv4 = Regex("[0-9.]+")

    /** Lower-case ASCII with no trailing dot, or null if [host] is not a usable host name. */
    fun normaliseHost(host: String): String? {
        val bare = host.trim().removeSuffix(".")
        if (bare.isEmpty() || bare.length > 253) return null
        val ascii = try {
            IDN.toASCII(bare, 0).lowercase()
        } catch (_: IllegalArgumentException) {
            return null
        }
        return ascii.takeIf { it.length <= 253 && it.split('.').all(label::matches) }
    }

    /**
     * Turns what a parent typed or pasted, such as "https://www.example.org/page", into a list entry.
     * A leading "www." is dropped so that the entry covers the whole site.
     */
    fun parseEntry(input: String): DomainResult {
        val host = input.trim()
            .replace(scheme, "")
            .substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@')
        if (host.isEmpty()) return DomainResult.Bad(DomainProblem.EMPTY)
        if (host.startsWith("[") || host.count { it == ':' } > 1) return DomainResult.Bad(DomainProblem.IP_ADDRESS)
        val withoutPort = host.substringBefore(':')
        if (ipv4.matches(withoutPort)) return DomainResult.Bad(DomainProblem.IP_ADDRESS)
        val normal = normaliseHost(withoutPort.removePrefix("*.")) ?: return DomainResult.Bad(DomainProblem.NOT_A_DOMAIN)
        val domain = normal.removePrefix("www.").takeIf { '.' in it } ?: normal
        if (domain.substringAfterLast('.').all(Char::isDigit)) return DomainResult.Bad(DomainProblem.IP_ADDRESS)
        if (PublicSuffixes.isPublicSuffix(domain)) return DomainResult.Bad(DomainProblem.COVERS_MANY_SITES)
        return DomainResult.Ok(domain)
    }

    /** Whether [entry] covers [host]: the same name, or any name below it. Both must be normalised. */
    fun covers(entry: String, host: String): Boolean =
        host == entry || (host.length > entry.length && host.endsWith(entry) && host[host.length - entry.length - 1] == '.')
}
