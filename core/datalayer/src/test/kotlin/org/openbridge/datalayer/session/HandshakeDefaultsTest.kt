package org.openbridge.datalayer.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.transport.SeqIdProvider
import org.openbridge.transport.TransportLogger

/**
 * Pins the exact default VALUES named in docs/samsung/host-adoption.md §3.4 (H2's named variables);
 * IdentityAndConfigTest.handshakeDefaults_comeFromCoreTransport checks the same defaults structurally
 * against `TransportConfig`. This test also covers the §3.4 fields that only [HandshakeConfig] added in
 * S1.4 (HEARTBEAT_AFTER_RPC, RPC_GENERATION, MAX_OUTBOUND_PIECE) and their pass-through.
 */
class HandshakeDefaultsTest {
    @Test
    fun handshakeConfig_defaultsMatchHostAdoptionSection3_4() {
        val c = HandshakeConfig()
        assertEquals(2, c.syncStartVersion) // SYNC_START_VERSION
        assertEquals(3, c.unknown4) // CONNECT_UNKNOWN4
        assertEquals(1, c.peerVersion) // CONNECT_PEER_VERSION
        assertNull(c.peerMinimumVersion) // CONNECT_PEER_MIN_VERSION unset
        assertTrue(c.sendConnectFirst) // SEND_CONNECT_FIRST
        assertTrue(c.sendSyncStart) // SEND_SYNC_START
        assertEquals(1L, c.cloudSeqId) // CLOUD_SEQ_ID
        assertTrue(c.heartbeatAfterRpc) // HEARTBEAT_AFTER_RPC
        assertNull(c.heartbeatIntervalMillis) // HEARTBEAT_INTERVAL off
        assertNull(c.peerTimeoutMillis) // PEER_TIMEOUT off
        assertEquals(1, c.rpcGeneration) // RPC_GENERATION
        assertNull(c.maxOutboundPieceSize) // MAX_OUTBOUND_PIECE null
        assertEquals(30_000L, c.handshakeTimeoutMillis) // HANDSHAKE_TIMEOUT

        val connect = c.buildConnect(NodeIdentity(nodeId = "0b1d9e00"))
        assertEquals("0b1d9e00", connect.id)
        assertEquals("OpenBridge", connect.name)
        assertEquals(0L, connect.peerAndroidId)
        assertEquals(3, connect.unknown4)
        assertEquals(1, connect.peerVersion)
        assertNull(connect.peerMinimumVersion)
        assertEquals("0b1d9e00", connect.networkId)
    }

    @Test
    fun handshakeConfig_overridesFlowIntoTransportConfig() {
        val config = HandshakeConfig(
            syncStartVersion = 9,
            unknown4 = null,
            peerVersion = 4,
            peerMinimumVersion = 2,
            sendConnectFirst = false,
            sendSyncStart = false,
            cloudSeqId = null,
            heartbeatAfterRpc = false,
            heartbeatIntervalMillis = 5_000,
            peerTimeoutMillis = 30_000,
            rpcGeneration = 3,
            maxOutboundPieceSize = 1_024,
            handshakeTimeoutMillis = null,
        ).toTransportConfig(testIdentity(), SeqIdProvider { 11L }, TransportLogger.NONE)
        assertEquals(9, config.syncStartVersion)
        assertNull(config.localConnect.unknown4)
        assertEquals(4, config.localConnect.peerVersion)
        assertEquals(2, config.localConnect.peerMinimumVersion)
        assertFalse(config.sendConnectOnStart)
        assertFalse(config.sendSyncStart)
        assertNull(config.cloudSeqId)
        assertFalse(config.heartbeatAfterRpc)
        assertEquals(5_000L, config.heartbeatIntervalMillis)
        assertEquals(30_000L, config.peerTimeoutMillis)
        assertEquals(3, config.rpcGeneration)
        assertEquals(1_024, config.maxOutboundPieceSize)
        assertEquals(11L, config.seqIds.currentSeqId("any"))
    }
}
