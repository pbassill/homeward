package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.EnvelopeCrypto
import io.github.pbassill.homeward.core.protocol.KeyUnavailableException
import io.github.pbassill.homeward.core.protocol.ParsedPayload
import io.github.pbassill.homeward.core.protocol.PayloadCodec
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Permissions
import io.github.pbassill.homeward.core.protocol.Retain
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.ProcessedIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException

enum class Verdict {
    HANDLED,

    /** Saved, to be dealt with after the phone is unlocked or when a handler stops failing. */
    HELD,
    DUPLICATE,

    /** Genuine, but of a type this version does not know. */
    IGNORED,
    REJECTED,

    /** The sender is not in our roster, which may be out of date. */
    UNKNOWN_SENDER,
}

/** Puts every incoming envelope through the checks in PROTOCOL 4.3 before any feature sees it. */
class Dispatcher(
    private val family: FamilyStore,
    private val processed: ProcessedIds,
    private val held: HeldEnvelopes,
    private val handlers: Lazy<Map<PayloadType, List<PayloadHandler>>>,
) {
    private val lock = Mutex()

    /** Throws [IOException] if the envelope had to be held and could not be saved. Do not move the cursor then. */
    suspend fun receive(envelope: Envelope, receivedAt: Long): Verdict = lock.withLock { process(envelope, receivedAt, null) }

    /** Tries again everything that was held. Call after an unlock, and now and then. */
    suspend fun retryHeld() {
        for (entry in held.all()) {
            lock.withLock {
                val verdict = process(entry.envelope, entry.receivedAt, entry)
                // A sender who has left the family stays unknown for ever.
                if (verdict != Verdict.HELD) held.remove(entry)
            }
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun process(envelope: Envelope, receivedAt: Long, again: HeldEnvelopes.Entry?): Verdict {
        val identity = family.identity.value ?: return Verdict.REJECTED
        try {
            envelope.validate()
        } catch (e: ProtocolException) {
            return rejected("not a valid envelope")
        }
        if (envelope.family != identity.family) return rejected("for another family")
        val sender = identity.roster.device(envelope.from) ?: return Verdict.UNKNOWN_SENDER
        if (!EnvelopeCrypto.verify(envelope, sender.publicKey())) return rejected("bad signature")
        if (!Permissions.maySend(sender.role, envelope.to, envelope.key)) return rejected("sender may not do that")
        if (envelope.from == identity.device || !Address.covers(envelope.to, identity.device, identity.role)) {
            return rejected("not addressed to this phone")
        }
        if (envelope.id in processed) return Verdict.DUPLICATE
        val live = envelope.retain == Retain.LIVE

        val payload = try {
            val keys = family.contentKeys() ?: return Verdict.REJECTED
            when (val parsed = PayloadCodec.decode(EnvelopeCrypto.open(envelope, keys), envelope.ts)) {
                is ParsedPayload.Known -> parsed.payload
                is ParsedPayload.Unknown -> return Verdict.IGNORED.also { processed.add(envelope.id, persist = !live) }
            }
        } catch (_: KeyUnavailableException) {
            return if (live) Verdict.IGNORED else hold(envelope, receivedAt, again, failed = false)
        } catch (e: ProtocolException) {
            processed.add(envelope.id, persist = !live)
            return rejected("unreadable: ${e.message}")
        }
        if (!Permissions.maySay(sender.role, payload.type, envelope.to)) {
            processed.add(envelope.id, persist = !live)
            return rejected("sender may not say ${payload.type.wire}")
        }

        val from = family.info.value?.peer(sender.id) ?: Peer(sender.id, sender.role, null)
        val incoming = Incoming(envelope.id, from, envelope.to, envelope.ts, receivedAt, payload)
        val handled = handlers.value[payload.type].orEmpty().map { runHandler(it, incoming) }.all { it }
        if (!handled && !live && (payload.type.isSos || (again?.attempts ?: 0) < MAX_ATTEMPTS)) {
            return hold(envelope, receivedAt, again, failed = true)
        }
        processed.add(envelope.id, persist = !live)
        return Verdict.HANDLED
    }

    /** One handler that fails must not keep the message from the others. */
    private suspend fun runHandler(handler: PayloadHandler, incoming: Incoming): Boolean = try {
        withTimeout(HANDLER_MILLIS) { handler.handle(incoming) }
        true
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Logs.warn("a handler for ${incoming.payload.type.wire} took too long")
        false
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        Logs.warn("a handler for ${incoming.payload.type.wire} gave up", e)
        false
    } catch (e: Exception) {
        Logs.warn("a handler for ${incoming.payload.type.wire} failed", e)
        false
    }

    private fun hold(envelope: Envelope, receivedAt: Long, again: HeldEnvelopes.Entry?, failed: Boolean): Verdict {
        if (again == null) {
            if (!held.add(envelope, receivedAt)) throw IOException("could not save a message to read later")
        } else if (failed) {
            again.attempts++
        }
        return Verdict.HELD
    }

    private fun rejected(why: String): Verdict {
        Logs.warn("rejected an envelope: $why")
        return Verdict.REJECTED
    }

    private companion object {
        const val HANDLER_MILLIS = 30_000L
        const val MAX_ATTEMPTS = 20
    }
}
