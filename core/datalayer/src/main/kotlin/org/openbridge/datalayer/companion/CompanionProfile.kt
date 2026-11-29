// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.companion

import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.openbridge.transport.proto.SetDataItem

/**
 * The node-level records a stock companion phone publishes about itself right after `SyncStart`: which
 * app advertises which capability, and which local app is allowed to exchange data with which app on
 * the peer. Evidence and wire format: docs/samsung/companion-identity.md.
 *
 * Capabilities are advertised one data item each. Trust declarations are summed up in one
 * `trusted_packages` data item per node.
 */
public class CompanionProfile(
    /** Capabilities this node advertises, in wire order. */
    public val capabilities: List<Capability> = emptyList(),
    /** [TrustRule.app] on this node exchanges data with [TrustRule.peers] on the peer. */
    public val trustedPeers: List<TrustRule> = emptyList(),
    /** The app named as owner of the records on the wire. A stock phone uses Google Play services. */
    public val recordOwner: AppIdentity = AppIdentity.GMS,
) {
    public class Capability(public val app: AppIdentity, public val name: String) {
        init {
            require(name.isNotEmpty()) { "capability name must not be empty" }
        }

        override fun toString(): String = "${app.packageName}:$name"
    }

    public class TrustRule(public val app: AppIdentity, public val peers: List<AppIdentity>) {
        init {
            require(peers.isNotEmpty()) { "a trust rule needs at least one peer" }
        }
    }

    public companion object {
        /** The phone-side package of the stock Galaxy Watch6 plugin, with Samsung's platform certificate. */
        public val SAMSUNG_PLUGIN: AppIdentity =
            AppIdentity("com.samsung.wearable.watch6plugin", "9ca5170f381919dfe0446fcdab18b19a143b3163")

        /** The watch-side Samsung extension (`WCSExt`) that looks for its phone by that capability. */
        public val SAMSUNG_WATCH_EXTENSION: AppIdentity =
            AppIdentity("com.samsung.android.wcs.extension", "9ca5170f381919dfe0446fcdab18b19a143b3163")

        /** Name of the capability by which the watch's extension resolves its phone node. */
        public const val WCS_EXTENSION_FOR_WEARABLE: String = "wcs_extension/wcs_extension_for_wearable"

        /**
         * What OpenBridge advertises: the capability the watch needs to pick its phone, the plugin's
         * trust declaration for the watch extension, and the two media bridges of the watch's media apps:
         * `adaptive_media_bridging`, which its media app looks for (docs/samsung/media-bridge.md), and
         * `w_apps_media_controller`, which its media controller asks for its volume and audio outputs
         * (section 5 of the same document).
         * The stock plugin advertises 50 capabilities (S21 capture, packets 1804-1838); the others promise
         * features (contacts sync, weather) and belong here once they exist.
         *
         * The payload of a present capability is `s` or `d`. The S21 wrote `d` for
         * `adaptive_media_bridging` and the watch used its media bridge, so `d` is not a removal: a
         * capability is removed by deleting its data item.
         */
        public val SAMSUNG_WATCH6_PLUGIN: CompanionProfile = CompanionProfile(
            capabilities = listOf(
                Capability(SAMSUNG_PLUGIN, WCS_EXTENSION_FOR_WEARABLE),
                Capability(SAMSUNG_PLUGIN, LEGACY_MEDIA_CONTROL),
                Capability(SAMSUNG_PLUGIN, MEDIA_BRIDGING),
            ),
            trustedPeers = listOf(TrustRule(SAMSUNG_PLUGIN, listOf(SAMSUNG_WATCH_EXTENSION))),
        )

        /** Name of the capability by which the watch's media app finds the phone it controls. */
        public const val MEDIA_BRIDGING: String = "adaptive_media_bridging"

        /**
         * Samsung Health on the phone. The watch's Samsung Health names it in its manifest as its trusted
         * peer (`wear-trusted-peer-packages`) and sends its health data to the phone node that looks
         * like it.
         */
        public val SAMSUNG_HEALTH_PHONE: AppIdentity =
            AppIdentity("com.sec.android.app.shealth", "9741a0f330dc2e8619b76a2597f308c37dbe30a2")

        /** Samsung Health on the watch. */
        public val SAMSUNG_HEALTH_WATCH: AppIdentity =
            AppIdentity("com.samsung.android.wear.shealth", "9ca5170f381919dfe0446fcdab18b19a143b3163")

        /** Name of the capability by which the watch's Samsung Health finds its phone (`h9c.java:889`). */
        public const val SAMSUNG_HEALTH_SYNC: String = "samsung_health_wearable_interaction_protocol"

        /**
         * What makes this phone the phone of the watch's Samsung Health: that capability, and the trust
         * of the phone's app in the watch's app. It goes with the code that answers what the watch then
         * sends (`org.openbridge.datalayer.health.SamsungHealthSync`). Record: docs/health/samsung-health-sync.md.
         */
        public val SAMSUNG_HEALTH: CompanionProfile = CompanionProfile(
            capabilities = listOf(Capability(SAMSUNG_HEALTH_PHONE, SAMSUNG_HEALTH_SYNC)),
            trustedPeers = listOf(TrustRule(SAMSUNG_HEALTH_PHONE, listOf(SAMSUNG_HEALTH_WATCH))),
        )

        /**
         * Name of the capability by which the watch's media controller finds the node it sends its volume
         * commands and "resume playback" to (`/w_apps_media_controller/<msgId>`). The watch asks only a
         * node that has it, and keeps the last one it found otherwise.
         */
        public const val LEGACY_MEDIA_CONTROL: String = "w_apps_media_controller"
    }
}

/** Wire format of the companion records. Both builders reproduce the S21 bytes of 2026-11-27 exactly. */
public object CompanionRecords {
    /** Payload of a capability record whose capability is present. */
    public val CAPABILITY_PRESENT: ByteString = "s".encodeUtf8()

    /** Payload of a capability record that removes the capability. */
    public val CAPABILITY_REMOVED: ByteString = "d".encodeUtf8()

    /** Data-item path of the node's trust declarations. */
    public const val TRUSTED_PACKAGES_PATH: String = "/trusted_packages"

    /**
     * `wear://<node>/capabilities/<package>/<digest>/<capability name>`.
     *
     * The name is percent-encoded twice with only unreserved characters left alone, so a `/` in a name
     * becomes `%252F` and never splits the path.
     */
    public fun capabilityUri(nodeId: String, app: AppIdentity, capability: String): String =
        "wear://$nodeId/capabilities/${app.packageName}/${app.signatureDigest}/${percentEncode(percentEncode(capability))}"

    /** The capability record for [capability], owned by [owner] and published by [nodeId]. */
    public fun capability(
        nodeId: String,
        owner: AppIdentity,
        capability: CompanionProfile.Capability,
        present: Boolean,
        seqId: Long,
        lastModified: Long,
    ): SetDataItem = SetDataItem(
        packageName = owner.packageName,
        uri = capabilityUri(nodeId, capability.app, capability.name),
        data_ = if (present) CAPABILITY_PRESENT else CAPABILITY_REMOVED,
        seqId = seqId,
        deleted = false,
        source = nodeId,
        signatureDigest = owner.signatureDigest,
        lastModified = lastModified,
    )

    /**
     * Payload of the `trusted_packages` data item: repeated (field 1) entries of an app key (field 1)
     * followed by its trusted app keys (field 2); an app key is the package name (field 1) and the raw
     * 20-byte certificate digest (field 2).
     */
    public fun trustedPackages(rules: List<CompanionProfile.TrustRule>): ByteString {
        val out = ProtoBytes()
        for (rule in rules) {
            val entry = ProtoBytes()
                .bytes(1, appKey(rule.app))
            for (peer in rule.peers) entry.bytes(2, appKey(peer))
            out.bytes(1, entry.build())
        }
        return out.build()
    }

    /** The `trusted_packages` data item of [nodeId]. */
    public fun trustedPackagesItem(nodeId: String, owner: AppIdentity, rules: List<CompanionProfile.TrustRule>, seqId: Long, lastModified: Long): SetDataItem =
        SetDataItem(
            packageName = owner.packageName,
            uri = "wear://$nodeId$TRUSTED_PACKAGES_PATH",
            data_ = trustedPackages(rules),
            seqId = seqId,
            deleted = false,
            source = nodeId,
            signatureDigest = owner.signatureDigest,
            lastModified = lastModified,
        )

    private fun appKey(app: AppIdentity): ByteString = ProtoBytes()
        .bytes(1, app.packageName.encodeUtf8())
        .bytes(2, app.digestBytes.toByteString())
        .build()

    /** Percent-encodes everything except `A-Z a-z 0-9 - _ . ~`. */
    private fun percentEncode(text: String): String {
        val out = StringBuilder(text.length)
        for (ch in text) {
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                out.append(ch)
            } else {
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                    val unsigned = b.toInt() and 0xff
                    out.append('%').append(HEX[unsigned shr 4]).append(HEX[unsigned and 0xf])
                }
            }
        }
        return out.toString()
    }

    private const val HEX = "0123456789ABCDEF"

    /** Length-delimited protobuf fields, appended in order. Enough for the two record types above. */
    private class ProtoBytes {
        private val out = java.io.ByteArrayOutputStream()

        fun bytes(number: Int, value: ByteString): ProtoBytes {
            varint((number.toLong() shl 3) or 2L)
            varint(value.size.toLong())
            out.write(value.toByteArray())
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
}
