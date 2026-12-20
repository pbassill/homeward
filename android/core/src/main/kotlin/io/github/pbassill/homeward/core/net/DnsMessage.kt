package io.github.pbassill.homeward.core.net

/**
 * The one question in an ordinary DNS query.
 *
 * @property question the question section exactly as asked, so that replies keep the letter case of the name.
 */
class DnsQuery internal constructor(
    val id: Int,
    val name: String,
    val type: Int,
    val qclass: Int,
    internal val recursionDesired: Boolean,
    internal val question: ByteArray,
) {
    /** The name is a site the child tried to open, so it stays out of logs. */
    override fun toString(): String = "DnsQuery(type=$type)"
}

class DnsAnswer(val type: Int, val ttl: Long, val data: ByteArray)

class DnsResponse(
    val id: Int,
    val rcode: Int,
    val truncated: Boolean,
    val name: String,
    val type: Int,
    val answers: List<DnsAnswer>,
)

/**
 * Reads and writes just enough DNS to filter names. Every reader returns null for anything that is
 * malformed: packets come from arbitrary apps, and a bad one must not stop the filter.
 */
object DnsMessage {
    const val TYPE_A = 1
    const val TYPE_CNAME = 5
    const val TYPE_AAAA = 28
    const val TYPE_HTTPS = 65
    const val CLASS_IN = 1

    const val RCODE_OK = 0
    const val RCODE_SERVFAIL = 2
    const val RCODE_NXDOMAIN = 3
    const val RCODE_REFUSED = 5

    private const val HEADER_BYTES = 12
    private const val FLAG_RESPONSE = 0x8000
    private const val FLAG_TRUNCATED = 0x0200
    private const val FLAG_RECURSION_DESIRED = 0x0100
    private const val FLAG_RECURSION_AVAILABLE = 0x0080
    private const val OPCODE_MASK = 0x7800

    fun parseQuery(packet: ByteArray): DnsQuery? {
        val reader = DnsReader(packet)
        val header = reader.header() ?: return null
        if (header.flags and (FLAG_RESPONSE or OPCODE_MASK) != 0 || header.questions != 1) return null
        val name = reader.name() ?: return null
        val type = reader.u16() ?: return null
        val qclass = reader.u16() ?: return null
        return DnsQuery(
            id = header.id,
            name = name,
            type = type,
            qclass = qclass,
            recursionDesired = header.flags and FLAG_RECURSION_DESIRED != 0,
            question = packet.copyOfRange(HEADER_BYTES, reader.position),
        )
    }

    fun parseResponse(packet: ByteArray): DnsResponse? {
        val reader = DnsReader(packet)
        val header = reader.header() ?: return null
        if (header.flags and FLAG_RESPONSE == 0 || header.questions != 1) return null
        val name = reader.name() ?: return null
        val type = reader.u16() ?: return null
        reader.u16() ?: return null
        val answers = ArrayList<DnsAnswer>()
        repeat(header.answers) { answers += reader.record() ?: return null }
        return DnsResponse(header.id, header.flags and 0xf, header.flags and FLAG_TRUNCATED != 0, name, type, answers)
    }

    /** Whether [packet] is an answer to [query], so that a stray reply is not passed to an app. */
    fun isAnswerTo(query: DnsQuery, packet: ByteArray): Boolean {
        val response = parseResponse(packet) ?: return false
        return response.id == query.id && response.type == query.type && response.name == query.name
    }

    /** A reply with no records. NXDOMAIN says "no such name"; REFUSED says "not now". */
    fun refuse(query: DnsQuery, rcode: Int = RCODE_REFUSED): ByteArray = reply(query, rcode, emptyList(), 0)

    /** Answers an A or AAAA question with [addresses] of the matching length. */
    fun answer(query: DnsQuery, addresses: List<ByteArray>, ttlSeconds: Int): ByteArray {
        val size = when (query.type) {
            TYPE_A -> 4
            TYPE_AAAA -> 16
            else -> throw IllegalArgumentException("only address questions can be answered")
        }
        require(addresses.all { it.size == size }) { "address has the wrong length for the question" }
        return reply(query, RCODE_OK, addresses, ttlSeconds)
    }

    /** A copy of [packet] under another id, for matching replies to the app that asked. */
    fun withId(packet: ByteArray, id: Int): ByteArray {
        require(packet.size >= HEADER_BYTES)
        return packet.copyOf().also { it.putU16(0, id) }
    }

    private fun reply(query: DnsQuery, rcode: Int, addresses: List<ByteArray>, ttl: Int): ByteArray {
        val out = ByteArray(HEADER_BYTES + query.question.size + addresses.sumOf { 12 + it.size })
        val recursion = if (query.recursionDesired) FLAG_RECURSION_DESIRED else 0
        out.putU16(0, query.id)
        out.putU16(2, FLAG_RESPONSE or recursion or FLAG_RECURSION_AVAILABLE or rcode)
        out.putU16(4, 1)
        out.putU16(6, addresses.size)
        query.question.copyInto(out, HEADER_BYTES)
        var at = HEADER_BYTES + query.question.size
        for (address in addresses) {
            out.putU16(at, 0xc000 or HEADER_BYTES)
            out.putU16(at + 2, query.type)
            out.putU16(at + 4, query.qclass)
            out.putU16(at + 6, ttl ushr 16)
            out.putU16(at + 8, ttl and 0xffff)
            out.putU16(at + 10, address.size)
            address.copyInto(out, at + 12)
            at += 12 + address.size
        }
        return out
    }
}
