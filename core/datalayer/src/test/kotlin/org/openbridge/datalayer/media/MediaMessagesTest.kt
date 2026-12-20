// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The codec against the three media messages of the stock capture of 2026-11-27 (hci.log, packets
 * 2657, 4642 and 4646): the watch's `watch_request` decodes, and the two `media_update` of the Galaxy
 * S21 come out byte for byte.
 */
class MediaMessagesTest {
    private companion object {
        /** The watch's subscription request, 293 bytes (packet 4642). */
        val WATCH_REQUEST: String = MediaGolden.WATCH_REQUEST.joinToString("") { "%02x".format(it) }
        /** The S21 at connect: no subscription, state lost (packet 2657). */
        const val UPDATE_STATE_LOST = "120022020801"
        /** The S21's answer to the subscription: the token, no session (packet 4646). */
        const val UPDATE_ANSWER = "0a2436306231666464662d346339372d343933332d383938642d3833653966643431323234391200"
        const val TOKEN = "60b1fddf-4c97-4933-898d-83e9fd412249"
    }

    @Test
    fun theWatchRequestOfTheCaptureDecodes() {
        val request = MediaMessages.decodeWatchRequest(hex(WATCH_REQUEST))!!

        assertNull("the capture holds no command", request.commands)
        val subscription = request.subscription!!
        assertEquals(TOKEN, subscription.requestToken)
        assertEquals(listOf("OA", "auto-launch"), subscription.names)
    }

    @Test
    fun theTwoMediaUpdatesOfTheCaptureEncodeByteForByte() {
        val lost = MediaStateUpdate(sessions = emptyList(), stateLost = true)
        assertEquals(UPDATE_STATE_LOST, hex(MediaMessages.encodeMediaUpdate(lost)))

        val answer = MediaStateUpdate(activeSubscriptionRequestToken = TOKEN, sessions = emptyList())
        assertEquals(UPDATE_ANSWER, hex(MediaMessages.encodeMediaUpdate(answer)))
    }

    @Test
    fun aSessionEncodesWithItsFieldsAndDecodes() {
        val session = MediaSessionInfo(
            sessionId = "phone:org.example.player",
            packageName = "org.example.player",
            applicationLabel = "Player",
            volume = DeviceVolume(0, 15, 7, muted = false),
            playWhenReady = true,
            playbackState = MediaMessages.STATE_READY,
            positionMillis = 61_500L,
            speed = 1.0f,
            metadata = MediaMetadata(title = "Song", artist = "Artist", durationMillis = 240_000L),
            playerCommands = PlayerCommands(playPause = true, seekToNextMediaItem = true, seekToPreviousMediaItem = true, setDeviceVolume = true),
            mediaNotificationActive = true,
            isPlaying = true,
        )
        val update = MediaStateUpdate(activeSubscriptionRequestToken = TOKEN, sessions = listOf(session))
        val bytes = MediaMessages.encodeMediaUpdate(update)

        // Field by field, as the wire has it: token, the list with one session, nothing else.
        val top = ProtoReader.read(bytes)
        assertEquals(listOf(1, 2), top.map { it.number })
        assertEquals(TOKEN, top[0].bytes.toString(Charsets.UTF_8))
        val list = ProtoReader.read(top[1].bytes)
        assertEquals(1, list.size)
        assertEquals(1, list[0].number)
        val fields = ProtoReader.read(list[0].bytes).associateBy { it.number }
        assertEquals(setOf(1, 2, 4, 7, 8, 9, 10, 11, 13, 16, 19, 23), fields.keys)
        assertEquals("phone:org.example.player", fields.getValue(1).bytes.toString(Charsets.UTF_8))
        assertEquals("Player", fields.getValue(4).bytes.toString(Charsets.UTF_8))
        assertEquals(1L, fields.getValue(8).varint)
        assertEquals(3L, fields.getValue(9).varint)
        val volume = ProtoReader.read(fields.getValue(7).bytes).associateBy { it.number }
        assertEquals(listOf(0L, 15L, 7L, 0L), listOf(1, 2, 3, 4).map { volume.getValue(it).varint })
        val position = ProtoReader.read(fields.getValue(10).bytes)
        assertEquals(61_500L, SecondsNanos.decode(position[0].bytes).toMillis())
        val metadata = ProtoReader.read(fields.getValue(13).bytes).associateBy { it.number }
        assertEquals("Song", metadata.getValue(1).bytes.toString(Charsets.UTF_8))
        assertEquals("Artist", metadata.getValue(4).bytes.toString(Charsets.UTF_8))
        assertEquals(240_000L, SecondsNanos.decode(metadata.getValue(5).bytes).toMillis())
        val commands = ProtoReader.read(fields.getValue(16).bytes).associateBy { it.number }
        assertEquals(listOf(1L, 0L, 1L, 0L, 1L, 0L, 0L, 0L, 1L, 0L), (1..10).map { commands[it]?.varint ?: 0L })
        assertEquals(1.0f, java.nio.ByteBuffer.wrap(fields.getValue(11).bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).float)

        // A session without a session: the token alone, with an empty list.
        val none = MediaMessages.encodeMediaUpdate(MediaStateUpdate(activeSubscriptionRequestToken = "x"))
        assertEquals("0a01781200", hex(none))
    }

    @Test
    fun artworkAndTheApplicationIconAreKeysAndTheImagesGoInAnAssetMap() {
        // Not captured: the stock phone of 2026-11-27 had no session. The fields are the named ones of the
        // watch's media app: MediaSessionInfo 5 applicationIcon_, MediaMetadata 6 artwork_, update 3 mediaAssets_.
        val art = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0x11)
        val icon = byteArrayOf(1)
        val session = MediaSessionInfo(
            sessionId = "phone:org.example.player",
            packageName = "org.example.player",
            applicationIcon = "icon-key",
            metadata = MediaMetadata(title = "Song", artwork = "art-key"),
        )
        val update = MediaStateUpdate(activeSubscriptionRequestToken = TOKEN, sessions = listOf(session), assets = mapOf("icon-key" to icon, "art-key" to art))

        val top = ProtoReader.read(MediaMessages.encodeMediaUpdate(update))

        assertEquals("token, the session list, then one map entry per image in key order", listOf(1, 2, 3, 3), top.map { it.number })
        val entries = top.filter { it.number == 3 }.map { ProtoReader.read(it.bytes).associateBy { field -> field.number } }
        assertEquals("art-key", entries[0].getValue(1).bytes.toString(Charsets.UTF_8))
        assertArrayEquals(art, entries[0].getValue(2).bytes)
        assertEquals("icon-key", entries[1].getValue(1).bytes.toString(Charsets.UTF_8))
        assertArrayEquals(icon, entries[1].getValue(2).bytes)
        val fields = ProtoReader.read(ProtoReader.read(top[1].bytes).single().bytes).associateBy { it.number }
        assertEquals("icon-key", fields.getValue(5).bytes.toString(Charsets.UTF_8))
        val metadata = ProtoReader.read(fields.getValue(13).bytes).associateBy { it.number }
        assertEquals("art-key", metadata.getValue(6).bytes.toString(Charsets.UTF_8))
    }

    @Test
    fun theQueueAndItsCurrentItemAreFields12And14() {
        // Not captured. The numbers are the named fields of the watch's `C0015h`: 12 currentMediaItemIndex_,
        // 14 queue_ { repeated QueueItem 1 isSeekable_, 2 isPlaceholder_, 3 mediaMetadata_ }.
        fun sessionFields(info: MediaSessionInfo): Map<Int, ProtoField> {
            val update = MediaMessages.encodeMediaUpdate(MediaStateUpdate(sessions = listOf(info)))
            val list = ProtoReader.read(update).single { it.number == 2 }
            val session = ProtoReader.read(list.bytes).single()
            return ProtoReader.read(session.bytes).associateBy { it.number }
        }
        val items = listOf("One", "Two", "Three").map { QueueItem(title = it, subtitle = "Artist", durationMillis = 180_000L, mediaUri = "song://$it") }
        val fields = sessionFields(MediaSessionInfo(sessionId = "s", packageName = "p", currentMediaItemIndex = 1, queue = items))

        assertEquals(1L, fields.getValue(12).varint)
        val queue = ProtoReader.read(fields.getValue(14).bytes)
        assertEquals(listOf(1, 1, 1), queue.map { it.number })
        val first = ProtoReader.read(queue[0].bytes)
        assertEquals(listOf(1L, 0L), first.take(2).map { it.varint })
        val metadata = ProtoReader.read(first[2].bytes)
        assertEquals(listOf(1, 2, 5, 8), metadata.map { it.number })
        assertEquals("One", metadata[0].bytes.toString(Charsets.UTF_8))
        assertEquals(180_000L, SecondsNanos.decode(metadata[2].bytes).toMillis())
        assertEquals("song://One", metadata[3].bytes.toString(Charsets.UTF_8))

        // An index outside the queue, or a queue without one, sends neither field.
        val session = MediaSessionInfo(sessionId = "s", packageName = "p", currentMediaItemIndex = 1, queue = items)
        for (broken in listOf(session.copy(currentMediaItemIndex = 3), session.copy(currentMediaItemIndex = null))) {
            val plain = sessionFields(broken)
            assertFalse(plain.any { it.key == 12 || it.key == 14 })
        }
    }

    @Test
    fun aSubscriptionThatLostItsStateSaysSo() {
        fun subscription(lost: Boolean?) = ProtoWriter().message(2) {
            string(1, TOKEN)
            lost?.let { state -> message(3) { bool(1, state) } }
        }.build()

        assertEquals(SubscriptionRequest(TOKEN, emptyList()), MediaMessages.decodeWatchRequest(subscription(null))!!.subscription)
        assertEquals(SubscriptionRequest(TOKEN, emptyList(), stateLost = false), MediaMessages.decodeWatchRequest(subscription(false))!!.subscription)
        assertEquals(SubscriptionRequest(TOKEN, emptyList(), stateLost = true), MediaMessages.decodeWatchRequest(subscription(true))!!.subscription)
    }

    @Test
    fun durationsRoundTripThroughSecondsAndNanos() {
        for (millis in listOf(0L, 1L, 999L, 61_500L, 3_600_000L)) {
            assertEquals(millis, SecondsNanos.ofMillis(millis).toMillis())
        }
    }

    @Test
    fun durationMillisSaturatesOnOverflow() {
        assertEquals(Long.MAX_VALUE, SecondsNanos(Long.MAX_VALUE, 0).toMillis())
        assertEquals(Long.MIN_VALUE, SecondsNanos(Long.MIN_VALUE, 0).toMillis())
    }

    @Test
    fun notAMediaRequestIsRejectedAndCommandsDecode() {
        assertNull(MediaMessages.decodeWatchRequest(ByteArray(0)))
        assertNull(MediaMessages.decodeWatchRequest("junk".toByteArray()))
        assertNull(MediaMessages.decodeWatchRequest(ByteArray(4) { 10 }))

        // No stock capture holds a command. This one is written as the named classes say: a command
        // request with a token, for one session, with play, next, a volume and a seek.
        val play = ProtoWriter().bool(1, true).build()
        val next = ProtoWriter().build()
        val volume = ProtoWriter().varint(1, 9).build()
        val seek = ProtoWriter().message(1) { SecondsNanos.ofMillis(90_000L).encode(this) }.build()
        val session = ProtoWriter().message(2) { bytes(1, play) }.message(2) { bytes(2, next) }.message(2) { bytes(7, volume) }.message(2) { bytes(4, seek) }.build()
        val requestBytes = ProtoWriter().message(1) { bytes(1, session); string(2, "cmd-1") }.build()

        val request = MediaMessages.decodeWatchRequest(requestBytes)!!

        assertNull(request.subscription)
        assertEquals("cmd-1", request.commands!!.requestToken)
        val commands = request.commands.sessions.single()
        assertNull(commands.sessionId)
        assertEquals(
            listOf(MediaCommand.Play(true), MediaCommand.SeekToNext, MediaCommand.SetDeviceVolume(9), MediaCommand.SeekToPosition(90_000L)),
            commands.commands,
        )

        val muted = ProtoWriter().message(10) { bool(1, true) }.build()
        assertEquals(MediaCommand.SetDeviceMuted(true), MediaMessages.decodeCommand(muted))
        assertEquals(MediaCommand.SeekToItem(3), MediaMessages.decodeCommand(ProtoWriter().message(12) { varint(1, 3) }.build()))
        assertEquals(MediaCommand.CustomAction("thumbs_up"), MediaMessages.decodeCommand(ProtoWriter().message(11) { string(1, "thumbs_up") }.build()))
        assertEquals(MediaCommand.Unknown(13), MediaMessages.decodeCommand(ProtoWriter().message(13) { varint(1, 1) }.build()))
        assertNull(MediaMessages.decodeCommand(ProtoWriter().build()))
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { index -> text.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
}
