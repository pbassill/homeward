package io.github.pbassill.homeward.core

/**
 * Something received, or about to be sent, breaks `docs/PROTOCOL.md`.
 * Messages are safe to log: they name the rule, never the content.
 */
class ProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal fun requireProtocol(condition: Boolean, message: () -> String) {
    if (!condition) throw ProtocolException(message())
}
