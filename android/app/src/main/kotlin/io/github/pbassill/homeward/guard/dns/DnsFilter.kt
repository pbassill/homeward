package io.github.pbassill.homeward.guard.dns

import io.github.pbassill.homeward.core.net.DnsMessage
import io.github.pbassill.homeward.core.net.DnsQuery
import io.github.pbassill.homeward.guard.vpn.DnsAnswers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/** Looks a name up somewhere else. Null means that nobody answered. */
fun interface DnsUpstream {
    suspend fun resolve(query: ByteArray): ByteArray?
}

/**
 * Answers the phone's DNS questions under the rules of the moment. At most [maxWaiting] questions wait for
 * the resolver at once; more are refused at once, so that one busy app cannot use up the phone.
 */
internal class DnsFilter(
    private val scope: CoroutineScope,
    private val rules: () -> DnsRules,
    private val upstream: DnsUpstream,
    private val cache: DnsCache,
    maxWaiting: Int = 64,
) : DnsAnswers {
    private val slots = Semaphore(maxWaiting)

    override fun ask(query: ByteArray, maxReply: Int, reply: (ByteArray?) -> Unit) {
        val parsed = DnsMessage.parseQuery(query)
        val key = DnsWire.cacheKey(query)
        if (parsed == null || key == null) return reply(null)
        val verdict = NameRules.verdict(parsed, rules())
        if (verdict is Verdict.Reply) return reply(DnsMessage.refuse(parsed, verdict.rcode))
        cache.get(key)?.let { return reply(fit(parsed, query, it, maxReply)) }
        if (!slots.tryAcquire()) return reply(failure(parsed))
        // ATOMIC, so that the slot is given back and the app answered even if the tunnel closes first.
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        scope.launch(start = CoroutineStart.ATOMIC) {
            var answer: ByteArray? = null
            try {
                answer = upstream.resolve(DnsMessage.withId(query, 0))
                if (answer != null) cache.put(key, answer)
            } finally {
                slots.release()
                reply(answer?.let { fit(parsed, query, it, maxReply) } ?: failure(parsed))
            }
        }
    }

    private fun fit(parsed: DnsQuery, query: ByteArray, answer: ByteArray, maxReply: Int): ByteArray {
        val limit = if (maxReply < MAX_TCP_REPLY) minOf(maxReply, DnsWire.udpLimit(query)) else maxReply
        val addressed = DnsWire.addressedTo(query, answer) ?: return failure(parsed)
        return if (addressed.size <= limit) addressed else DnsWire.truncated(addressed) ?: failure(parsed)
    }

    private fun failure(parsed: DnsQuery) = DnsMessage.refuse(parsed, DnsMessage.RCODE_SERVFAIL)

    private companion object {
        const val MAX_TCP_REPLY = 65_535
    }
}
