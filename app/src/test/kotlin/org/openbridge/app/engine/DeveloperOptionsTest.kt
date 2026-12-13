package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.session.HandshakeConfig
import org.openbridge.datalayer.session.MemoryKeyValueStore
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.ReconnectPolicy
import org.openbridge.datalayer.session.SeqIdStore

class DeveloperOptionsTest {
    private val store = MemorySettingsStore()
    private val nodes = MemoryKeyValueStore()
    private val seqs = MemoryKeyValueStore()

    private fun options() = DeveloperOptions(store, nodes, seqs, LogStore())

    @Test
    fun defaultsAreTheTransportDefaults() {
        val options = options()
        assertEquals(HandshakeConfig(), options.handshake.value)
        assertEquals(0L, options.seqIdStart.value)
        assertTrue(options.companionIdentity.value)
        assertFalse(options.singleAttempt.value)
        assertEquals(ReconnectPolicy(), options.reconnectPolicy())
        assertEquals(NodeIdentity.DEFAULT_NAME, options.identity.value.name)
        assertTrue(options.seqOverrides.isEmpty())
        assertFalse("the developer screen stays closed", options.developerMode.value)
        assertFalse("the frame log is off unless asked for: it costs battery", options.frameDumps.value)
        assertTrue("the burst of the stock plugin goes out on each connection", options.pluginHandshake.value)
        assertEquals("no name of its own: the model of the phone", "", options.phoneName.value)
        assertEquals("Pixel 10a", options.phoneNameOnWatch("Pixel 10a"))
    }

    @Test
    fun thePluginHandshakeAndThePhoneNameAreKept() {
        val options = options()
        options.setPluginHandshake(false)
        options.setPhoneName("  Pixel 10 ")
        assertEquals("Pixel 10", options.phoneName.value)
        assertEquals("Pixel 10", options.phoneNameOnWatch("Pixel 10a"))

        val restarted = options()
        assertFalse(restarted.pluginHandshake.value)
        assertEquals("Pixel 10", restarted.phoneName.value)
        assertEquals("Pixel 10", restarted.phoneNameOnWatch("Pixel 10a"))
        assertEquals("false", store.getString("plugin_handshake"))
        assertEquals("Pixel 10", store.getString("phone_name"))

        // A blank name means the model again.
        restarted.setPhoneName("   ")
        assertEquals("", restarted.phoneName.value)
        assertEquals("Pixel 10a", restarted.phoneNameOnWatch("Pixel 10a"))
    }

    @Test
    fun everyHandshakeFieldSurvivesTheStore() {
        val config = HandshakeConfig(
            syncStartVersion = 7,
            unknown4 = null,
            peerVersion = 9,
            peerMinimumVersion = 2,
            sendConnectFirst = false,
            isMigrating = true,
            sendSyncStart = false,
            heartbeatAfterHandshake = false,
            cloudSeqId = 123456789L,
            heartbeatAfterRpc = true,
            heartbeatIntervalMillis = 15_000L,
            peerTimeoutMillis = 20_000L,
            rpcGeneration = 4,
            maxOutboundPieceSize = 1024,
            handshakeTimeoutMillis = null,
        )
        options().updateHandshake(config)

        assertEquals(config, loadHandshake(store))
        assertEquals(config, options().handshake.value)

        // The values are stored as the first builds stored them: strings, empty for unset.
        assertEquals("7", store.getString("hs_sync_start_version"))
        assertEquals("", store.getString("hs_unknown4"))
        assertEquals("true", store.getString("hs_is_migrating"))
        assertEquals("", store.getString("hs_handshake_timeout_ms"))
        assertEquals("1024", store.getString("hs_max_outbound_piece"))
    }

    @Test
    fun unsetAndBadStoredValuesFallBackToTheDefaults() {
        store.putString("hs_sync_start_version", "not a number")
        store.putString("hs_peer_version", "")
        store.putString("hs_handshake_timeout_ms", "-5")
        store.putString("hs_send_connect_first", "false")

        val loaded = loadHandshake(store)

        assertEquals(HandshakeConfig().syncStartVersion, loaded.syncStartVersion)
        assertNull(loaded.peerVersion)
        assertEquals(HandshakeConfig().handshakeTimeoutMillis, loaded.handshakeTimeoutMillis)
        assertFalse(loaded.sendConnectFirst)
    }

    @Test
    fun identityLivesInTheNodeStoreUnderItsOwnKey() {
        val options = options()
        val nodeId = options.identity.value.nodeId
        assertEquals(nodeId, nodes.getString("node_id"))

        options.updateIdentity(NodeIdentity(nodeId = "23e5c93d", name = "Pixel", peerAndroidId = 42L, networkId = "net"))
        assertEquals(NodeIdentity("23e5c93d", "Pixel", 42L, "net"), options().identity.value)
        assertEquals("23e5c93d", nodes.getString("node_id"))

        val regenerated = options.regenerateNodeId(16)
        assertEquals(16, regenerated.nodeId.length)
        assertEquals("Pixel", options().identity.value.name)
    }

    @Test
    fun theSyncTableIdIsTheOverrideThenTheStoredIdThenTheStart() {
        val options = options()
        val provider = options.seqIdProvider()
        assertEquals(0L, provider.currentSeqId("23e5c93d"))

        options.updateSeqIdStart(500L)
        assertEquals(500L, options.seqIdProvider().currentSeqId("23e5c93d"))
        assertEquals(500L, options().seqIdStart.value)

        // A record takes the next id above what the session advertised, as the publisher does it.
        val seqIds = SeqIdStore(seqs)
        assertEquals(501L, seqIds.next("23e5c93d", provider.currentSeqId("23e5c93d")))
        assertEquals("the stored id is above the start now, so it wins", 501L, options.seqIdProvider().currentSeqId("23e5c93d"))
        assertEquals("a node without a stored id gets the start", 500L, options.seqIdProvider().currentSeqId("other"))

        store.putString("seq_overrides", "23e5c93d=9000, bad, x=-1, other=7")
        val overridden = options()
        assertEquals(9000L, overridden.seqIdProvider().currentSeqId("23e5c93d"))
        assertEquals(7L, overridden.seqIdProvider().currentSeqId("other"))
        assertEquals(mapOf("23e5c93d" to 9000L, "other" to 7L), overridden.seqOverrides)
    }

    @Test
    fun theSwitchesAreKept() {
        val options = options()
        options.setCompanionIdentity(false)
        options.setSingleAttempt(true)
        options.setFrameDumps(true)
        options.unlockDeveloper()
        options.setLastTransferAccounts(setOf("a@example.com", "b@example.com"))

        val restarted = options()
        assertFalse(restarted.companionIdentity.value)
        assertTrue(restarted.singleAttempt.value)
        assertEquals(ReconnectPolicy(maxAttempts = 1), restarted.reconnectPolicy())
        assertTrue(restarted.frameDumps.value)
        assertTrue(restarted.developerMode.value)
        assertEquals("a@example.com\nb@example.com", restarted.lastTransferAccounts.value)
        assertEquals("false", store.getString("companion_identity"))
    }
}
