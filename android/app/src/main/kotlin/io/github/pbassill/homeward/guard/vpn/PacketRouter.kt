package io.github.pbassill.homeward.guard.vpn

import io.github.pbassill.homeward.core.net.UdpPacket

/**
 * Decides what happens to each packet that enters the tunnel. Only DNS for our own addresses is ever
 * answered. Everything else is dropped, which is the whole of BLOCK mode.
 */
class PacketRouter(
    private val answers: DnsAnswers,
    private val mtu: Int,
    elapsed: () -> Long,
    private val send: (ByteArray) -> Unit,
) {
    private val tcp = DnsTcpServer(answers, elapsed, mtu, send)

    fun receive(buffer: ByteArray, length: Int) {
        val packet = IpPacket.parse(buffer, length) ?: return
        if (!TunnelSpec.isDnsServer(packet.destination)) return
        when (packet.protocol) {
            IpPacket.UDP -> UdpPacket.parse(buffer, length)?.let(::receiveUdp)
            IpPacket.TCP -> TcpSegment.parse(packet)?.let(::receiveTcp)
        }
    }

    /** Whether [tick] must be called about once a second. */
    val needsTimer: Boolean get() = tcp.open > 0

    fun tick() = tcp.tick()

    fun close() = tcp.clear()

    private fun receiveUdp(packet: UdpPacket) {
        if (packet.destinationPort != DNS_PORT) return
        val room = mtu - (if (packet.source.size == 4) IPV4_OVERHEAD else IPV6_OVERHEAD)
        answers.ask(packet.payload, room) { answer -> if (answer != null && answer.size <= room) send(packet.reply(answer)) }
    }

    /** Refuses encrypted DNS and anything else at once, so that the phone does not wait before it uses port 53. */
    private fun receiveTcp(segment: TcpSegment) {
        if (segment.destinationPort == DNS_PORT) tcp.receive(segment) else if (!segment.isRst) send(segment.refusal().encode())
    }

    private companion object {
        const val DNS_PORT = 53
        const val IPV4_OVERHEAD = 28
        const val IPV6_OVERHEAD = 48
    }
}
