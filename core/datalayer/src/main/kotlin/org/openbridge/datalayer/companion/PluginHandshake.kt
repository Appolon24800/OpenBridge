// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.companion

import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.Connect
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * This phone as the stock Galaxy Watch6 plugin describes it to the watch. The stock plugin reads every
 * field from the phone when it builds a message. The app's engine fills it from Android.
 *
 * Wire evidence: S21 capture of 2026-11-27, packets 1752 (feature exchange) and 1772 (status exchange).
 * Where the capture shows only the S21's value and OpenBridge picks another, the comment says "inferred".
 */
public class PluginInfo(
    /**
     * The name the watch keeps for its phone. The stock plugin sends the device name of the phone's
     * settings, "Galaxy S21 5G" on the capture's phone. OpenBridge sends the phone name setting, or the
     * model when that is empty.
     */
    public val deviceName: String,
    /** `Build.MODEL`. The capture's phone sent "SM-G991U1". */
    public val modelNumber: String,
    /** `Build.BRAND`. The capture's phone sent "samsung". */
    public val vendor: String,
    public val isTablet: Boolean,
    /** `Locale.getDefault()`. The watch switches to this locale when it differs from its own. */
    public val locale: Locale,
    /** `TimeZone.getDefault()`. The watch switches to this zone when it differs from its own. */
    public val timeZone: TimeZone,
    /** `Build.VERSION.RELEASE`. The capture's phone sent "15". */
    public val devicePlatformVersion: String,
    /** `Build.VERSION.SDK_INT`. It is a string on the wire. The capture's phone sent "35". */
    public val sdkVersion: Int,
    /** The build id, `Build.ID`. The capture's phone sent "AP3A.240905.015.A2.G991U1UESJHZB1". */
    public val swVersion: String,
    /** inferred: 0, because a phone without One UI has no One UI version. The capture's phone sent 70000. */
    public val oneUiVersion: Int = 0,
    /** The plugin version OpenBridge behaves like. The watch gates features on it, so it stays the stock value. */
    public val pluginVersion: String = STOCK_PLUGIN_VERSION,
    /** inferred: empty, as the capture's phone sent for both. */
    public val mcc: String = "",
    public val mnc: String = "",
    /** inferred: empty. The capture's phone sent the country of its SIM, "fr". */
    public val simCountry: String = "",
    /** inferred: false, as the capture's phone sent. True makes the watch show a roaming popup. */
    public val roaming: Boolean = false,
    /** inferred: true, as the capture's phone sent. It means file-based encryption. */
    public val fbeMode: Boolean = true,
) {
    public companion object {
        /** Plugin 2.2.13.26071051, the build of the Galaxy S21 capture of 2026-11-27. */
        public const val STOCK_PLUGIN_VERSION: String = "2.2.13.26071051"
    }
}

/**
 * The messages the stock plugin sends when the data-layer connection is up, in its order. On a stock
 * phone they go out between the two `Connect` frames and the sync (S21 capture, packets 1748 to 1796).
 *
 * They announce the phone: the watch keeps `deviceName` as the name of its phone, which is why a watch
 * that last saw a Galaxy S21 keeps showing that name until this exchange arrives. The rest are feature
 * exchanges and requests the watch's extension answers on its own.
 *
 * This is a [TransportListener] that forwards every callback to [delegate] and sends the burst once the
 * handshake completed. [info] is read per connection, so a settings change applies on the next connect.
 */
public class PluginHandshake(
    private val info: () -> PluginInfo,
    private val delegate: TransportListener = object : TransportListener {},
    private val enabled: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * The Bluetooth address of the watch. The stock plugin sends it as `deviceBtName`, and the watch
     * echoes it as `deviceId` in its answers. Read per connection. Null sends an empty value.
     */
    private val watchBluetoothAddress: () -> String? = { null },
    /** One line per message handed to the connection, for the app log. */
    private val onMessage: (String) -> Unit = {},
) : TransportListener by delegate {
    /** The connection the burst was sent on, or null. Guards against a second handshake on one connection. */
    private val sentOn = AtomicReference<TransportConnection?>(null)

    override fun onHandshakeComplete(connection: TransportConnection, remote: Connect) {
        send(connection, remote.id, clock())
        delegate.onHandshakeComplete(connection, remote)
    }

    override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
        sentOn.compareAndSet(connection, null)
        delegate.onDisconnected(connection, cause)
    }

    /**
     * Queues the burst on [connection], addressed to [watchNodeId] (the peer when null). Does nothing
     * when [enabled] is off, the connection is closed, or the burst was already sent on it.
     */
    public fun send(connection: TransportConnection, watchNodeId: String?, now: Long = clock()) {
        if (!enabled() || !connection.isOpen || !sentOn.compareAndSet(null, connection)) return
        val watch = watchNodeId ?: connection.peerNodeId.orEmpty()
        val burst = try {
            messages(info(), watch, now, watchBluetoothAddress().orEmpty())
        } catch (e: RuntimeException) {
            // A value this phone could not provide must not stop the rest of the chain.
            sentOn.compareAndSet(connection, null)
            onMessage("not sent: $e")
            return
        }
        val owner = CompanionProfile.SAMSUNG_PLUGIN
        for ((path, data) in burst) {
            connection.sendRpc(path, data, owner.packageName, owner.signatureDigest)
            onMessage("$path (${data.size} bytes)")
        }
    }

    public companion object {
        /** The paths of the burst, in wire order. The status path carries two messages, as on the stock phone. */
        public val PATHS: List<String> = listOf(
            "/settings/rpc", "/timezone/rpc", "/wcs_extension/internal/feature", "/wcs_extension/quickaction/info",
            "/wcs_extension/internal/packages", "/wcs_extension/internal/status", "/wcs_extension/internal/status",
            "/wcs_extension/internal/connection", "/wcs_extension/sysui/widget", "/wcs_extension/sysui/notification/bridge",
            "/battery/refresh", "/wcs_extension/sysui/nowbar/settings",
        )

        /** Ten days ahead. The stock plugin reads the offset after the next time change there. */
        private const val OFFSET_LOOKAHEAD_MILLIS = 10L * 24 * 60 * 60 * 1000

        /**
         * The burst for [info], addressed to [watchNodeId]. [now] is the phone clock in ms.
         * [watchBluetoothAddress] is the value of `deviceBtName`.
         */
        public fun messages(
            info: PluginInfo,
            watchNodeId: String,
            now: Long,
            watchBluetoothAddress: String = "",
        ): List<Pair<String, ByteArray>> {
            val tz = info.timeZone
            val feature = jsonObject(
                "data" to jsonObject(
                    "deviceBtName" to jsonString(watchBluetoothAddress),
                    // inferred: a fixed screen size. The stock plugin reports the window without the system bars
                    // (1080 by 2320 on the capture's phone). None of the decompiled watch apps reads these.
                    "screenWidth" to jsonString("1080"),
                    "screenHeight" to jsonString("2340"),
                    "deviceName" to jsonString(info.deviceName),
                    "modelNumber" to jsonString(info.modelNumber),
                    "vender" to jsonString(info.vendor),
                    "isTablet" to jsonString(info.isTablet),
                    // inferred: no sales code, because a phone without One UI has none. The capture's phone sent "XAA".
                    "csc" to jsonString(""),
                    "locale" to jsonString("${info.locale.language}_${info.locale.country}"),
                    "timezone" to jsonString(tz.id),
                    "time" to jsonString(now.toString()),
                    // inferred: "false", as the capture's phone sent. It marks Samsung's lighter software.
                    "sepLiteDevice" to jsonString("false"),
                ),
                "deviceId" to jsonString(watchNodeId),
                "msgId" to jsonString("feature_exchange"),
                "msgType" to "2",
                "reason" to "0",
                "result" to "0",
            )
            val status = jsonObject(
                "data" to jsonObject(
                    "localeLanguage" to jsonString(info.locale.language),
                    "localeRegion" to jsonString(info.locale.country),
                    "localeVariant" to jsonString(info.locale.variant ?: ""),
                    // The stock plugin sends the extension without its "u-" prefix. The watch compares it that way.
                    "localeUnicodeExtension" to jsonString(info.locale.getExtension('u') ?: ""),
                    "localeScript" to jsonString(info.locale.script),
                    "fbeMode" to info.fbeMode,
                    "pluginVersion" to jsonString(info.pluginVersion),
                    "mcc" to jsonString(info.mcc),
                    "mnc" to jsonString(info.mnc),
                    "devicePlatform" to jsonString("android"),
                    "devicePlatformVersion" to jsonString(info.devicePlatformVersion),
                    "oneUiVersion" to info.oneUiVersion,
                    "swVersion" to jsonString(info.swVersion),
                    // A string, as the stock plugin sends it. The watch stores each value by its JSON type.
                    "SDKVersion" to jsonString(info.sdkVersion.toString()),
                    "timezone" to jsonString(tz.id),
                    "time" to now,
                    "simCountry" to jsonString(info.simCountry),
                    "roamingStatus" to info.roaming,
                ),
                "deviceId" to jsonString(watchNodeId),
                "msgId" to jsonString("status_exchange"),
                "msgType" to "2",
                "reason" to "0",
                "result" to "0",
            )
            return listOf(
                "/settings/rpc" to settings("settings.COMMAND" to setting(6, 6, 0)),
                "/timezone/rpc" to settings(
                    "settings.CURRENT_UTC_OFFSET" to setting(6, 6, tz.getOffset(now)),
                    "settings.OFFSET_AFTER_TIME_CHANGE" to setting(6, 6, offsetAfterTimeChange(tz, now)),
                    "settings.OFFSET_CALC_DATE" to setting(5, 5, now),
                    "settings.RAW_UTC_OFFSET" to setting(6, 6, tz.rawOffset),
                    "settings.TIME_CHANGE_DATE" to setting(5, 5, nextTransition(tz, now)),
                    "settings.TIME_ZONE" to setting(2, 2, tz.id),
                ),
                "/wcs_extension/internal/feature" to bytes(feature),
                "/wcs_extension/quickaction/info" to text("""{"msgId":"quick_settings","msgType":0,"data":{}}"""),
                "/wcs_extension/internal/packages" to text("""{"data":"","msgId":"wappslist","msgType":0}"""),
                "/wcs_extension/internal/status" to text(
                    """{"data":{"isSupportLaunchAddQuickResponses":true,"maximumQuickResponsesItem":30},""" +
                        """"msgId":"active_info","msgType":4,"reason":0,"result":0}""",
                ),
                "/wcs_extension/internal/status" to text(status),
                "/wcs_extension/internal/connection" to text("""{"msgId":"set_device_activation","msgType":1,"data":{"enable":true}}"""),
                "/wcs_extension/sysui/widget" to text("""{"msgId":"addable_tile_info","msgType":0}"""),
                "/wcs_extension/sysui/notification/bridge" to text(
                    """{"msgId":"notification_feature_exchange","msgType":0,""" +
                        """"data":{"version":"1.0.0","voip":true,"mutePending":true,"multiUser":true,"phoneActiveStatus":false}}""",
                ),
                "/battery/refresh" to settings("request_id" to setting(5, 5, now)),
                "/wcs_extension/sysui/nowbar/settings" to text(
                    """{"msgId":"request_package_list_update","sender":"mobile","msgType":0,"data":{}}""",
                ),
            )
        }

        /**
         * `settings.TIME_CHANGE_DATE` of the stock plugin: the instant of the next offset change of [tz]
         * after [now], in ms, or [Long.MAX_VALUE] when the zone has none. The stock plugin asks java.time
         * for the transition (the time sync bundled in the plugin, class `zzaj`).
         */
        public fun nextTransition(tz: TimeZone, now: Long): Long {
            val rules = try {
                ZoneId.of(tz.id, ZoneId.SHORT_IDS).rules
            } catch (_: DateTimeException) {
                null
            }
            val transition = rules?.nextTransition(Instant.ofEpochMilli(now)) ?: return Long.MAX_VALUE
            return TimeUnit.SECONDS.toMillis(transition.toEpochSecond())
        }

        /** `settings.OFFSET_AFTER_TIME_CHANGE` of the stock plugin: the offset of [tz] ten days after [now]. */
        public fun offsetAfterTimeChange(tz: TimeZone, now: Long): Int = tz.getOffset(now + OFFSET_LOOKAHEAD_MILLIS)

        // ---- JSON, built by hand so the module stays free of Android classes.

        private fun jsonString(value: Any?): String {
            val text = value.toString()
            val out = StringBuilder(text.length + 2).append('"')
            for (ch in text) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    '\b' -> out.append("\\b")
                    else -> if (ch < ' ') out.append(String.format("\\u%04x", ch.code)) else out.append(ch)
                }
            }
            return out.append('"').toString()
        }

        private fun jsonObject(vararg members: Pair<String, Any?>): String =
            members.joinToString(",", "{", "}") { (key, value) -> jsonString(key) + ":" + (value ?: "null") }

        private fun text(json: String): ByteArray = json.encodeUtf8().toByteArray()

        private fun bytes(json: String): ByteArray = json.encodeUtf8().toByteArray()

        // ---- "protogen" settings: repeated {1: key, 2: {1: type, 2: {<field>: value}}}.

        private class Field(val number: Int, val value: Long, val text: String? = null)

        private fun setting(type: Int, field: Int, value: Long) = listOf(Field(type, 0), Field(field, value))

        private fun setting(type: Int, field: Int, value: String) = listOf(Field(type, 0), Field(field, 0, value))

        private fun setting(type: Int, field: Int, value: Int) = listOf(Field(type, 0), Field(field, value.toLong()))

        /** Encodes settings in the wire form of the S21 capture (`/settings/rpc`, `/timezone/rpc`, `/battery/refresh`):
         * repeated entries (field 1) of `{1: key, 2: {1: type, 2: {<field>: value}}}`. */
        private fun settings(vararg entries: Pair<String, List<Field>>): ByteArray {
            val out = ProtoBytes()
            for ((key, fields) in entries) {
                val typed = ProtoBytes()
                for ((index, f) in fields.withIndex()) {
                    if (index == 0) {
                        // The type field carries its own number as the value ("type" = 6, 5 or 2).
                        typed.varint(1, f.number.toLong())
                    } else {
                        val value = ProtoBytes()
                        if (f.text != null) value.bytes(f.number, f.text.encodeUtf8()) else value.varint(f.number, f.value)
                        typed.bytes(2, value.build())
                    }
                }
                val entry = ProtoBytes().bytes(1, key.encodeUtf8()).bytes(2, typed.build())
                out.bytes(1, entry.build())
            }
            return out.build().toByteArray()
        }
    }
}

/** Minimal protobuf writer for the settings payloads: length-delimited fields and varints, in order. */
private class ProtoBytes {
    private val out = java.io.ByteArrayOutputStream()

    fun bytes(number: Int, value: ByteString): ProtoBytes {
        varint((number.toLong() shl 3) or 2L)
        varint(value.size.toLong())
        out.write(value.toByteArray())
        return this
    }

    fun varint(number: Int, value: Long): ProtoBytes {
        varint((number.toLong() shl 3))
        varint(value)
        return this
    }

    fun build(): ByteString = out.toByteArray().toByteString()

    private fun varint(value: Long) {
        var rest = value
        while (true) {
            if ((rest and 0x7fL.inv()) == 0L) {
                out.write(rest.toInt())
                return
            }
            out.write(((rest and 0x7f) or 0x80).toInt())
            rest = rest ushr 7
        }
    }
}
