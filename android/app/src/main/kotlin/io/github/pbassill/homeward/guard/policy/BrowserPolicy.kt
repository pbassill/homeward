package io.github.pbassill.homeward.guard.policy

import io.github.pbassill.homeward.core.web.WebAllowList

/**
 * Chromium's managed settings, as plain values: strings, whole numbers, booleans and lists of strings.
 * The most specific entry wins, so a blocked site inside an allowed one stays blocked.
 */
object BrowserPolicy {
    const val VANADIUM = "app.vanadium.browser"
    private const val WEB_VIEW = "com.android.browser:"
    private const val INCOGNITO_OFF = 1
    private const val YOUTUBE_STRICT = 2

    /**
     * Pages that an app carries inside itself, which are not websites. Without them the help or sign-in
     * screens of some apps would be blank.
     */
    private val insideApps = listOf("localhost", "appassets.androidplatform.net", "file://*")

    fun forBrowser(sites: WebAllowList): Map<String, Any> = mapOf(
        "URLBlocklist" to listOf("*") + sites.block,
        "URLAllowlist" to sites.allow,
        "IncognitoModeAvailability" to INCOGNITO_OFF,
        "ForceGoogleSafeSearch" to true,
        "ForceYouTubeRestrict" to YOUTUBE_STRICT,
        "DnsOverHttpsMode" to "off",
    )

    /** For other apps that show web pages. Their engine understands only the two lists. */
    fun forApps(sites: WebAllowList): Map<String, Any> = mapOf(
        WEB_VIEW + "URLBlocklist" to listOf("*") + sites.block,
        WEB_VIEW + "URLAllowlist" to (insideApps + sites.allow).take(WebAllowList.MAX_ENTRIES),
    )
}
