package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.protocol.authString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Keeps one relay session open. The token is held in memory only. */
class Sessions(
    private val api: RelayApi,
    private val family: String,
    private val device: String,
    private val signer: Signer,
    private val clock: Clock,
) {
    private class Session(val token: String, val openedAt: Long)

    private val lock = Mutex()
    private var current: Session? = null

    /** Runs [call] with a session, and once more with a new one if the relay no longer accepts the old. */
    suspend fun <T> with(call: suspend (token: String) -> T): T {
        val token = token(except = null)
        return try {
            call(token)
        } catch (e: RelayException) {
            if (e.status != 401) throw e
            call(token(except = token))
        }
    }

    /** The phone's clock may be wrong, so age is measured here rather than read from the relay's `expiresAt`. */
    private suspend fun token(except: String?): String = lock.withLock {
        current?.takeIf { it.token != except && clock.elapsed() - it.openedAt < RENEW_AFTER_MILLIS }?.let { return it.token }
        current = null
        val openedAt = clock.elapsed()
        val challenge = api.challenge(ChallengeRequest(family, device)).challenge
        val text = authString(family, device, challenge).toByteArray()
        val sig = withContext(Dispatchers.Default) { B64u.encode(signer.sign(text)) }
        val token = api.session(SessionRequest(family, device, challenge, sig)).token
        current = Session(token, openedAt)
        token
    }

    private companion object {
        const val RENEW_AFTER_MILLIS = 50 * 60_000L
    }
}
