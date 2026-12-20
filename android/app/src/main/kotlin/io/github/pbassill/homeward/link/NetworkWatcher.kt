package io.github.pbassill.homeward.link

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import io.github.pbassill.homeward.Logs

/** Tells the engine about a new network at once, rather than leaving it to find out by waiting. */
class NetworkWatcher(private val connectivity: ConnectivityManager, private val engine: LinkEngine) {
    private var current: Network? = null
    private var works = false

    fun start() {
        try {
            connectivity.registerDefaultNetworkCallback(callback)
        } catch (e: RuntimeException) {
            // Reconnecting still works without it, only more slowly.
            Logs.warn("could not watch the network", e)
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network == current) return
            current = network
            works = false
            engine.reconnect()
        }

        /** A network is announced before Android has checked that it reaches the internet. */
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val worksNow = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (worksNow && !works) engine.nudge()
            works = worksNow
        }

        override fun onLost(network: Network) {
            if (network == current) current = null
        }
    }
}
