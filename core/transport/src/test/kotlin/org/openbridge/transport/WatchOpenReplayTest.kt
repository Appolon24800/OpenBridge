/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

import org.junit.jupiter.api.Test
import org.openbridge.transport.proto.RootMessage
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The channel open of the real watch, replayed. The frame is frame 626 of the phone's session of
 * 2026-11-29 17:52 (`captures/2026-11-29_health-sync/20261129-165157_rfcomm_s01.frames.csv`, a private
 * capture that is not in Git). Samsung Health asked for a channel for its first data chunk, 699 KB
 * compressed, and the watch's `openChannel` timed out because the transport of that time registered
 * the channel and answered nothing.
 */
class WatchOpenReplayTest {
    private val watchOpen =
                "0afb018201f70108091220636f6d2e73616d73756e672e616e64726f69642e776561722e736865616c74681a28396361"+
                "353137306633383139313964666530343436666364616231386231396131343362333136332208323365356339336428"+
                "003200420837336265386665344a8a0112830108011112f0301773bbe82318012220636f6d2e73616d73756e672e616e"+
                "64726f69642e776561722e736865616c74682a2839636135313730663338313931396466653034343666636461623138"+
                "62313961313433623331363332262f73616d73756e675f6865616c74682f7765617261626c655f6d6573736167652f31"+
                "3030313540013000380050006801121b62596257444f73304f32534a32314d3146394d75716b77663574411801200128"+
                "09"

    @Test
    fun `the open of the watch is answered with an open ack`() {
        val (a, b) = socketPair()
        val listener = RecordingListener()
        val config = TransportConfig(ConnectionRole.PHONE, TransportConfig.microgConnect("23e5c93d", "OpenBridge"), seqIds = SeqIdProvider { 233L })
        WearableConnection.overSocket(a, config, listener).use { phone ->
            RawPeer(b).use { watch ->
                phone.start()
                watch.read()
                watch.send(RootMessage(connect = TransportConfig.microgConnect("73be8fe4", "Galaxy Watch6 Classic (4N1Y)")))
                watch.read()
                listener.await("handshake")

                watch.sendFrame(hex(watchOpen))

                // The channel, as the watch described it.
                val opened = assertNotNull(listener.await("channelOpened").channel)
                // A fixed64 on the wire: the eight bytes little-endian.
                assertEquals(0x23E8BB731730F012L, opened.channelId)
                assertFalse(opened.isOperator)
                assertEquals("/samsung_health/wearable_message/10015", opened.path)
                assertEquals("com.samsung.android.wear.shealth", opened.packageName)
                assertEquals(1, phone.channels.size)

                // And the answer, first thing on the wire.
                val answer = watch.readUntil { it.channelRequest != null }.channelRequest!!
                val control = assertNotNull(answer.request?.channelControlRequest)
                assertEquals(ChannelControlType.OPEN_ACK, control.type)
                assertEquals(0x23E8BB731730F012L, control.channelId)
                assertEquals(false, control.fromChannelOperator)
                assertEquals("com.samsung.android.wear.shealth", answer.packageName)
                assertEquals("9ca5170f381919dfe0446fcdab18b19a143b3163", answer.signatureDigest)
                assertEquals("73be8fe4", answer.targetNodeId)
                assertEquals("23e5c93d", answer.sourceNodeId)
                assertEquals(0, answer.unknown5)
                assertEquals(1, answer.priority)
                assertEquals(0, answer.generation)
                assertEquals(0L, listener.protocolErrors().size.toLong())
            }
        }
    }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
