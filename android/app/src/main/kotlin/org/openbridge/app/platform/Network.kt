package org.openbridge.app.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.openbridge.app.Native

/**
 * Reports the phone's default network while the service runs, in the numbers of the watch's proxy
 * protocol. The values come with the callback: asking for the active network inside one can still give
 * the network before the change.
 */
internal class NetworkReports(context: Context) {
    private val connectivity: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    private var registered = false

    /** What Rust was told last. Android reports each change of the signal strength too, many times a minute. */
    private var told: Pair<Int, Boolean>? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = tell(NONE, false)

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = report(capabilities)
    }

    fun start() {
        val connectivity = connectivity ?: return
        if (registered) return
        // Without a network the callback stays silent until there is one.
        if (connectivity.activeNetwork == null) tell(NONE, false)
        registered = try {
            connectivity.registerDefaultNetworkCallback(callback)
            true
        } catch (_: RuntimeException) {
            // Not permitted, or too many callbacks: the state stays unknown.
            false
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        connectivity?.unregisterNetworkCallback(callback)
        synchronized(this) { told = null }
    }

    @Synchronized
    private fun tell(type: Int, metered: Boolean) {
        val state = type to metered
        if (state == told) return
        told = state
        Native.networkChanged(type, metered)
    }

    private fun report(capabilities: NetworkCapabilities) {
        val metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        tell(typeOf(capabilities), metered)
    }

    private fun typeOf(capabilities: NetworkCapabilities): Int = when {
        // A VPN also names the networks it runs over, so it comes first.
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> 4
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 0
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> 2
        else -> 5
    }

    private companion object {
        const val NONE = -1
    }
}
