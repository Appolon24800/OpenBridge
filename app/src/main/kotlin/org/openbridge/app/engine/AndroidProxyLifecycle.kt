package org.openbridge.app.engine

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.openbridge.proxy.ActiveNetworkState
import org.openbridge.proxy.Flow15AndroidServer
import org.openbridge.proxy.Flow15Relay
import org.openbridge.proxy.Flow15RelayEvent

/**
 * The Android listener of the watch's internet proxy: core/proxy's relay behind two RFCOMM servers
 * that only the saved watch may attach to (status/2026-11-29-proxy-recycle.md).
 *
 * The Galaxy Watch6 Classic dials the legacy Flow UUID `fafbdd20-…`; the Flow15 UUID `e9dc66d5-…` is
 * served as well. A missing permission, Bluetooth off, no saved watch or no network service throws,
 * which the proxy controller shows as an error.
 */
class AndroidProxyLifecycle(
    private val context: Context,
    private val watchAddress: () -> String?,
) : ((Flow15RelayEvent) -> Unit) -> ProxyLifecycle {
    override fun invoke(onEvent: (Flow15RelayEvent) -> Unit): ProxyLifecycle {
        if (!hasConnectPermission(context)) error("BLUETOOTH_CONNECT not granted")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: error("Bluetooth is unavailable")
        val watchAddress = watchAddress() ?: error("No watch selected")
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
            ?: error("Network service is unavailable")
        val relay = Flow15Relay(networkState = { activeNetworkState(connectivity) }, eventListener = onEvent)
        val servers = listOf(
            Flow15AndroidServer(adapter, relay, watchAddress),
            Flow15AndroidServer(adapter, relay, watchAddress, Flow15AndroidServer.FLOW_UUID, "Flow"),
        )
        return object : ProxyLifecycle {
            private var started = false
            private val bluetoothReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                        intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
                    ) tryStart()
                }
            }

            @SuppressLint("MissingPermission") // checked before the lifecycle is created
            private fun tryStart() {
                if (started || !adapter.isEnabled) return
                try {
                    servers.forEach { it.start() }
                    started = true
                } catch (_: Throwable) {
                    servers.forEach { runCatching { it.stop() } }
                    // Bluetooth restart closes the old server. The state receiver retries after it is on.
                }
            }

            @SuppressLint("MissingPermission") // checked above
            override fun start() {
                context.registerReceiver(bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
                if (!adapter.isEnabled) return
                tryStart()
            }

            @SuppressLint("MissingPermission") // checked above
            override fun stop() {
                runCatching { context.unregisterReceiver(bluetoothReceiver) }
                servers.forEach { it.stop() }
                relay.close()
            }

            override fun networkChanged() = relay.networkChanged()
        }
    }
}

/**
 * Reports the phone's default network while it runs, through ConnectivityManager's default network
 * callback. It is what the relay reads for the watch and what the Internet screen shows.
 */
class NetworkMonitor(private val context: Context, private val onChanged: (ActiveNetworkState) -> Unit) {
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
        if (callback != null) return
        val registered = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = report()

            override fun onLost(network: android.net.Network) = report()

            override fun onCapabilitiesChanged(network: android.net.Network, networkCapabilities: NetworkCapabilities) = report()
        }
        try {
            connectivity.registerDefaultNetworkCallback(registered)
        } catch (_: RuntimeException) {
            // No network service or not permitted: the state stays unknown.
            return
        }
        callback = registered
        report()
    }

    fun stop() {
        val registered = callback ?: return
        callback = null
        runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(registered) }
    }

    private fun report() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
        onChanged(activeNetworkState(connectivity))
    }
}

/** The phone's default network in the form the watch's proxy protocol uses (Flow15Protocol.kt). */
fun activeNetworkState(connectivity: ConnectivityManager): ActiveNetworkState {
    val capabilities = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        ?: return ActiveNetworkState(-1, 0)
    val networkType = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> 4
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 0
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> 2
        else -> -1
    }
    val metered = if (connectivity.isActiveNetworkMetered) 1 else 0
    return ActiveNetworkState(networkType, metered)
}
