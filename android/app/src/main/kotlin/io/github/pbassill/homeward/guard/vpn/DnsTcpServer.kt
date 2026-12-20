package io.github.pbassill.homeward.guard.vpn

import io.github.pbassill.homeward.core.crypto.randomBytes

/** Answers DNS questions. [ask] must return at once and call `reply` exactly once, now or later; null means no answer. */
fun interface DnsAnswers {
    fun ask(query: ByteArray, maxReply: Int, reply: (ByteArray?) -> Unit)
}

/**
 * Just enough TCP to answer DNS questions inside the tunnel, where the other end is always this phone.
 * An app uses TCP when an answer did not fit in a UDP packet. Connections, and what each may hold, are
 * limited, because any app can open them.
 */
class DnsTcpServer(
    private val answers: DnsAnswers,
    private val elapsed: () -> Long,
    private val mtu: Int,
    private val send: (ByteArray) -> Unit,
) {
    private data class Key(val address: List<Byte>, val port: Int)

    private val connections = LinkedHashMap<Key, Connection>()

    val open: Int get() = synchronized(this) { connections.size }

    fun receive(segment: TcpSegment): Unit = synchronized(this) {
        val key = Key(segment.source.asList(), segment.sourcePort)
        val known = connections[key]
        when {
            segment.isRst -> connections.remove(key)
            segment.isSyn -> accept(key, known, segment)
            known == null -> send(segment.refusal().encode())
            else -> known.receive(segment)
        }
    }

    /** Sends again what was not confirmed, and forgets connections that have gone quiet. Call about once a second. */
    fun tick(): Unit = synchronized(this) { connections.values.toList().forEach { it.tick() } }

    fun clear(): Unit = synchronized(this) { connections.clear() }

    private fun accept(key: Key, known: Connection?, syn: TcpSegment) {
        if (syn.isAck) return send(syn.refusal().encode())
        if (known != null && known.firstSeq == syn.seq) return known.greet()
        if (known == null && connections.size >= MAX_CONNECTIONS) {
            val oldest = connections.values.minBy { it.lastHeard }
            oldest.abort()
        }
        connections.remove(key)
        connections[key] = Connection(key, syn).also { it.greet() }
    }

    private inner class Connection(private val key: Key, private val syn: TcpSegment) {
        val firstSeq = syn.seq
        var lastHeard = elapsed()
            private set
        private val largest = minOf(syn.maxSegment ?: DEFAULT_SEGMENT, ourSegment()).coerceAtLeast(MIN_SEGMENT)
        private val start = randomBytes(4).i32(0)
        private var expected = syn.seq + 1
        private var confirmed = start
        private var next = start + 1
        private var window = syn.window
        private var greeted = false
        private var incoming = ByteArray(0)

        /** Everything from [confirmed] on that the app has not confirmed, sent or not. */
        private var outgoing = ByteArray(0)
        private var waiting = 0
        private var appFinished = false
        private var weFinished = false
        private var lastSent = elapsed()
        private var resends = 0

        fun greet() = transmit(start, TcpSegment.SYN or TcpSegment.ACK, maxSegment = ourSegment())

        fun receive(segment: TcpSegment) {
            lastHeard = elapsed()
            if (segment.isAck && !confirm(segment)) return
            val late = expected - segment.seq
            if (late < 0) return acknowledge() // Something before this is missing, so ask for it again.
            val fresh = if (late < segment.payload.size) segment.payload.copyOfRange(late, segment.payload.size) else ByteArray(0)
            val finishes = segment.isFin && !appFinished && late <= segment.payload.size
            expected += fresh.size + if (finishes) 1 else 0
            appFinished = appFinished || finishes
            incoming += fresh
            if (segment.span > 0) acknowledge()
            if (takeQuestions()) flush()
        }

        /** False if the segment ended the connection. */
        private fun confirm(segment: TcpSegment): Boolean {
            val count = segment.ack - confirmed
            if (count < 0 || count > next - confirmed) return true
            if (count > 0) {
                var bytes = count
                if (!greeted) {
                    greeted = true
                    bytes--
                }
                val finConfirmed = weFinished && bytes > outgoing.size
                outgoing = outgoing.copyOfRange(minOf(bytes, outgoing.size), outgoing.size)
                confirmed = segment.ack
                resends = 0
                lastSent = elapsed()
                if (finConfirmed) {
                    connections.remove(key)
                    if (segment.isFin) transmit(next, TcpSegment.ACK, acknowledging = segment.seq + segment.span)
                    return false
                }
            }
            window = segment.window
            return true
        }

        /** Each question is sent after its length. False if the connection has ended, perhaps because this was not DNS. */
        private fun takeQuestions(): Boolean {
            while (incoming.size >= 2 && connections[key] === this) {
                val length = incoming.u16(0)
                if (length < DNS_HEADER || waiting >= MAX_WAITING) return false.also { abort() }
                if (incoming.size < 2 + length) return true
                val question = incoming.copyOfRange(2, 2 + length)
                incoming = incoming.copyOfRange(2 + length, incoming.size)
                waiting++
                answers.ask(question, MAX_MESSAGE) { answered(it) }
            }
            return connections[key] === this
        }

        private fun answered(answer: ByteArray?): Unit = synchronized(this@DnsTcpServer) {
            waiting--
            if (connections[key] !== this) return
            if (answer == null || answer.size > MAX_MESSAGE || outgoing.size > MAX_OUTGOING) return abort()
            outgoing += ByteArray(2).also { it.putU16(0, answer.size) } + answer
            flush()
        }

        private fun flush() {
            if (!greeted) return
            while (true) {
                val sent = next - confirmed
                val size = minOf(largest, outgoing.size - sent, window - sent)
                if (size <= 0) break
                transmit(next, TcpSegment.ACK or TcpSegment.PSH, outgoing.copyOfRange(sent, sent + size))
                next += size
            }
            val allSent = next - confirmed == outgoing.size
            if (appFinished && waiting == 0 && allSent && !weFinished) {
                transmit(next, TcpSegment.FIN or TcpSegment.ACK)
                next++
                weFinished = true
            }
        }

        fun tick() {
            val now = elapsed()
            val quiet = now - lastHeard
            if (quiet > IDLE_MILLIS || resends >= MAX_RESENDS) return abort()
            if (next == confirmed || now - lastSent < RESEND_MILLIS) return
            resends++
            if (!greeted) return greet()
            next = confirmed
            weFinished = false
            flush()
        }

        fun abort() {
            connections.remove(key)
            transmit(next, TcpSegment.RST or TcpSegment.ACK)
        }

        private fun acknowledge() = transmit(next, TcpSegment.ACK)

        private fun transmit(
            seq: Int,
            flags: Int,
            payload: ByteArray = ByteArray(0),
            maxSegment: Int? = null,
            acknowledging: Int = expected,
        ) {
            lastSent = elapsed()
            val segment = TcpSegment(
                syn.destination, syn.destinationPort, syn.source, syn.sourcePort,
                seq, acknowledging, flags, payload = payload, maxSegment = maxSegment,
            )
            send(segment.encode())
        }

        private fun ourSegment() = mtu - if (syn.source.size == 4) 40 else 60
    }

    private companion object {
        const val MAX_CONNECTIONS = 64
        const val MAX_WAITING = 16
        const val MAX_MESSAGE = 65_535
        const val MAX_OUTGOING = 256 * 1024
        const val DEFAULT_SEGMENT = 536
        const val MIN_SEGMENT = 64
        const val DNS_HEADER = 12
        const val IDLE_MILLIS = 30_000L
        const val RESEND_MILLIS = 1_000L
        const val MAX_RESENDS = 5
    }
}
