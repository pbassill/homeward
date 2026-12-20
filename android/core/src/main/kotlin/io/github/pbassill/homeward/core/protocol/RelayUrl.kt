package io.github.pbassill.homeward.core.protocol

import java.net.URI
import java.net.URISyntaxException

/** The relay's address. Plain http is refused, except to this same machine in debug builds. */
object RelayUrl {
    private val loopback = setOf("localhost", "127.0.0.1", "[::1]")

    /** Returns the address without a trailing slash, or null if it must not be used. */
    fun normalise(text: String, allowLoopbackHttp: Boolean): String? {
        val uri = try {
            URI(text.trim())
        } catch (_: URISyntaxException) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val secure = scheme == "https" || (allowLoopbackHttp && scheme == "http" && host in loopback)
        if (!secure || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val port = if (uri.port == -1) "" else ":${uri.port}"
        return "$scheme://$host$port${uri.rawPath.orEmpty().trimEnd('/')}"
    }
}
