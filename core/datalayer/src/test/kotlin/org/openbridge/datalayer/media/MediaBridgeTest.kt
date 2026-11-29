// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.companion.CompanionProfile
import org.openbridge.datalayer.session.LoopbackFactory
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.StreamPair
import org.openbridge.datalayer.session.awaitState
import org.openbridge.datalayer.session.startWatch
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableConnection
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SyncStart
import org.openbridge.transport.proto.SyncTableEntry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The media bridge against a watch-role connection: the stock subscription, then commands and changes. */
class MediaBridgeTest {
    private val managers = mutableListOf<SessionManager>()
    private val watches = mutableListOf<WearableConnection>()
    private val plugin = CompanionProfile.SAMSUNG_PLUGIN

    @After
    fun tearDown() {
        managers.forEach { it.disconnect(awaitMillis = 3_000) }
        watches.forEach { it.close() }
    }

    private class Rig(
        val bridge: MediaBridge,
        val host: RecordingHost,
        val manager: SessionManager,
        val watch: WearableConnection,
        val watchListener: RecordingWatch,
        val rest: Rest,
    )

    private class RecordingWatch : TransportListener {
        val rpcs = LinkedBlockingQueue<Request>()

        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcs += request
        }
    }

    /** What the phone does: lists its sessions, hands over images and notes what the watch asked. */
    private class RecordingHost(vararg sessions: MediaSessionInfo) : MediaBridge.Host {
        var listed: List<MediaSessionInfo> = sessions.toList()
        val applied = CopyOnWriteArrayList<Pair<String?, MediaCommand>>()
        var failNext = false

        /** The images the phone holds, by key. */
        var images: Map<String, ByteArray> = emptyMap()

        override fun sessions(): List<MediaSessionInfo> = listed

        override fun asset(key: String): ByteArray? = images[key]

        override fun apply(sessionId: String?, command: MediaCommand): Boolean {
            applied += sessionId to command
            if (failNext) {
                failNext = false
                return false
            }
            return true
        }
    }

    private class Rest : TransportListener {
        val rpcs = CopyOnWriteArrayList<String>()

        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcs += request.path ?: ""
        }
    }

    private fun session(name: String, playing: Boolean = true) = MediaSessionInfo(
        sessionId = "phone:$name",
        packageName = name,
        applicationLabel = "Player",
        volume = DeviceVolume(0, 15, 7, muted = false),
        playWhenReady = playing,
        playbackState = MediaMessages.STATE_READY,
        metadata = MediaMetadata(title = "Song", artist = "Artist", durationMillis = 240_000L),
        playerCommands = PlayerCommands(playPause = true, seekToNextMediaItem = true, seekToPreviousMediaItem = true, setDeviceVolume = true),
    )

    private fun connect(host: RecordingHost, enabled: () -> Boolean = { true }): Rig {
        val factory = LoopbackFactory()
        val rest = Rest()
        val bridge = MediaBridge(owner = plugin, host = host, delegate = rest, enabled = enabled)
        val manager = SessionManager({ NodeIdentity(nodeId = NODE, name = "OpenBridge") }, listener = bridge).also { managers += it }
        assertTrue(manager.connect(factory))
        val end: StreamPair = factory.watchEnds.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no link was opened")
        val watchListener = RecordingWatch()
        val watch = startWatch(end, watchListener, nodeId = WATCH).also { watches += it }
        awaitState(manager) { it is SessionState.Connected }
        return Rig(bridge, host, manager, watch, watchListener, rest)
    }

    private fun Request.asUpdate(): MediaStateUpdate {
        assertEquals(MediaMessages.PATH_MEDIA_UPDATE, path)
        assertEquals(plugin.packageName, packageName)
        assertEquals(plugin.signatureDigest, signatureDigest)
        val token = ProtoReader.read(rawData!!.toByteArray()).firstOrNull { it.number == 1 }?.bytes?.toString(Charsets.UTF_8)
        val list = ProtoReader.read(rawData!!.toByteArray()).firstOrNull { it.number == 2 }?.bytes ?: ByteArray(0)
        val sessions = ProtoReader.read(list).filter { it.number == 1 }.map { entry ->
            val fields = ProtoReader.read(entry.bytes).associateBy { it.number }
            MediaSessionInfo(
                sessionId = fields.getValue(1).bytes.toString(Charsets.UTF_8),
                packageName = fields.getValue(2).bytes.toString(Charsets.UTF_8),
                playWhenReady = fields[8]?.varint == 1L,
                playbackState = fields[9]?.varint?.toInt() ?: 0,
            )
        }
        val last = ProtoReader.read(rawData!!.toByteArray()).firstOrNull { it.number == 5 }?.bytes?.toString(Charsets.UTF_8)
        val assets = ProtoReader.read(rawData!!.toByteArray()).filter { it.number == 3 }.associate { entry ->
            val fields = ProtoReader.read(entry.bytes).associateBy { it.number }
            fields.getValue(1).bytes.toString(Charsets.UTF_8) to fields.getValue(2).bytes
        }
        return MediaStateUpdate(token, sessions, null, last, assets)
    }

    private fun subscribe(rig: Rig, requestId: Int = 33): Request {
        rig.watch.send(
            RootMessage(
                rpcRequest = Request(
                    requestId = requestId,
                    path = MediaMessages.PATH_WATCH_REQUEST,
                    rawData = MediaGolden.WATCH_REQUEST.toByteString(),
                    sourceNodeId = WATCH,
                    targetNodeId = NODE,
                    packageName = "com.samsung.android.wcs.extension",
                ),
            ),
        )
        return rig.watchListener.rpcs.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no media update")
    }

    @Test
    fun theStockSubscriptionIsAnsweredWithTheSessionsAndTheToken() {
        val rig = connect(RecordingHost(session("org.example.player")))
        assertTrue("nothing goes out before the watch asks", rig.watchListener.rpcs.poll(300, TimeUnit.MILLISECONDS) == null)

        val answer = subscribe(rig).asUpdate()

        assertEquals(MediaGolden.TOKEN, answer.activeSubscriptionRequestToken)
        assertNull(answer.lastCommandRequestToken)
        assertEquals(listOf("phone:org.example.player"), answer.sessions.map { it.sessionId })
        val shown = answer.sessions.single()
        assertTrue(shown.playWhenReady)
        assertEquals(MediaMessages.STATE_READY, shown.playbackState)
    }

    @Test
    fun aChangeOnThePhoneIsPushedWithTheSubscriptionToken() {
        val rig = connect(RecordingHost())
        rig.bridge.push(rig.manager.connection!!)
        assertTrue("no subscription yet: nothing goes out", rig.watchListener.rpcs.poll(300, TimeUnit.MILLISECONDS) == null)

        val first = subscribe(rig).asUpdate()
        assertTrue("no session on the phone: an empty list", first.sessions.isEmpty())

        rig.host.listed = listOf(session("org.example.player", playing = false))
        rig.bridge.push(rig.manager.connection!!)

        val pushed = rig.watchListener.rpcs.poll(5, TimeUnit.SECONDS)?.asUpdate() ?: throw AssertionError("no push")
        assertEquals(MediaGolden.TOKEN, pushed.activeSubscriptionRequestToken)
        assertEquals("phone:org.example.player", pushed.sessions.single().sessionId)
        assertEquals(false, pushed.sessions.single().playWhenReady)
    }

    @Test
    fun commandsRunOnTheHostAndTheAnswerCarriesTheCommandToken() {
        val rig = connect(RecordingHost(session("org.example.player")))
        subscribe(rig)

        // No stock capture holds a command. Built as the named classes say: a command request with the
        // token "cmd-7", for the session the watch shows, with play and next.
        val play = ProtoWriter().bool(1, true).build()
        val session = ProtoWriter().message(2) { bytes(1, play) }.message(2) { bytes(2, ProtoWriter().build()) }.build()
        val request = ProtoWriter().message(1) { bytes(1, session); string(2, "cmd-7") }.build()
        rig.watch.send(RootMessage(rpcRequest = Request(requestId = 34, path = MediaMessages.PATH_WATCH_REQUEST, rawData = request.toByteString(), sourceNodeId = WATCH, targetNodeId = NODE)))
        val answer = rig.watchListener.rpcs.poll(5, TimeUnit.SECONDS)?.asUpdate() ?: throw AssertionError("no answer")

        assertEquals(listOf(null to MediaCommand.Play(true), null to MediaCommand.SeekToNext), rig.host.applied.toList())
        assertEquals("cmd-7", answer.lastCommandRequestToken)
        assertEquals("the subscription token goes on every update", MediaGolden.TOKEN, answer.activeSubscriptionRequestToken)
        assertEquals("the sessions follow, so the watch shows the new state", "phone:org.example.player", answer.sessions.single().sessionId)
        assertTrue("other requests reach the rest of the chain untouched", rig.rest.rpcs.isEmpty())
    }

    @Test
    fun aCommandWithASessionIdIsAppliedToThatSessionAndAFailureDoesNotStopTheRest() {
        val rig = connect(RecordingHost(session("org.example.player")))
        rig.host.failNext = true

        val pause = ProtoWriter().bool(1, false).build()
        val session = ProtoWriter().string(1, "phone:org.example.player")
            .message(2) { bytes(1, pause) }
            .message(2) { bytes(3, ProtoWriter().build()) }
            .build()
        val request = ProtoWriter().message(1) { bytes(1, session) }.build()
        rig.watch.send(RootMessage(rpcRequest = Request(requestId = 35, path = MediaMessages.PATH_WATCH_REQUEST, rawData = request.toByteString(), sourceNodeId = WATCH)))
        val answer = rig.watchListener.rpcs.poll(5, TimeUnit.SECONDS)?.asUpdate() ?: throw AssertionError("no answer")

        assertEquals(listOf("phone:org.example.player" to MediaCommand.Play(false), "phone:org.example.player" to MediaCommand.SeekToPrevious), rig.host.applied.toList())
        assertNull(answer.lastCommandRequestToken)
        assertNull("no subscription was made on this connection", answer.activeSubscriptionRequestToken)
    }

    @Test
    fun anOffBridgeAnswersAnEmptyListAndRunsNothing() {
        val rig = connect(RecordingHost(session("org.example.player")), enabled = { false })
        val answer = subscribe(rig).asUpdate()

        assertEquals(MediaGolden.TOKEN, answer.activeSubscriptionRequestToken)
        assertTrue("off: no session is shown", answer.sessions.isEmpty())
        assertTrue(rig.host.applied.isEmpty())

        // Nothing is remembered: a change on the phone is not pushed.
        rig.bridge.push(rig.manager.connection!!)
        assertTrue(rig.watchListener.rpcs.poll(300, TimeUnit.MILLISECONDS) == null)
    }

    @Test
    fun anImageGoesOncePerConnectionAndAgainWhenTheWatchLostItsState() {
        val art = byteArrayOf(0xff.toByte(), 0xd8.toByte())
        val withArt = session("org.example.player").let { it.copy(metadata = it.metadata!!.copy(artwork = "art-key")) }
        val host = RecordingHost(withArt).also { it.images = mapOf("art-key" to art) }
        val rig = connect(host)

        val first = subscribe(rig).asUpdate()
        assertArrayEquals(art, first.assets["art-key"])

        rig.bridge.push(rig.manager.connection!!)
        assertTrue("the watch keeps an image it got: a push does not carry it again", rig.watchListener.rpcs.poll(5, TimeUnit.SECONDS)!!.asUpdate().assets.isEmpty())

        // The watch's subscription after it lost its state, as the watch sends it at connect.
        val lost = ProtoWriter().message(2) { string(1, "lost-1"); message(3) { bool(1, true) } }.build()
        rig.watch.send(RootMessage(rpcRequest = Request(requestId = 36, path = MediaMessages.PATH_WATCH_REQUEST, rawData = lost.toByteString(), sourceNodeId = WATCH, targetNodeId = NODE)))
        val again = rig.watchListener.rpcs.poll(5, TimeUnit.SECONDS)!!.asUpdate()

        assertEquals("lost-1", again.activeSubscriptionRequestToken)
        assertArrayEquals(art, again.assets["art-key"])
    }

    @Test
    fun anImageThePhoneDoesNotHoldYetIsAskedForAgain() {
        val art = byteArrayOf(7)
        val withArt = session("org.example.player").let { it.copy(metadata = it.metadata!!.copy(artwork = "art-key")) }
        val host = RecordingHost(withArt)
        val rig = connect(host)

        assertTrue(subscribe(rig).asUpdate().assets.isEmpty())

        host.images = mapOf("art-key" to art)
        rig.bridge.push(rig.manager.connection!!)

        assertArrayEquals(art, rig.watchListener.rpcs.poll(5, TimeUnit.SECONDS)!!.asUpdate().assets["art-key"])
    }

    @Test
    fun aRequestThatIsNotAMediaRequestIsDroppedAndLogged() {
        val rig = connect(RecordingHost())
        val lines = mutableListOf<String>()
        val bridge = MediaBridge(plugin, rig.host, log = { lines += it })
        bridge.onRpcRequest(rig.manager.connection!!, Request(requestId = 1, path = MediaMessages.PATH_WATCH_REQUEST, rawData = "junk".toByteArray().toByteString(), sourceNodeId = WATCH))

        assertTrue(rig.watchListener.rpcs.isEmpty())
        assertTrue(lines.single().contains("not a media request"))
    }

    @Test
    fun afterADisconnectNothingIsPushed() {
        val rig = connect(RecordingHost(session("org.example.player")))
        subscribe(rig)
        val connection = rig.manager.connection!!

        rig.manager.disconnect(awaitMillis = 3_000)
        awaitState(rig.manager) { it == SessionState.Idle }
        rig.bridge.push(connection)

        assertTrue("the connection is closed and the subscription forgotten", rig.watchListener.rpcs.poll(300, TimeUnit.MILLISECONDS) == null)
    }

    private companion object {
        const val NODE = "23e5c93d"
        const val WATCH = "73be8fe4"
    }
}
