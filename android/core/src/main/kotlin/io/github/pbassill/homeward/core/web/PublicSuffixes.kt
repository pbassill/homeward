package io.github.pbassill.homeward.core.web

/**
 * Names under which unrelated people register sites. This is a short hand-made list aimed at the
 * mistakes a UK parent could make, not a copy of the Public Suffix List, so an unusual suffix from
 * another country can get through.
 */
object PublicSuffixes {
    private val registries = setOf(
        "ac", "co", "com", "edu", "go", "gob", "gov", "gouv", "ltd", "me", "mil", "ne", "net", "nom", "or", "org", "plc", "sch",
    )
    private val ukRegistries = setOf("nhs", "police", "mod")

    private val sharedHosts = setOf(
        "000webhostapp.com", "amazonaws.com", "appspot.com", "azurewebsites.net", "blogspot.co.uk", "blogspot.com",
        "cloudfront.net", "firebaseapp.com", "fly.dev", "github.io", "gitlab.io", "glitch.me", "herokuapp.com",
        "itch.io", "neocities.org", "netlify.app", "onrender.com", "pages.dev", "repl.co", "replit.app", "surge.sh",
        "tumblr.com", "vercel.app", "web.app", "webflow.io", "weebly.com", "wixsite.com", "wordpress.com", "workers.dev",
    )

    /** [domain] must be normalised. */
    fun isPublicSuffix(domain: String): Boolean {
        val labels = domain.split('.')
        val country = labels.last().length == 2
        return when {
            labels.size == 1 -> true
            domain in sharedHosts -> true
            labels.size == 2 && country && labels[0] in registries -> true
            labels.size == 2 && labels[1] == "uk" && labels[0] in ukRegistries -> true
            // UK schools register as name.area.sch.uk.
            labels.size == 3 && domain.endsWith(".sch.uk") -> true
            else -> false
        }
    }
}
