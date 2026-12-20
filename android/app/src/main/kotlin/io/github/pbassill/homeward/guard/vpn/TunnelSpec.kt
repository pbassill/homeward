package io.github.pbassill.homeward.guard.vpn

/** FILTER lets the internet through and filters names. BLOCK lets nothing through. */
enum class TunnelMode { FILTER, BLOCK }

data class Subnet(val address: String, val prefix: Int)

/**
 * What the tunnel is made of. There is deliberately nowhere to say that apps may bypass it.
 *
 * @property excluded apps that use the network as though there were no tunnel. Always exactly this app, so that an
 * SOS gets out whatever the rules are, and [NETWORK_LOCATION], so that it can say where the child is.
 */
data class TunnelSpec(
    val addresses: List<Subnet>,
    val dnsServers: List<String>,
    val routes: List<Subnet>,
    val excluded: List<String>,
    val mtu: Int,
) {
    companion object {
        /** In a range kept for testing networks (RFC 2544), so it clashes with no home or hotel Wi-Fi. */
        private const val IPV4_SELF = "198.18.53.1"
        private const val IPV4_DNS = "198.18.53.2"
        private const val IPV6_SELF = "fd53:686f:6d65:7764::1"
        private const val IPV6_DNS = "fd53:686f:6d65:7764::2"
        private const val MTU = 1_500

        /**
         * The part of GrapheneOS that finds the phone by the Wi-Fi around it. Indoors there is often nothing else. It
         * asks one server about Wi-Fi networks and shows no pages, so it is no way round the internet times.
         */
        const val NETWORK_LOCATION = "app.grapheneos.networklocation"

        private val ipv4Dns = byteArrayOf(198.toByte(), 18, 53, 2)
        private val ipv6Dns = byteArrayOf(0xfd.toByte(), 0x53, 0x68, 0x6f, 0x6d, 0x65, 0x77, 0x64, 0, 0, 0, 0, 0, 0, 0, 2)

        fun isDnsServer(address: ByteArray): Boolean = address.contentEquals(ipv4Dns) || address.contentEquals(ipv6Dns)

        fun of(mode: TunnelMode, ownPackage: String): TunnelSpec = TunnelSpec(
            addresses = listOf(Subnet(IPV4_SELF, 32), Subnet(IPV6_SELF, 128)),
            dnsServers = listOf(IPV4_DNS, IPV6_DNS),
            routes = when (mode) {
                TunnelMode.FILTER -> listOf(Subnet(IPV4_DNS, 32), Subnet(IPV6_DNS, 128))
                TunnelMode.BLOCK -> listOf(Subnet("0.0.0.0", 0), Subnet("::", 0))
            },
            excluded = listOf(ownPackage, NETWORK_LOCATION),
            mtu = MTU,
        )
    }
}
