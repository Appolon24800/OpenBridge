package org.openbridge.app

/**
 * What Android tells the app. The app is in Rust, in `libopenbridge.so`; docs/rust/contracts.md has the
 * meaning of each call and the form of the JSON texts. Rust finds these methods by their names.
 */
object Native {
    init {
        System.loadLibrary("openbridge")
    }

    external fun start(filesDir: String, databaseDir: String, legacyPrefs: String, phone: String)
    external fun resume()
    external fun serviceUp()
    external fun serviceFailed(message: String)
    external fun serviceGone()
    external fun networkChanged(type: Int, metered: Boolean)
    external fun bluetoothChanged(on: Boolean)
    external fun permissionsChanged()
    external fun windowVisible(visible: Boolean)
    external fun unlocked()
    external fun safeArea(top: Int, bottom: Int)
    external fun themeChanged()
    external fun back(): Boolean
    external fun framesDrawn(): Boolean

    external fun wantsNotification(packageName: String, flags: Int, template: String?, category: String?): Boolean
    external fun listenerConnected(notifications: String, images: Array<ByteArray>)
    external fun listenerGone()
    external fun notificationPosted(notification: String, images: Array<ByteArray>)
    external fun notificationRemoved(notification: String)

    external fun mediaChanged()
    external fun audioChanged(outputs: Boolean)

    external fun bondedChanged()
    external fun deviceNear(address: String)
    external fun keyMissing(address: String)
    external fun diagnostic(line: String)
    external fun scanResult(address: String, name: String?, rssi: Int, record: ByteArray)
    external fun scanFailed(message: String)
    external fun watchHeard(address: String, name: String?, rssi: Int, record: ByteArray)
    external fun watchListenFailed(message: String)
    external fun woken()
    external fun gattEvent(event: String, status: Int, data: ByteArray?)
    external fun healthPermissionsAnswered(granted: Int)
}
