/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

import org.junit.jupiter.api.Test
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SyncStart
import org.openbridge.transport.proto.SyncTableEntry
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandshakeTest {
    private fun table(syncStart: SyncStart) = syncStart.syncTable.map { it.key to it.value_ }

    @Test
    fun `phone role and watch role complete the hello walk with each other`() {
        ConnectedPair().use { pair ->
            // Inbound order on each side: Connect, then SyncStart.
            assertEquals(listOf("connect", "syncStart"), pair.phoneListener.messageKinds())
            assertEquals(listOf("connect", "syncStart"), pair.watchListener.messageKinds())

            assertEquals(ConnectionState.ESTABLISHED, pair.phone.state)
            assertEquals(ConnectionState.ESTABLISHED, pair.watch.state)
            assertEquals(WATCH_ID, pair.phone.peerNodeId)
            assertEquals(PHONE_ID, pair.watch.peerNodeId)
            assertEquals("Watch", pair.phone.remoteConnect!!.name)

            val fromWatch = pair.phone.remoteSyncStart!!
            assertEquals(2, fromWatch.version)
            assertEquals(-1L, fromWatch.receivedSeqId)
            assertEquals(listOf("cloud" to 1L, WATCH_ID to 3L, PHONE_ID to 7L), table(fromWatch))

            val fromPhone = pair.watch.remoteSyncStart!!
            assertEquals(listOf("cloud" to 1L, PHONE_ID to 7L, WATCH_ID to 3L), table(fromPhone))

            assertEquals(1, pair.phoneListener.of("handshake").size)
            assertTrue(pair.phoneListener.protocolErrors().isEmpty())
            assertTrue(pair.watchListener.protocolErrors().isEmpty())
        }
    }

    @Test
    fun `phone role speaks first and answers the watch Connect with SyncStart`() {
        val (a, b) = socketPair()
        val listener = RecordingListener()
        val phone = WearableConnection.overSocket(a, phoneConfig(), listener)
        RawPeer(b).use { watch ->
            phone.start()
            val hello = assertNotNull(watch.read().connect)
            assertEquals(PHONE_ID, hello.id)
            assertEquals("Phone", hello.name)
            assertEquals(1234L, hello.peerAndroidId)
            assertEquals(1, hello.peerVersion)
            assertEquals(3, hello.unknown4)
            assertEquals(ConnectionState.HANDSHAKING, phone.state)
            watch.expectSilence(200) // nothing else until the watch says hello

            watch.send(RootMessage(connect = TransportConfig.microgConnect(WATCH_ID, "Watch")))
            val sync = assertNotNull(watch.read().syncStart)
            assertEquals(2, sync.version)
            assertEquals(-1L, sync.receivedSeqId)
            assertEquals(listOf("cloud" to 1L, PHONE_ID to 7L, WATCH_ID to 3L), table(sync))
            listener.await("handshake")
            assertEquals(ConnectionState.ESTABLISHED, phone.state)

            val watchSync = SyncStart(receivedSeqId = 5L, version = 2, syncTable = listOf(SyncTableEntry(key = PHONE_ID, value_ = 9L)))
            watch.send(RootMessage(syncStart = watchSync))
            assertEquals(watchSync, listener.await("syncStart").value)
            assertEquals(watchSync, phone.remoteSyncStart)
        }
        phone.close()
        assertTrue(phone.awaitClosed(5, TimeUnit.SECONDS))
    }

    @Test
    fun `watch role waits for the phone Connect, then sends Connect and SyncStart`() {
        val (a, b) = socketPair()
        val listener = RecordingListener()
        val watch = WearableConnection.overSocket(b, watchConfig(), listener)
        RawPeer(a).use { phone ->
            watch.start()
            phone.expectSilence(300) // the watch role does not speak first
            assertNull(watch.remoteConnect)

            phone.send(RootMessage(connect = TransportConfig.microgConnect(PHONE_ID, "Phone")))
            val hello = assertNotNull(phone.read().connect)
            assertEquals(WATCH_ID, hello.id)
            val sync = assertNotNull(phone.read().syncStart)
            assertEquals(listOf("cloud" to 1L, WATCH_ID to 3L, PHONE_ID to 7L), table(sync))
            assertEquals(PHONE_ID, listener.await("handshake").let { (it.value as org.openbridge.transport.proto.Connect).id })
        }
        // The raw peer hung up: the watch sees an EOF disconnect.
        val disconnected = listener.await("disconnected")
        assertIs<java.io.IOException>(disconnected.value)
        assertTrue(watch.awaitClosed(5, TimeUnit.SECONDS))
        assertEquals(ConnectionState.CLOSED, watch.state)
    }

    @Test
    fun `handshake knobs - connect order override, no cloud entry, no sync start`() {
        val (a, b) = socketPair()
        val config = watchConfig { it.copy(sendConnectOnStart = true, cloudSeqId = null, syncStartVersion = 3) }
        val watch = WearableConnection.overSocket(b, config, RecordingListener())
        RawPeer(a).use { phone ->
            watch.start()
            assertEquals(WATCH_ID, phone.read().connect?.id) // overridden: speaks first
            phone.send(RootMessage(connect = TransportConfig.microgConnect(PHONE_ID, "Phone")))
            val sync = assertNotNull(phone.read().syncStart)
            assertEquals(3, sync.version)
            assertEquals(listOf(WATCH_ID to 3L, PHONE_ID to 7L), table(sync))
        }
        watch.close()

        val (c, d) = socketPair()
        val quiet = WearableConnection.overSocket(d, phoneConfig { it.copy(sendSyncStart = false) }, RecordingListener())
        RawPeer(c).use { peer ->
            quiet.start()
            peer.read()
            peer.send(RootMessage(connect = TransportConfig.microgConnect(WATCH_ID, "Watch")))
            peer.expectSilence(200)
        }
        quiet.close()
    }

    @Test
    fun `local close reports a null cause and fails later sends`() {
        val pair = ConnectedPair()
        pair.phone.close()
        assertNull(pair.phoneListener.await("disconnected").value)
        pair.watchListener.await("disconnected")
        val failed = pair.phone.sendHeartbeat()
        assertTrue(failed.isCompletedExceptionally)
        pair.close()
    }
}
