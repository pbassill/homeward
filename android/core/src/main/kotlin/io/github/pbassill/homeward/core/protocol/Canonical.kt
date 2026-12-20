package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.requireProtocol

/** The largest integer JSON parsers agree on. */
const val MAX_TIMESTAMP: Long = (1L shl 53) - 1

/** Joins fields for signing. A newline inside a field would let two different messages look the same. */
internal fun canonical(vararg fields: String): String {
    requireProtocol(fields.none { '\n' in it }) { "a signed field contains a newline" }
    return fields.joinToString("\n")
}

/** What a phone signs to open a session with the relay (PROTOCOL 8.1). */
fun authString(family: String, device: String, challenge: String): String =
    canonical("homeward-auth-v1", family, device, challenge)
