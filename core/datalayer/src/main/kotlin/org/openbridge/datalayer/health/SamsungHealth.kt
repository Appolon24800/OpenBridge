// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.health

import org.openbridge.datalayer.bridger.DataBundles
import org.openbridge.datalayer.companion.AppIdentity
import org.openbridge.datalayer.companion.CompanionProfile

/**
 * Samsung Health's data sync, the door that carries what the watch's Samsung Health records (heart
 * rate, sleep, stress, workouts and the rest). The watch's app talks to the phone's Samsung Health
 * (`com.sec.android.app.shealth`) over the data layer: it looks for phone nodes that advertise
 * [CAPABILITY], exchanges a capability JSON with them on [PATH_CAPABILITY], then sends its data as
 * JSON messages on [PATH_MESSAGE].
 *
 * Every constant was read in the watch's app (`analysis/watch/jadx/SamsungHealthWear/sources`):
 * `WearOsListenerService` (the paths and the item keys), `h9c` (the capability name), `rlf` (the
 * dispatch), `ry6` (the capability JSON), `y38` (the addresses), `koa` (the actions). Record and
 * evidence: docs/health/samsung-health-sync.md.
 */
public object SamsungHealth {
    /** The capability a phone node advertises to be Samsung Health's phone. `h9c.java:889`. */
    public const val CAPABILITY: String = CompanionProfile.SAMSUNG_HEALTH_SYNC

    /** The prefix of every path of the sync. The watch's listener accepts messages and channels under it. */
    public const val PREFIX: String = "/samsung_health/"

    /** The capability JSON, both directions. A data item of the phone uses the path [PATH_CAPABILITY_ITEM]. */
    public const val PATH_CAPABILITY: String = "/samsung_health/capability"

    /** A data item of the phone that carries a capability JSON in its `data_payload_key`. */
    public const val PATH_CAPABILITY_ITEM: String = "/samsung_health/capability/mobile_to_wearable"

    /** The prefix of every other message. A message or a channel adds `/<sequence_num>`. */
    public const val PATH_MESSAGE: String = "/samsung_health/wearable_message"

    /** A data item of the watch that carries its zipped database as an asset. Not read. */
    public const val PATH_EXPORT: String = "/samsung_health/wearable_message/wearable_to_mobile"

    /** The capability of the kids mode. Logged, never answered. */
    public const val PATH_RESTRICTED_CAPABILITY: String = "/samsung_health/restricted_capability"

    /** Messages of the kids mode. Logged, never answered. */
    public const val PATH_RESTRICTED_MESSAGE: String = "/samsung_health/restricted_message"

    /** Samsung Health on the phone: the app the watch's Samsung Health trusts (`wear-trusted-peer-packages`). */
    public val PHONE: AppIdentity = CompanionProfile.SAMSUNG_HEALTH_PHONE

    /** Samsung Health on the watch. */
    public val WATCH: AppIdentity = CompanionProfile.SAMSUNG_HEALTH_WATCH

    /** The tracker address the watch sends its sync messages from, and listens on (`y38.java:1638`). */
    public const val WATCH_SYNC_ADDRESS: String = "com.samsung.android.wear.shealth.wearable.syncmanager"

    /**
     * The tracker address of this phone in the sync: the `receiver` of what the watch sends and the
     * `sender` of what it gets back. The watch takes it from `sync_address.common_sync` of the phone's
     * capability.
     */
    public const val SYNC_ADDRESS: String = "org.openbridge.shealth.sync"

    /** `capability_type` of a capability JSON that asks for the other device's capability. */
    public const val REQUEST_CAPABILITY: String = "com.samsung.shealth.REQUEST_CAPABILITY"

    /** `capability_type` of a capability JSON that is the answer. */
    public const val RESPONSE_CAPABILITY: String = "com.samsung.shealth.RESPONSE_CAPABILITY"

    /** The watch asks whether it may send, and sends its last sync time. */
    public const val ACTION_REQUEST_DATA: String = "REQUEST_DATA"

    /** A chunk of rows. The answer `SUCCESS` makes the watch commit the chunk. */
    public const val ACTION_SYNC_DATA: String = "SYNC_DATA"

    /** The analytics rows of the watch. */
    public const val ACTION_LOG_DATA: String = "LOG_DATA"

    /** A request of the phone that makes the watch create its sync manager and answer. */
    public const val ACTION_CHECK_STATUS: String = "CHECK_STATUS"

    /** `result` of an answer the watch takes as a success. */
    public const val RESULT_SUCCESS: String = "SUCCESS"

    /** Key of the payload of a `DataClient` item, when it is a string. */
    public const val KEY_PAYLOAD: String = "data_payload_key"

    /** Key of the payload of a `DataClient` item, when it is an asset. */
    public const val KEY_ASSET: String = "data_asset_key"

    /** Key that tells an item carries its payload as an asset. */
    public const val KEY_ASSET_SUPPORTED: String = "is_support_data_asset_key"

    /** Key of the time of a `DataClient` item, in ms. */
    public const val KEY_TIME: String = "data_time_key"

    /** True when [path] is under the sync's prefix. */
    public fun isPath(path: String?): Boolean = path?.startsWith(PREFIX) == true

    /** True when [path] carries messages: a message, a channel, or the data item of a message. */
    public fun isMessagePath(path: String?): Boolean = path?.startsWith(PATH_MESSAGE) == true

    /** True when [path] carries a capability JSON. */
    public fun isCapabilityPath(path: String?): Boolean = path?.startsWith(PATH_CAPABILITY) == true

    /** The path of a data item URI such as `wear://<node>/samsung_health/wearable_message`, or null when it is not one of the sync's. */
    public fun pathOfUri(uri: String?): String? {
        if (uri == null || !uri.startsWith("wear://")) return null
        val path = uri.substringAfter("wear://", "").substringAfter('/', "")
        if (path.isEmpty()) return null
        return "/$path".takeIf { isPath(it) }
    }

    /** The node a data item URI names as its host. */
    public fun nodeOfUri(uri: String?): String? = uri?.takeIf { it.startsWith("wear://") }?.substringAfter("wear://", "")?.substringBefore('/')

    /** The path a message with [sequence] travels on. */
    public fun messagePath(sequence: Int): String = "$PATH_MESSAGE/$sequence"

    /** The sequence of a message path such as `/samsung_health/wearable_message/10001`, or -1. */
    public fun sequenceOfPath(path: String?): Int = path?.substringAfterLast('/')?.toIntOrNull() ?: -1

    /** The text an item carries: `data_payload_key`, or null when it is an asset or nothing readable. */
    public fun payloadOf(bundle: org.openbridge.transport.proto.DataBundle): String? {
        if (DataBundles.boolean(bundle, KEY_ASSET_SUPPORTED)) return null
        return DataBundles.string(bundle, KEY_PAYLOAD)
    }
}

/** One exchange of the sync, kept as it was on the wire. */
public class HealthCapture(
    /** Which way it went. */
    public val direction: Direction,
    /** What carried it: `message`, `data_item` or `channel`. */
    public val carrier: String,
    /** The node that sent it. */
    public val node: String?,
    public val path: String,
    /** The bytes as sent: the `rawData` of an RPC, the payload of a data item, the content of a channel. */
    public val bytes: ByteArray,
) {
    public enum class Direction { IN, OUT }

    override fun toString(): String = "$direction $carrier $node $path (${bytes.size} bytes)"
}
