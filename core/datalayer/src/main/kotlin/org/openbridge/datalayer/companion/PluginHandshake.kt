// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.companion

import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.Connect
import java.util.Locale
import java.util.TimeZone

/** This phone as the stock Galaxy Watch6 plugin describes it to the watch. */
public class PluginInfo(
    /** `Build.MODEL` on a stock Samsung phone, for example "Galaxy S21 5G". Shown by the watch as its phone. */
    public val deviceName: String,
    public val modelNumber: String,
    public val vendor: String,
    public val isTablet: Boolean,
    public val locale: Locale,
    public val timeZone: TimeZone,
    public val devicePlatformVersion: String,
    public val sdkVersion: Int,
    public val swVersion: String,
    public val oneUiVersion: Int = 0,
    /** The plugin version OpenBridge behaves like. The watch gates features on it, so it stays the stock value. */
    public val pluginVersion: String = STOCK_PLUGIN_VERSION,
    public val mcc: String = "",
    public val mnc: String = "",
    public val simCountry: String = "",
    public val roaming: Boolean = false,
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
    /** One line per message handed to the connection, for the app log. */
    private val onMessage: (String) -> Unit = {},
) : TransportListener by delegate {
    private var sentOn: TransportConnection? = null

    override fun onHandshakeComplete(connection: TransportConnection, remote: Connect) {
        send(connection, remote.id, clock())
        delegate.onHandshakeComplete(connection, remote)
    }

    override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
        if (sentOn === connection) sentOn = null
        delegate.onDisconnected(connection, cause)
    }

    /** Queues the burst on [connection], addressed to [watchNodeId]. Does nothing twice on one connection. */
    public fun send(connection: TransportConnection, watchNodeId: String?, now: Long = clock()) {
        if (!enabled() || !connection.isOpen || sentOn === connection) return
        sentOn = connection
        for ((path, data) in messages(info(), watchNodeId ?: connection.peerNodeId.orEmpty(), now)) {
            connection.sendRpc(path, data, CompanionProfile.SAMSUNG_PLUGIN.packageName, CompanionProfile.SAMSUNG_PLUGIN.signatureDigest)
            onMessage("$path (${data.size} bytes)")
        }
    }

    public companion object {
        /** The paths of the burst, in wire order. */
        public val PATHS: List<String> = listOf(
            "/settings/rpc", "/timezone/rpc", "/wcs_extension/internal/feature", "/wcs_extension/quickaction/info",
            "/wcs_extension/internal/packages", "/wcs_extension/internal/status", "/wcs_extension/internal/connection",
            "/wcs_extension/sysui/widget", "/wcs_extension/sysui/notification/bridge", "/battery/refresh",
            "/wcs_extension/sysui/nowbar/settings",
        )

        /** The burst for [info], addressed to [watchNodeId]. [now] is the phone clock in ms. */
        public fun messages(info: PluginInfo, watchNodeId: String, now: Long, watchBluetoothName: String = ""): List<Pair<String, ByteArray>> {
            val tz = info.timeZone
            val nowOffset = tz.getOffset(now)
            val feature = jsonObject(
                "data" to jsonObject(
                    "deviceBtName" to jsonString(watchBluetoothName),
                    "screenWidth" to jsonString("1080"),
                    "screenHeight" to jsonString("2340"),
                    "deviceName" to jsonString(info.deviceName),
                    "modelNumber" to jsonString(info.modelNumber),
                    "vender" to jsonString(info.vendor),
                    "isTablet" to jsonString(info.isTablet),
                    "csc" to jsonString(""),
                    "locale" to jsonString("${info.locale.language}_${info.locale.country}"),
                    "timezone" to jsonString(tz.id),
                    "time" to jsonString(now.toString()),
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
                    "localeUnicodeExtension" to jsonString(info.locale.getExtension('u')?.let { "u-$it" } ?: ""),
                    "localeScript" to jsonString(info.locale.script),
                    "fbeMode" to info.fbeMode,
                    "pluginVersion" to jsonString(info.pluginVersion),
                    "mcc" to jsonString(info.mcc),
                    "mnc" to jsonString(info.mnc),
                    "devicePlatform" to jsonString("android"),
                    "devicePlatformVersion" to jsonString(info.devicePlatformVersion),
                    "oneUiVersion" to info.oneUiVersion,
                    "swVersion" to jsonString(info.swVersion),
                    "SDKVersion" to info.sdkVersion,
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
                    "settings.CURRENT_UTC_OFFSET" to setting(6, 6, nowOffset),
                    "settings.OFFSET_AFTER_TIME_CHANGE" to setting(6, 6, offsetAfterNextChange(tz, now)),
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

        /** First instant after [now] at which [tz] uses a different offset than at [now], as ms. */
        public fun nextTransition(tz: TimeZone, now: Long): Long {
            val offset = tz.getOffset(now)
            var t = nextMidnight(tz, now)
            val limit = now + 800L * 24 * 60 * 60 * 1000
            while (t < limit) {
                if (tz.getOffset(t) != offset) return t
                t += 24 * 60 * 60 * 1000
            }
            // No change within two years: step back a day and search hour by hour, else far future.
            var h = maxOf(now, t - 24 * 60 * 60 * 1000)
            while (h < t) {
                if (tz.getOffset(h) != offset) return h
                h += 60 * 60 * 1000
            }
            return limit
        }

        /** UTC offset in ms that [tz] uses right after its next transition from [now]. */
        public fun offsetAfterNextChange(tz: TimeZone, now: Long): Int {
            val transition = nextTransition(tz, now)
            return tz.getOffset(transition + 24 * 60 * 60 * 1000)
        }

        private fun nextMidnight(tz: TimeZone, now: Long): Long {
            val day = 24 * 60 * 60 * 1000
            val local = now + tz.getOffset(now)
            return (local - local % day) + day - tz.getOffset(now)
        }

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
