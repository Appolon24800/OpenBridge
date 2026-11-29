package org.openbridge.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.openbridge.app.OpenBridgeApp
import org.openbridge.app.R
import org.openbridge.app.bridge
import org.openbridge.app.bridge.LogKind
import org.openbridge.app.bridge.TransportMode
import org.openbridge.app.ui.MainActivity
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.StreamPair
import org.openbridge.datalayer.session.StreamPairFactory
import org.openbridge.datalayer.session.TcpStreamPairFactory
import org.openbridge.datalayer.session.isActive
import org.openbridge.datalayer.session.label
import org.openbridge.transport.bt.AndroidRfcomm
import org.openbridge.transport.bt.RfcommClient
import org.openbridge.transport.bt.RfcommConnectPolicy
import org.openbridge.transport.bt.WearUuids
import org.openbridge.proxy.ActiveNetworkState
import org.openbridge.proxy.Flow15AndroidServer
import org.openbridge.proxy.Flow15Relay
import org.openbridge.proxy.Flow15RelayEvent

/**
 * Foreground service (type connectedDevice) that keeps the data-layer session alive. The session itself
 * lives in [org.openbridge.datalayer.session.SessionManager] (owned by BridgeController); this service picks
 * the transport, starts/stops the session and stays in the foreground while the session is active.
 *
 * Transports (EXTRA_MODE):
 * - REAL: [RfcommClient] + RfcommSocketAdapter to the watch's 5e8945b0-… data-layer record. One RFCOMM try per
 *   attempt; SessionManager does the backoff.
 * - DEV_TCP: plain TCP to EXTRA_HOST:EXTRA_PORT (the S1.3 fake watch; `adb reverse tcp:5601 tcp:5601`).
 */
class ConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null
    private var proxyHost: ProxyHost? = null
    private var transferClient: TransferGattClient? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                if (bridge.transferRunning.value) {
                    bridge.log(LogKind.ERROR, "Cannot connect while a BLE transfer is running")
                    return START_NOT_STICKY
                }
                val mode = intent.getStringExtra(EXTRA_MODE)?.let { runCatching { TransportMode.valueOf(it) }.getOrNull() }
                    ?: TransportMode.REAL
                val factory = buildFactory(mode, intent)
                if (!goForeground(factory?.description ?: mode.title)) return START_NOT_STICKY
                if (factory == null) {
                    stopNow()
                    return START_NOT_STICKY
                }
                reconcileProxy(mode)
                if (bridge.session.state.value.isActive) {
                    bridge.log(LogKind.INFO, "Session already running")
                } else {
                    bridge.startFrameDump(mode)
                    // The bridges still speak the loopback test format, which must never reach the real watch.
                    if (mode == TransportMode.REAL) {
                        bridge.log(LogKind.INFO, "Bridges held: real watch message formats are not implemented yet")
                    } else {
                        bridge.startBridges()
                    }
                    val transferAccounts = intent.getStringArrayListExtra(EXTRA_TRANSFER_ACCOUNTS)?.toSet()
                    intent.removeExtra(EXTRA_TRANSFER_ACCOUNTS)
                    bridge.session.connect(factory, transferAccounts, retryBeforeFirstHandshake = mode == TransportMode.DEV_TCP)
                }
                observe()
            }
            ACTION_TRANSFER -> {
                val address = intent.getStringExtra(EXTRA_ADDRESS)
                if (address == null || !hasConnectPermission()) {
                    bridge.log(LogKind.ERROR, "GATT transfer requires a selected watch and BLUETOOTH_CONNECT")
                    return START_NOT_STICKY
                }
                if (transferClient != null) {
                    bridge.log(LogKind.INFO, "GATT transfer already running")
                    return START_NOT_STICKY
                }
                if (bridge.session.state.value.isActive) {
                    bridge.log(LogKind.ERROR, "Disconnect the watch before asking for a transfer")
                    return START_NOT_STICKY
                }
                if (!goForeground("GATT transfer")) return START_NOT_STICKY
                bridge.log(LogKind.INFO, "Starting Samsung transfer-channel GATT session to $address")
                bridge.setTransferRunning(true)
                lateinit var client: TransferGattClient
                client = TransferGattClient(this, address, { logTransfer(LogKind.INFO, it) }) { result ->
                    if (transferClient === client) transferClient = null
                    bridge.setTransferRunning(false)
                    logTransfer(if (result.success) LogKind.INFO else LogKind.ERROR, result.message)
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                transferClient = client
                client.start()
            }
            ACTION_DISCONNECT -> {
                bridge.stopBridges()
                // Graceful close blocks for up to a few seconds (channel CLOSE frames, then socket close).
                Thread({ bridge.session.disconnect() }, "openbridge-disconnect").start()
                if (observer == null) stopNow()
            }
            ACTION_PROXY_CHANGED -> reconcileProxy(bridge.mode.value)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        transferClient?.close()
        transferClient = null
        bridge.setTransferRunning(false)
        proxyHost?.stop()
        proxyHost = null
        bridge.stopFrameDump()
        bridge.stopBridges()
        // System-initiated stop: do not leave a session running without a foreground service.
        if (bridge.session.state.value.isActive) bridge.session.disconnect(awaitMillis = 0)
        super.onDestroy()
    }

    private fun logTransfer(kind: LogKind, message: String) {
        bridge.log(kind, message)
        if (bridge.devTcpAvailable) {
            Log.println(if (kind == LogKind.ERROR) Log.WARN else Log.INFO, "OpenBridgeTransfer", message)
        }
    }

    /** Mirrors the session state into the notification; leaves the foreground once the session ends. */
    private fun observe() {
        if (observer != null) return
        observer = scope.launch {
            bridge.session.state.collect { state ->
                if (state.isActive) {
                    updateNotification(state)
                } else {
                    if (state is SessionState.Failed) bridge.log(LogKind.ERROR, "Session failed: ${state.reason}")
                    stopNow()
                }
            }
        }
    }

    private fun buildFactory(mode: TransportMode, intent: Intent): StreamPairFactory? = when (mode) {
        TransportMode.DEV_TCP -> {
            val host = intent.getStringExtra(EXTRA_HOST)
            val port = intent.getIntExtra(EXTRA_PORT, -1)
            if (!bridge.devTcpAvailable) {
                bridge.log(LogKind.ERROR, "DEV-TCP is only available in debug builds")
                null
            } else if (host.isNullOrBlank() || port !in 1..65535) {
                bridge.log(LogKind.ERROR, "DEV-TCP: bad host:port")
                null
            } else {
                TcpStreamPairFactory(host, port)
            }
        }
        TransportMode.REAL -> rfcommFactory(intent.getStringExtra(EXTRA_ADDRESS))
    }

    private fun rfcommFactory(address: String?): StreamPairFactory? {
        if (address == null) {
            bridge.log(LogKind.ERROR, "No target address")
            return null
        }
        if (!hasConnectPermission()) {
            bridge.log(LogKind.ERROR, "BLUETOOTH_CONNECT not granted")
            return null
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            bridge.log(LogKind.ERROR, "Bluetooth is off or unavailable")
            return null
        }
        // One secure RFCOMM try per SessionManager attempt; SessionManager owns the backoff.
        val client = AndroidRfcomm.client(adapter, RfcommConnectPolicy(maxAttempts = 1))
        return RfcommStreamPairFactory(client, address)
    }

    private fun notificationFor(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, OpenBridgeApp.CHANNEL_CONNECTION)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun goForeground(label: String): Boolean = try {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notificationFor("Watch link: $label"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        true
    } catch (e: RuntimeException) {
        // SecurityException (missing FGS-type prerequisites) or ForegroundServiceStartNotAllowedException.
        bridge.log(LogKind.ERROR, "Cannot start foreground service: ${e.message}")
        stopSelf()
        false
    }

    private fun updateNotification(state: SessionState) {
        val text = when (state) {
            is SessionState.Connected -> "Connected to ${state.peerNodeId} via ${state.target}"
            is SessionState.Connecting -> "Connecting (${state.phase.name.lowercase()}, attempt ${state.attempt}): ${state.target}"
            is SessionState.Reconnecting -> "Reconnecting in ${state.delayMillis / 1000} s: ${state.target}"
            else -> state.label
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notificationFor(text))
    }

    private fun stopNow() {
        proxyHost?.stop()
        bridge.stopBridges()
        bridge.stopFrameDump()
        observer?.cancel()
        observer = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun reconcileProxy(mode: TransportMode) {
        if (mode != TransportMode.REAL && proxyHost == null) return
        val host = proxyHost ?: ProxyHost(
            lifecycleFactory = ::createProxyLifecycle,
            onStatus = bridge::updateProxyStatus,
            onLog = { text, error -> bridge.log(if (error) LogKind.ERROR else LogKind.INFO, text) },
        ).also { proxyHost = it }
        host.reconcile(mode, bridge.proxyEnabled.value)
    }

    private fun createProxyLifecycle(onEvent: (Flow15RelayEvent) -> Unit): ProxyLifecycle {
        if (!hasConnectPermission()) error("BLUETOOTH_CONNECT not granted")
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            ?: error("Bluetooth is unavailable")
        if (!adapter.isEnabled) error("Bluetooth is off")
        val watchAddress = bridge.target.value?.address ?: error("No watch selected")
        val connectivity = getSystemService(ConnectivityManager::class.java)
            ?: error("Network service is unavailable")
        val relay = Flow15Relay(networkState = { activeNetworkState(connectivity) }, eventListener = onEvent)
        val servers = listOf(
            Flow15AndroidServer(adapter, relay, watchAddress),
            Flow15AndroidServer(adapter, relay, watchAddress, Flow15AndroidServer.FLOW_UUID, "Flow"),
        )
        return object : ProxyLifecycle {
            @SuppressLint("MissingPermission")
            override fun start() = servers.forEach { it.start() }

            @SuppressLint("MissingPermission")
            override fun stop() {
                servers.forEach { it.stop() }
                relay.close()
            }
        }
    }

    private fun activeNetworkState(connectivity: ConnectivityManager): ActiveNetworkState {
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

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /** REAL transport: RFCOMM to [address] / data-layer UUID, as a java.net.Socket via RfcommSocketAdapter. */
    private class RfcommStreamPairFactory(private val client: RfcommClient, private val address: String) : StreamPairFactory {
        override val description: String = "RFCOMM $address / ${WearUuids.DATA_LAYER}"

        override fun open(): StreamPair = StreamPair.ofSocket(client.connect(address, WearUuids.DATA_LAYER), description)

        override fun cancel() = client.cancel()
    }

    companion object {
        const val ACTION_CONNECT = "org.openbridge.action.CONNECT"
        const val ACTION_TRANSFER = "org.openbridge.action.TRANSFER"
        const val ACTION_DISCONNECT = "org.openbridge.action.DISCONNECT"
        const val ACTION_PROXY_CHANGED = "org.openbridge.action.PROXY_CHANGED"
        const val EXTRA_MODE = "mode"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_TRANSFER_ACCOUNTS = "transferAccounts"
        private const val NOTIFICATION_ID = 1
    }
}
