package io.github.pbassill.homeward.core

import org.junit.Assert.fail

/** Runs [block], which must refuse with a [ProtocolException]. */
fun assertRefused(name: String = "input", block: () -> Unit) {
    try {
        block()
    } catch (_: ProtocolException) {
        return
    }
    fail("$name was accepted")
}
