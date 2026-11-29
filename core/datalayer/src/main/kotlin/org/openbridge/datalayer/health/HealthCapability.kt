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
        public const val PROTOCOL_VERSION: Double = 4.51

        /** The message version of the same app (`ry6.java:581`). */
        public const val MESSAGE_VERSION: Double = 5.03

        /**
         * The capability of this phone as the Samsung Health of the watch, the answer to its request.
         * The watch names a node by [nodeId]: it must be this node's id on the data layer.
         */
        public fun phone(nodeId: String, modelName: String, trackerFeature: JsonObject = JsonObject()): HealthCapability =
            HealthCapability(
                JsonObject().apply {
                    addProperty("capability_type", SamsungHealth.RESPONSE_CAPABILITY)
                    addProperty("sender", "shealth")
                    addProperty("receiver", "wearable")
                    addProperty("data_sync_support", true)
                    addProperty("protocol_version", PROTOCOL_VERSION as Number)
                    addProperty("bluetooth_name", modelName)
                    addProperty("model_name", modelName)
                    addProperty("model_number", modelName)
                    addProperty("device_id", nodeId)
                    addProperty("connection_id", nodeId)
                    add("wearable_message", JsonObject().apply {
                        addProperty("message_support", true)
                        addProperty("message_version", MESSAGE_VERSION as Number)
                        addProperty("message_compression", true)
                        addProperty("message_compression_format", "gzip")
                        addProperty("message_size", MESSAGE_SIZE as Number)
                    })
                    add("tracker_feature", trackerFeature)
                },
            )

        /** `message_size` of the watch's capability (`ry6.java:584`). */
        private const val MESSAGE_SIZE = 6144
    }
}

internal fun JsonObject.number(name: String): Double? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble

internal fun JsonObject.objectOf(name: String): JsonObject? = get(name) as? JsonObject
