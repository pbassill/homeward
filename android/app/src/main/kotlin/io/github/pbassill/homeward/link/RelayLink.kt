package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.Queued
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.EnvelopeCrypto
import io.github.pbassill.homeward.core.protocol.Header
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadCodec
import io.github.pbassill.homeward.core.protocol.Permissions
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.store.FamilyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/** [Link] on top of the outbox and the engine. */
class RelayLink(
    private val family: FamilyStore,
    private val outbox: Outbox,
    private val engine: LinkEngine,
    private val signer: Signer,
    private val clock: Clock,
    private val problems: Problems,
) : Link {
    override val state get() = engine.state
    override val lastHeardAt get() = engine.lastHeardAt
    override val clockAhead get() = engine.clockAhead

    override suspend fun send(payload: Payload, to: String): Queued = withContext(Dispatchers.IO) {
        val identity = checkNotNull(family.identity.value) { "this phone is not paired" }
        check(Permissions.maySay(identity.role, payload.type, to)) { "this phone may not send ${payload.type.wire} there" }
        val header = Header(identity.family, identity.device, to, Permissions.retainFor(payload), clock.now())
        val envelope = seal(header, encode(payload))
        check(identity.role != Role.CHILD || envelope.ct.length <= MAX_CHILD_CT_CHARS) { "${payload.type.wire} is too long" }
        Queued(envelope.id, outbox.add(envelope, payload.type))
    }

    override suspend fun awaitAccepted(id: String, timeoutMillis: Long): Boolean {
        val gone = withTimeoutOrNull(timeoutMillis) { outbox.pending.first { id !in it } }
        return gone != null && !outbox.wasRefused(id)
    }

    override suspend fun checkRoundTrip(): Boolean = try {
        engine.refreshRoster()
        true
    } catch (e: IOException) {
        Logs.warn("the round trip failed", e)
        false
    } catch (e: RelayException) {
        Logs.warn("the round trip was refused: ${e.status} ${e.code}")
        false
    } catch (_: LinkException) {
        false
    }

    /** An alert without its location is worth far more than no alert. */
    private fun encode(payload: Payload): ByteArray = try {
        encodeOnce(payload)
    } catch (e: IllegalStateException) {
        if (payload !is Payload.SosStart || payload.loc == null) throw e
        Logs.warn("sending an SOS without its unusable location")
        encodeOnce(payload.copy(loc = null))
    }

    private fun encodeOnce(payload: Payload): ByteArray = try {
        PayloadCodec.encode(payload)
    } catch (e: ProtocolException) {
        throw IllegalStateException("${payload.type.wire} is not valid", e)
    } catch (e: IllegalArgumentException) {
        throw IllegalStateException("${payload.type.wire} cannot be written", e)
    }

    /** The Keystore is a separate process that can be briefly unavailable, so one failure is not the end. */
    private suspend fun seal(header: Header, plain: ByteArray): Envelope {
        var failure: Exception? = null
        repeat(SIGN_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(200L * attempt)
            try {
                return sealOnce(header, plain).also { problems.set(StatusProblem.KEYS_UNAVAILABLE, false) }
            } catch (e: GeneralSecurityException) {
                failure = e
            } catch (e: ProviderException) {
                failure = e
            }
            Logs.warn("could not sign", failure)
        }
        problems.set(StatusProblem.KEYS_UNAVAILABLE, true)
        throw IllegalStateException("this phone cannot sign", failure)
    }

    private fun sealOnce(header: Header, plain: ByteArray): Envelope {
        val keys = checkNotNull(family.contentKeys()) { "this phone is not paired" }
        if (header.to == Address.PARENTS) return EnvelopeCrypto.sealToParents(header, plain, keys.parents.public, signer)
        val familyKey = checkNotNull(keys.familyKey) { "the family key is not available before the first unlock" }
        return EnvelopeCrypto.sealWithFamilyKey(header, plain, familyKey, signer)
    }

    private companion object {
        const val SIGN_ATTEMPTS = 4
        const val MAX_CHILD_CT_CHARS = (Envelope.MAX_CHILD_CT_BYTES * 8 + 5) / 6
    }
}
