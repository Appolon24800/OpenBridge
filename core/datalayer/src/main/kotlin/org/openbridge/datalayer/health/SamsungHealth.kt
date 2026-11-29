// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.health

import okio.ByteString
import org.openbridge.datalayer.bridger.DataBundles
import org.openbridge.datalayer.companion.AppIdentity
import org.openbridge.datalayer.companion.CompanionProfile
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.DataBundle
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.SetDataItem

/**
 * Samsung Health's phone sync, the door that carries what the watch's Samsung Health records
 * (heart rate, sleep, stress, workouts and the rest). The watch's app talks to the phone's Samsung
 * Health (`com.sec.android.app.shealth`) over the data layer: it looks for phone nodes that advertise
 * [CAPABILITY], exchanges a capability JSON with them on [PATH_CAPABILITY], then sends its data as
 * JSON messages on [PATH_MESSAGE].
 *
 * Every constant was read in the watch's app (`analysis/watch/jadx/SamsungHealthWear/sources`):
 * `WearOsListenerService` (the paths and the item keys), `h9c` (the capability name), `rlf` (the
 * dispatch), `ry6` (the capability JSON). Record and evidence: docs/health/samsung-health-sync.md.
 */
public object SamsungHealth {
    /** The capability a phone node advertises to be Samsung Health's phone. `h9c.java:889`. */
    public const val CAPABILITY: String = CompanionProfile.SAMSUNG_HEALTH_SYNC

    /** The capability JSON, both directions. */
    public const val PATH_CAPABILITY: String = "/samsung_health/capability"

    /** The sync messages. */
    public const val PATH_MESSAGE: String = "/samsung_health/wearable_message"

    /** Messages for the kids mode of the watch. Logged, never answered. */
    public const val PATH_RESTRICTED_CAPABILITY: String = "/samsung_health/restricted_capability"

    /** Messages for the kids mode of the watch. Logged, never answered. */
    public const val PATH_RESTRICTED_MESSAGE: String = "/samsung_health/restricted_message"

    /** Samsung Health on the phone: the app the watch's Samsung Health trusts (`wear-trusted-peer-packages`). */
    public val PHONE: AppIdentity = CompanionProfile.SAMSUNG_HEALTH_PHONE

    /** Samsung Health on the watch. */
    public val WATCH: AppIdentity = CompanionProfile.SAMSUNG_HEALTH_WATCH

    /** `capability_type` of a capability JSON that asks for the other device's capability. */
    public const val REQUEST_CAPABILITY: String = "com.samsung.shealth.REQUEST_CAPABILITY"

    /** `capability_type` of a capability JSON that is the answer. */
    public const val RESPONSE_CAPABILITY: String = "com.samsung.shealth.RESPONSE_CAPABILITY"

    /** Key of the payload of a `DataClient` item, when it is a string. */
    public const val KEY_PAYLOAD: String = "data_payload_key"

    /** Key of the payload of a `DataClient` item, when it is an asset. */
    public const val KEY_ASSET: String = "data_asset_key"

    /** Key that tells an item carries its payload as an asset. */
    public const val KEY_ASSET_SUPPORTED: String = "is_support_data_asset_key"

    /** Key of the time of a `DataClient` item, in ms. */
    public const val KEY_TIME: String = "data_time_key"

    private val PATHS = setOf(PATH_CAPABILITY, PATH_MESSAGE, PATH_RESTRICTED_CAPABILITY, PATH_RESTRICTED_MESSAGE)

    /** True when [path] is one of the sync's four paths. */
    public fun isPath(path: String?): Boolean = path in PATHS

    /** The path of a data item URI such as `wear://<node>/samsung_health/wearable_message`, or null when it is not one of the sync's. */
    public fun pathOfUri(uri: String?): String? {
        if (uri == null || !uri.startsWith("wear://")) return null
        val path = uri.substringAfter("wear://", "").substringAfter('/', "")
        if (path.isEmpty()) return null
        return "/$path".takeIf { isPath(it) }
    }

    /** The node a data item URI names as its host. */
    public fun nodeOfUri(uri: String?): String? = uri?.takeIf { it.startsWith("wear://") }?.substringAfter("wear://", "")?.substringBefore('/')
}

/** One exchange of the sync, kept as it was on the wire. */
public class HealthCapture(
    /** Which way it went. */
    public val direction: Direction,
    /** What carried it: `message` or `data_item`. */
    public val carrier: String,
    /** The node that sent it. */
    public val node: String?,
    public val path: String,
    /** The bytes as sent: the `rawData` of an RPC, the payload of a data item. */
    public val bytes: ByteArray,
) {
    public enum class Direction { IN, OUT }

    override fun toString(): String = "$direction $carrier $node $path (${bytes.size} bytes)"
}
