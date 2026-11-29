package org.openbridge.datalayer.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.transport.ConnectionRole
import org.openbridge.transport.SeqIdProvider
import org.openbridge.transport.TransportConfig
import org.openbridge.transport.TransportLogger
import java.io.File
import java.nio.file.Files
import java.util.Random

class IdentityAndConfigTest {
    @Test
    fun nodeId_isGeneratedOnce_andPersisted() {
        val kv = MemoryKeyValueStore()
        val first = NodeIdentityStore(kv, Random(1)).load()
        assertTrue(first.nodeId, NodeIds.isValid(first.nodeId))
        assertEquals(NodeIds.DEFAULT_HEX_LENGTH, first.nodeId.length)
        assertEquals("OpenBridge", first.name)
        assertEquals(0L, first.peerAndroidId)
        assertEquals(first.nodeId, first.effectiveNetworkId)
        // A new store over the same storage (app restart) returns the same id.
        assertEquals(first, NodeIdentityStore(kv, Random(2)).load())
        assertEquals(first.nodeId, kv.getString(NodeIdentityStore.KEY_NODE_ID))
    }

    @Test
    fun nonHexStoredId_isMigrated_andUppercaseNormalized() {
        val migrated = mutableListOf<Pair<String, String>>()
        val kv = MemoryKeyValueStore(mapOf(NodeIdentityStore.KEY_NODE_ID to "123e4567-e89b-12d3-a456-426614174000"))
        val id = NodeIdentityStore(kv, Random(3)) { old, new -> migrated += old to new }.load()
        assertTrue(NodeIds.isValid(id.nodeId))
        assertEquals(listOf("123e4567-e89b-12d3-a456-426614174000" to id.nodeId), migrated)

        val upper = MemoryKeyValueStore(mapOf(NodeIdentityStore.KEY_NODE_ID to "ABCDEF01"))
        assertEquals("abcdef01", NodeIdentityStore(upper).load().nodeId)
        assertEquals("abcdef01", upper.getString(NodeIdentityStore.KEY_NODE_ID))
    }

    @Test
    fun identityEdits_arePersisted() {
        val kv = MemoryKeyValueStore()
        val store = NodeIdentityStore(kv)
        store.save(store.load().copy(name = "Pixel 9", peerAndroidId = 0x1234L, networkId = "cafe"))
        val loaded = NodeIdentityStore(kv).load()
        assertEquals("Pixel 9", loaded.name)
        assertEquals(0x1234L, loaded.peerAndroidId)
        assertEquals("cafe", loaded.effectiveNetworkId)
        val regenerated = store.regenerateNodeId()
        assertEquals("Pixel 9", regenerated.name)
        assertEquals(regenerated.nodeId, NodeIdentityStore(kv).load().nodeId)
        // NODE_ID_HEX_LEN (§2.3) is configurable for regeneration.
        assertEquals(16, store.regenerateNodeId(hexLength = 16).nodeId.length)
        assertNull(NodeIds.normalize("not-hex"))
        assertEquals("ab12", NodeIds.normalize("  AB12 "))
    }

    @Test
    fun handshakeDefaults_comeFromCoreTransport() {
        val identity = NodeIdentity("0b1d9e00", "OpenBridge")
        val ours = HandshakeConfig().buildConnect(identity)
        val microg = TransportConfig.microgConnect("0b1d9e00", "OpenBridge")
        assertEquals(microg, ours)
        val defaults = TransportConfig(role = ConnectionRole.PHONE, localConnect = microg)
        val built = HandshakeConfig().toTransportConfig(identity, SeqIdProvider { 0L }, TransportLogger.NONE)
        assertEquals(ConnectionRole.PHONE, built.role)
        assertTrue(built.sendConnectOnStart)
        assertEquals(defaults.syncStartVersion, built.syncStartVersion)
        assertEquals(defaults.cloudSeqId, built.cloudSeqId)
        assertEquals(defaults.heartbeatIntervalMillis, built.heartbeatIntervalMillis)
        assertEquals(defaults.peerTimeoutMillis, built.peerTimeoutMillis)
        assertNull(built.rpcSequence)
        // The sequence of the app numbers the RPCs of every session; the handshake's generation is microG's.
        val sequence = PersistedRpcSequence(MemoryKeyValueStore())
        assertSame(sequence, HandshakeConfig().toTransportConfig(identity, SeqIdProvider { 0L }, TransportLogger.NONE, sequence).rpcSequence)
    }

    @Test
    fun handshakeOverrides_reachTheConnect() {
        val c = HandshakeConfig(unknown4 = null, peerVersion = 2, peerMinimumVersion = 1)
            .buildConnect(NodeIdentity("ff", "Watchless", peerAndroidId = 42, networkId = "net"))
        assertNull(c.unknown4)
        assertEquals(2, c.peerVersion)
        assertEquals(1, c.peerMinimumVersion)
        assertEquals(42L, c.peerAndroidId)
        assertEquals("net", c.networkId)
    }

    @Test
    fun reconnectPolicy_isExponentialAndCapped() {
        val p = ReconnectPolicy(initialDelayMillis = 1_000, multiplier = 2.0, maxDelayMillis = 60_000)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), (1..8).map(p::delayAfter))
        assertEquals(60_000L, p.delayAfter(10_000))
    }

    @Test
    fun hostPortParsing() {
        assertEquals("127.0.0.1" to 5601, TcpStreamPairFactory.parseHostPort("127.0.0.1:5601"))
        assertEquals("10.0.2.2" to 5601, TcpStreamPairFactory.parseHostPort("10.0.2.2"))
        assertEquals("::1" to 7000, TcpStreamPairFactory.parseHostPort("[::1]:7000"))
        assertNull(TcpStreamPairFactory.parseHostPort("host:99999"))
        assertNull(TcpStreamPairFactory.parseHostPort(":5601"))
        assertNull(TcpStreamPairFactory.parseHostPort(""))
    }

    @Test
    fun csvDump_writesTestserverFormat_onePerSession() {
        val dir = Files.createTempDirectory("dump").toFile()
        try {
            val dump = CsvFrameDump(dir, "dev")
            dump.onFrame(FrameEvent(1, 1, FrameDirection.TX, 0, 2, byteArrayOf(0x0a, 0x7f)))
            dump.onFrame(FrameEvent(1, 2, FrameDirection.RX, 0, 1, byteArrayOf(-1)))
            dump.onFrame(FrameEvent(2, 1, FrameDirection.TX, 0, 0, ByteArray(0)))
            dump.close()
            val files = dir.listFiles()!!.sortedBy(File::getName)
            assertEquals(2, files.size)
            assertTrue(files[0].name, files[0].name.endsWith("_dev_s01.frames.csv"))
            assertEquals(listOf("seq,dir,len,hex", "1,TX,2,0a7f", "2,RX,1,ff"), files[0].readLines())
            assertEquals(listOf("seq,dir,len,hex", "1,TX,0,"), files[1].readLines())
        } finally {
            dir.deleteRecursively()
        }
    }
}
