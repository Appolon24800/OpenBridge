// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.health

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * The capability JSON of one side of Samsung Health's sync (`HealthCapabilityUtil.ry6.n` in the watch's
 * app for the watch's own). The watch sends its own as a request for the phone's, and treats a node as
 * its phone once the phone's capability arrived for it.
 */
public class HealthCapability internal constructor(
    /** Every field as the wire has it, unknown ones included. */
    public val fields: JsonObject,
) {
    /** `com.samsung.shealth.REQUEST_CAPABILITY` or `com.samsung.shealth.RESPONSE_CAPABILITY`. */
    public val capabilityType: String? get() = fields.string("capability_type")

    public val modelName: String? get() = fields.string("model_name")

    public val modelNumber: String? get() = fields.string("model_number")

    public val deviceId: String? get() = fields.string("device_id")

    public val connectionId: String? get() = fields.string("connection_id")

    public val protocolVersion: Double? get() = fields.number("protocol_version")

    /** The version of the other side's Samsung Health app: `wearable_health_version` or `shealth_version`. */
    public val healthVersion: String? get() = fields.string("wearable_health_version") ?: fields.string("shealth_version")

    /** What the other side syncs, one object per tracker (`tracker_feature`). */
    public val trackerFeature: JsonObject? get() = fields.objectOf("tracker_feature")

    /** The JSON as it goes on the wire. */
    public fun text(): String = fields.toString()

    override fun toString(): String = fields.toString()

    public companion object {
        /** Parses a capability JSON. Null when it is not a JSON object. */
        public fun decode(text: String): HealthCapability? =
            (runCatching { JsonParser.parseString(text) }.getOrNull() as? JsonObject)?.let { HealthCapability(it) }

        /** The protocol version of the watch's app 7.1.4.001 (`ry6.java:483`). */
        public const val PROTOCOL_VERSION: Double = HealthBodies.PROTOCOL_VERSION

        /** `message_size` of the watch's capability (`ry6.java:584`). */
        private const val MESSAGE_SIZE = 6144

        /**
         * The capability of this phone as the Samsung Health of the watch, the answer to its request.
         * [nodeId] is this node's id on the data layer and [deviceId] a name that stays the same from one
         * connection to the next: the watch keeps the capability by node and compares it on reconnect.
         *
         * The keys the sync reads (`v7c.java:884-916`, `y38.java:1646-1660`, `j49.java:371-384`): the
         * identity of the node, and `sync_address.common_sync`, the tracker address the watch sends its
         * sync messages to. Without the address the watch sends nothing ("Invalid input parameter").
         * `blob_compression` true keeps the blob columns as the watch stores them, gzip over Base64, and
         * cuts a run into chunks of 6 MB instead of 40 MB.
         */
        public fun phone(
            nodeId: String,
            modelName: String,
            deviceId: String = nodeId,
            syncAddress: String = SamsungHealth.SYNC_ADDRESS,
            healthVersion: String? = null,
        ): HealthCapability = HealthCapability(
            JsonObject().apply {
                addProperty("capability_type", SamsungHealth.RESPONSE_CAPABILITY)
                addProperty("sender", "shealth")
                addProperty("receiver", "wearable")
                addProperty("data_sync_support", true)
                addProperty("protocol_version", PROTOCOL_VERSION as Number)
                addProperty("model_name", modelName)
                addProperty("model_number", modelName)
                addProperty("device_id", deviceId)
                addProperty("connection_id", nodeId)
                add("wearable_message", JsonObject().apply {
                    addProperty("message_support", true)
                    addProperty("message_version", HealthEnvelope.VERSION as Number)
                    addProperty("message_compression", true)
                    addProperty("message_compression_format", "gzip")
                    addProperty("message_size", MESSAGE_SIZE as Number)
                })
                add("protocol_feature", JsonObject().apply {
                    addProperty("sync_duration", SYNC_DURATION_DAYS as Number)
                    addProperty("wm_body_key", false)
                    addProperty("blob_compression", true)
                })
                add("sync_address", JsonObject().apply { addProperty("common_sync", syncAddress) })
                healthVersion?.let { addProperty("shealth_version", it) }
            },
        )

        /** `sync_duration` of the watch's own capability, in days (`ry6.java:519`). */
        private const val SYNC_DURATION_DAYS = 30
    }
}

/** The field [name] of a JSON object as a JSON object, or null when it is absent or not an object. */
internal fun JsonObject.objectOf(name: String): JsonObject? = get(name) as? JsonObject
