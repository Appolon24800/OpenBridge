package org.openbridge.datalayer.companion

import com.squareup.wire.ProtoReader
import okio.Buffer
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.openbridge.transport.proto.SetDataItem

/**
 * The golden strings are the `SetDataItem` bodies the stock Galaxy S21 put on the wire on 2026-11-27
 * (captures/2026-11-27_stock-transfer/hci.log, decoded with tools/datalayer_trace.py):
 * packet 1803 is its `trusted_packages` record, packet 1809 its capability record
 * `wcs_extension/wcs_extension_for_wearable`. They contain package names and public certificate digests only.
 */
class CompanionRecordsTest {
    private val plugin = CompanionProfile.SAMSUNG_PLUGIN
    private val gms = AppIdentity.GMS
    private val s21 = "b289a3f5"

    @Test
    fun capabilityUri_isTheStockPath() {
        assertEquals(
            "wear://$s21/capabilities/com.samsung.wearable.watch6plugin/9ca5170f381919dfe0446fcdab18b19a143b3163/" +
                "wcs_extension%252Fwcs_extension_for_wearable",
            CompanionRecords.capabilityUri(s21, plugin, CompanionProfile.WCS_EXTENSION_FOR_WEARABLE),
        )
        // Watch-side names from the same capture: a leading and an inner slash are encoded twice.
        assertEquals(
            "wear://73be8fe4/capabilities/com.samsung.android.wcs.extension/9ca5170f381919dfe0446fcdab18b19a143b3163/" +
                "%252Faccount%252Fcapability%252Fwatch%252Faccount_apis",
            CompanionRecords.capabilityUri("73be8fe4", CompanionProfile.SAMSUNG_WATCH_EXTENSION, "/account/capability/watch/account_apis"),
        )
        assertEquals(
            "wear://73be8fe4/capabilities/com.samsung.android.wcs.extension/9ca5170f381919dfe0446fcdab18b19a143b3163/wcs_extension",
            CompanionRecords.capabilityUri("73be8fe4", CompanionProfile.SAMSUNG_WATCH_EXTENSION, "wcs_extension"),
        )
    }

    @Test
    fun capabilityRecord_isByteIdenticalToTheStockPhone() {
        val item = CompanionRecords.capability(
            nodeId = s21,
            owner = gms,
            capability = CompanionProfile.Capability(plugin, CompanionProfile.WCS_EXTENSION_FOR_WEARABLE),
            present = true,
            seqId = 118,
            lastModified = 1_795_800_912_351L,
        )
        assertEquals(S21_CAPABILITY_RECORD, hex(SetDataItem.ADAPTER.encode(item)))
    }

    @Test
    fun trustedPackages_isByteIdenticalToTheStockPhone() {
        val item = CompanionRecords.trustedPackagesItem(
            nodeId = s21,
            owner = gms,
            rules = CompanionProfile.SAMSUNG_WATCH6_PLUGIN.trustedPeers,
            seqId = 100,
            lastModified = 1_795_800_912_242L,
        )
        assertEquals(S21_TRUSTED_PACKAGES_RECORD, hex(SetDataItem.ADAPTER.encode(item)))
    }

    @Test
    fun removedCapability_isMarkedWithD() {
        val item = CompanionRecords.capability(
            s21, gms, CompanionProfile.Capability(plugin, "phone_status_provider"),
            present = false, seqId = 155, lastModified = 1L,
        )
        assertEquals("d", item.data_!!.utf8())
        assertEquals(false, item.deleted)
        assertEquals("s", CompanionRecords.CAPABILITY_PRESENT.utf8())
    }

    @Test
    fun trustedPackages_encodesEveryRuleAndPeer() {
        val other = AppIdentity("com.example.other", "00".repeat(19) + "01")
        val rules = listOf(
            CompanionProfile.TrustRule(plugin, listOf(CompanionProfile.SAMSUNG_WATCH_EXTENSION, other)),
            CompanionProfile.TrustRule(other, listOf(plugin)),
        )
        // Decoded again with Wire's reader, independent of the hand-written encoder under test.
        assertEquals(
            listOf(
                plugin to listOf(CompanionProfile.SAMSUNG_WATCH_EXTENSION, other),
                other to listOf(plugin),
            ),
            readTrustedPackages(CompanionRecords.trustedPackages(rules)),
        )
    }

    @Test
    fun identities_areValidated() {
        assertThrows(IllegalArgumentException::class.java) { AppIdentity("com.example", "9CA5170F381919DFE0446FCDAB18B19A143B3163") }
        assertThrows(IllegalArgumentException::class.java) { AppIdentity("com.example", "9ca5") }
        assertThrows(IllegalArgumentException::class.java) { AppIdentity("", "9ca5170f381919dfe0446fcdab18b19a143b3163") }
        assertThrows(IllegalArgumentException::class.java) { CompanionProfile.Capability(plugin, "") }
        assertThrows(IllegalArgumentException::class.java) { CompanionProfile.TrustRule(plugin, emptyList()) }
        assertEquals(AppIdentity.GMS, AppIdentity("com.google.android.gms", "38918a453d07199354f8b19af05ec6562ced5788"))
    }

    private fun readTrustedPackages(bytes: ByteString): List<Pair<AppIdentity, List<AppIdentity>>> {
        val reader = ProtoReader(Buffer().write(bytes))
        val rules = mutableListOf<Pair<AppIdentity, List<AppIdentity>>>()
        val token = reader.beginMessage()
        while (true) {
            when (reader.nextTag()) {
                -1 -> return rules.also { reader.endMessage(token) }
                1 -> rules += readRule(reader)
                else -> reader.skip()
            }
        }
    }

    private fun readRule(reader: ProtoReader): Pair<AppIdentity, List<AppIdentity>> {
        var app: AppIdentity? = null
        val peers = mutableListOf<AppIdentity>()
        val token = reader.beginMessage()
        while (true) {
            when (reader.nextTag()) {
                -1 -> return (app!! to peers.toList()).also { reader.endMessage(token) }
                1 -> app = readAppKey(reader)
                2 -> peers += readAppKey(reader)
                else -> reader.skip()
            }
        }
    }

    /** Reads one app key (package name, raw 20-byte digest) at the reader's current tag. */
    private fun readAppKey(reader: ProtoReader): AppIdentity {
        var name: String? = null
        var digest: String? = null
        val token = reader.beginMessage()
        while (true) {
            when (reader.nextTag()) {
                -1 -> return AppIdentity(name!!, digest!!).also { reader.endMessage(token) }
                1 -> name = reader.readString()
                2 -> digest = reader.readBytes().hex()
                else -> reader.skip()
            }
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private companion object {
        const val S21_TRUSTED_PACKAGES_RECORD =
            "0a16636f6d2e676f6f676c652e616e64726f69642e676d731220776561723a2f2f62323839613366352f747275737465645f7061636b61676573" +
                "22780a760a390a21636f6d2e73616d73756e672e7765617261626c652e776174636836706c7567696e12149ca5170f381919dfe0446fcdab18b19a143b3163" +
                "12390a21636f6d2e73616d73756e672e616e64726f69642e7763732e657874656e73696f6e12149ca5170f381919dfe0446fcdab18b19a143b3163" +
                "286430003a0862323839613366354a2833383931386134353364303731393933353466386231396166303565633635363263656435373838" +
                "50f2a2cdf0a134"

        const val S21_CAPABILITY_RECORD =
            "0a16636f6d2e676f6f676c652e616e64726f69642e676d73129401776561723a2f2f62323839613366352f6361706162696c69746965732f636f6d2e" +
                "73616d73756e672e7765617261626c652e776174636836706c7567696e2f396361353137306633383139313964666530343436666364616231386231396131343362333136332f" +
                "7763735f657874656e73696f6e25323532467763735f657874656e73696f6e5f666f725f7765617261626c65220173287630003a086232383961336635" +
                "4a283338393138613435336430373139393335346638623139616630356563363536326365643537383850dfa3cdf0a134"
    }
}
