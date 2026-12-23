package org.openbridge.app

import android.annotation.SuppressLint
import android.content.Context
import org.openbridge.app.platform.Apps
import org.openbridge.app.platform.Association
import org.openbridge.app.platform.Audio
import org.openbridge.app.platform.Bluetooth
import org.openbridge.app.platform.Diagnostics
import org.openbridge.app.platform.GattTransfer
import org.openbridge.app.platform.Health
import org.openbridge.app.platform.MediaSessions
import org.openbridge.app.platform.NotificationActions
import org.openbridge.app.platform.Notifications
import org.openbridge.app.platform.Phone
import org.openbridge.app.platform.Presence
import org.openbridge.app.platform.Scan
import org.openbridge.app.platform.Sockets
import org.openbridge.app.platform.WindowRequests
import org.openbridge.app.service.ServiceControl

/**
 * What Rust asks of Android: one method per call of docs/rust/contracts.md, each handed to the file of
 * its topic. Rust calls them by name from any thread, and an exception reaches it as an error.
 */
@SuppressLint("StaticFieldLeak") // the application context, which lives as long as the process
object Platform {
    lateinit var context: Context
        private set

    fun attach(application: Context) {
        context = application
    }

    @JvmStatic fun startService(title: String, text: String) = ServiceControl.start(title, text)
    @JvmStatic fun updateService(title: String, text: String) = ServiceControl.update(title, text)
    @JvmStatic fun stopService() = ServiceControl.stop()

    @JvmStatic fun permissions(): String = Phone.permissions(context)
    @JvmStatic fun phone(): String = Phone.describe(context)
    @JvmStatic fun look(): String = Phone.look(context)
    @JvmStatic fun timeZone(): String = Phone.timeZone()

    @JvmStatic fun openRfcomm(address: String, uuid: String): Int = Sockets.open(address, uuid)
    @JvmStatic fun connectRfcomm(handle: Int) = Sockets.connect(handle)
    @JvmStatic fun listenRfcomm(name: String, uuid: String): Int = Sockets.listen(name, uuid)
    @JvmStatic fun accept(handle: Int): Int = Sockets.accept(handle)
    @JvmStatic fun remoteAddress(handle: Int): String = Sockets.remoteAddress(handle)
    @JvmStatic fun read(handle: Int, buffer: ByteArray): Int = Sockets.read(handle, buffer)
    @JvmStatic fun write(handle: Int, data: ByteArray) = Sockets.write(handle, data)
    @JvmStatic fun close(handle: Int) = Sockets.close(handle)

    @JvmStatic fun bonded(): String = Bluetooth.bonded()
    @JvmStatic fun createBond(address: String): Boolean = Bluetooth.createBond(address)
    @JvmStatic fun isLinked(address: String): Boolean = Diagnostics.isLinked(address)
    @JvmStatic fun fetchServices(address: String): Boolean = Diagnostics.fetchServices(address)
    @JvmStatic fun snapshot(): String = Diagnostics.snapshot()
    @JvmStatic fun systemLog(): String = Diagnostics.systemLog()
    @JvmStatic fun shareLog(path: String) = Diagnostics.shareLog(path)

    @JvmStatic fun startScan() = Scan.start()
    @JvmStatic fun stopScan() = Scan.stop()
    @JvmStatic fun listenForWatch(on: Boolean) = Presence.listen(on)
    @JvmStatic fun wakeIn(millis: Long) = Presence.wakeIn(millis)
    @JvmStatic fun stayAwake(millis: Long) = Presence.stayAwake(millis)

    @JvmStatic
    fun gattStart(address: String, service: String, characteristic: String, mtu: Int, request: ByteArray) =
        GattTransfer.start(address, service, characteristic, mtu, request)

    @JvmStatic fun gattStop() = GattTransfer.stop()

    @JvmStatic fun associate(address: String?) = Association.associate(address)
    @JvmStatic fun associations(): String = Association.addresses()
    @JvmStatic fun requestNearby() = WindowRequests.nearby()
    @JvmStatic fun requestPostNotifications() = WindowRequests.postNotifications()
    @JvmStatic fun openNotificationAccess() = WindowRequests.openNotificationAccess()
    @JvmStatic fun openBluetoothSettings() = WindowRequests.openBluetoothSettings()

    @JvmStatic fun cancelNotification(key: String) = Notifications.cancel(key)
    @JvmStatic fun cancelNotificationNow(key: String) = Notifications.cancelNow(key)
    @JvmStatic fun refreshNotifications() = Notifications.refresh()

    @JvmStatic
    fun runAction(path: String, action: Int, inputs: String): Boolean = NotificationActions.run(path, action, inputs)

    @JvmStatic fun forgetActions(paths: String) = NotificationActions.keepOnly(paths)

    @JvmStatic fun followMedia(on: Boolean) = MediaSessions.follow(on)
    @JvmStatic fun mediaSessions(): String = MediaSessions.describe()
    @JvmStatic fun audio(): String = Audio.describe()

    @JvmStatic
    fun mediaCommand(token: Long, command: String, value: String?): Boolean = MediaSessions.command(token, command, value)

    @JvmStatic fun setVolume(volume: Int) = Audio.setVolume(volume)
    @JvmStatic fun adjustVolume(direction: Int) = Audio.adjust(direction)

    @JvmStatic fun appInfo(packageName: String): String = Apps.info(packageName)

    @JvmStatic
    fun appIcon(packageName: String, pixels: Int, format: String): ByteArray? = Apps.icon(packageName, pixels, format)

    @JvmStatic fun installedApps(): String = Apps.installed()

    @JvmStatic fun healthStatus(): String = Health.status()
    @JvmStatic fun healthInsert(records: String): String = Health.insert(records)
    @JvmStatic fun healthDelete(type: String, ids: String): String = Health.delete(type, ids)
    @JvmStatic fun healthDeleteAll(): String = Health.deleteAll()
    @JvmStatic fun requestHealthPermissions() = WindowRequests.healthPermissions()
    @JvmStatic fun openHealthSettings() = WindowRequests.openHealthSettings()
}
