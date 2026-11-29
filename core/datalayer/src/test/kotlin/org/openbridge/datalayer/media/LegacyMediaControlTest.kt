// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.companion.CompanionProfile
import org.openbridge.datalayer.json.Jsons.arr
import org.openbridge.datalayer.json.Jsons.int
import org.openbridge.datalayer.json.Jsons.obj
import org.openbridge.datalayer.json.Jsons.str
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The legacy media control against a watch-role connection, with the requests the watch's media
 * controller sent on 2026-11-29 (its logcat of 17:05, captures/2026-11-29_media-volume-audio-source).
 */
class LegacyMediaControlTest {
    private val managers = mutableListOf<SessionManager>()
    private val watches = mutableListOf<WearableConnection>()
    private val plugin = CompanionProfile.SAMSUNG_PLUGIN

    @After
    fun tearDown() {
        managers.forEach { it.disconnect(awaitMillis = 3_000) }
        watches.forEach { it.close() }
    }

    private class Rig(val control: LegacyMediaControl, val host: RecordingHost, val manager: SessionManager, val watch: WearableConnection, val watchListener: RecordingWatch, val rest: Rest, val lines: MutableList<String>)

    private class RecordingWatch : TransportListener {
        val rpcs = LinkedBlockingQueue<Request>()

        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcs += request
        }
    }

    /** What the phone does, and what the watch asked of it. */
    private class RecordingHost : LegacyMediaControl.Host {
        val app = LegacyApp(APP, "Resonus", "1.9.4", "iVBORw0K")
        var volume = LegacyVolume(4, 25, app = app)
        var outputs = listOf(LegacyAudioOutput(id = 2, type = 2, productName = "Pixel 10a Speaker", isActive = true))
        var track: LegacyTrack? = LegacyTrack(app, title = "Waited All Night", artist = "Jamie xx", durationMillis = 208334)
        var playback: LegacyPlayback? = LegacyPlayback(app, state = 2, positionMillis = 33277, actions = 950, speed = 0f, queueItemId = 12)
        var queue: LegacyQueue? = LegacyQueue(app, items = listOf(LegacyQueueItem(12, "m1", "Waited All Night")))
        var hasSession = true
        var refuseVolume = false
        var failVolumeRead = false
        val asked = CopyOnWriteArrayList<String>()

        override fun volume(): LegacyVolume {
            if (failVolumeRead) throw IllegalStateException("no audio service")
            return volume
        }

        override fun controlVolume(command: String, value: Int): Boolean {
            asked += "volume $command $value"
            if (refuseVolume) return false
            if (command == "0") volume = volume.copy(volume = value)
            return true
        }

        override fun audioOutputs(): List<LegacyAudioOutput> = outputs

        override fun selectAudioOutput(type: Int, address: String): Boolean {
            asked += "output $type $address"
            return false
        }

        private fun session(appId: String): LegacyApp? = app.takeIf { hasSession && (appId.isEmpty() || appId == APP) }

        override fun app(appId: String): LegacyApp? = session(appId)

        override fun track(appId: String): LegacyTrack? = track.takeIf { session(appId) != null }

        override fun playback(appId: String): LegacyPlayback? = playback.takeIf { session(appId) != null }

        override fun queue(appId: String): LegacyQueue? = queue.takeIf { session(appId) != null }

        override fun sendKey(appId: String, keyCode: Int): Boolean {
            asked += "key ${appId.ifEmpty { "active" }} $keyCode"
            return session(appId) != null
        }

        override fun customAction(appId: String, index: Int, action: String): Boolean {
            asked += "custom $appId $index $action"
            return true
        }
    }

    private class Rest : TransportListener {
        val rpcs = CopyOnWriteArrayList<String>()

        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcs += request.path.orEmpty()
        }
    }

    private var now = 1_000_000L

    private fun connect(host: RecordingHost, enabled: () -> Boolean = { true }): Rig {
        val factory = LoopbackFactory()
        val rest = Rest()
        val lines = mutableListOf<String>()
        val control = LegacyMediaControl(owner = plugin, host = host, delegate = rest, enabled = enabled, log = { lines += it }, clock = { now })
        val manager = SessionManager({ NodeIdentity(nodeId = NODE, name = "OpenBridge") }, listener = control).also { managers += it }
        assertTrue(manager.connect(factory))
        val end: StreamPair = factory.watchEnds.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no link was opened")
        val watchListener = RecordingWatch()
        val watch = startWatch(end, watchListener, nodeId = WATCH).also { watches += it }
        awaitState(manager) { it is SessionState.Connected }
        return Rig(control, host, manager, watch, watchListener, rest, lines)
    }

    /** The watch says [json] on the path its `msgId` names. */
    private fun Rig.say(json: String) {
        val msgId = Regex("\"msgId\":\"([a-z_]+)\"").find(json)!!.groupValues[1]
        say(LegacyMessages.ROOT + msgId, json)
    }

    private fun Rig.say(path: String, json: String) {
        watch.send(
            RootMessage(
                rpcRequest = Request(
                    requestId = (requestIds++).toInt(),
                    path = path,
                    rawData = json.encodeToByteArray().toByteString(),
                    sourceNodeId = WATCH,
                    targetNodeId = NODE,
                    packageName = "com.samsung.android.mediacontroller",
                ),
            ),
        )
    }

    private var requestIds = 100L

    private class Reply(val request: Request) {
        val path: String get() = request.path.orEmpty()
        val message: LegacyMessages.Message = LegacyMessages.decode(request.rawData!!.toByteArray()) ?: throw AssertionError("not JSON: $path")
    }

    private fun Rig.next(what: String): Reply =
        Reply(watchListener.rpcs.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no answer to $what"))

    private fun Rig.silent() {
        assertTrue("nothing else goes out, got ${watchListener.rpcs.poll(300, TimeUnit.MILLISECONDS)}", watchListener.rpcs.peek() == null)
    }

    private val wake get() = """{"msgId":"request_data","msgType":"4","deviceId":"$WATCH","data":{"request":["volume","audio_output","oneui_version"],"timeOut":"60000","watchState":"on"}}"""

    private fun wake(state: String, request: String = """["volume","audio_output","oneui_version"]""") =
        """{"msgId":"request_data","msgType":"4","deviceId":"$WATCH","data":{"request":$request,"timeOut":"60000","watchState":"$state"}}"""

    @Test
    fun theWatchWakingGetsTheVolumeAndIsPushedToWhileItIsOn() {
        val rig = connect(RecordingHost())
        rig.silent()

        rig.say(wake)
        val reply = rig.next("the watch waking")

        assertEquals(LegacyMessages.ROOT + "volume", reply.path)
        assertEquals(plugin.packageName, reply.request.packageName)
        assertEquals(WATCH, reply.request.targetNodeId)
        assertEquals(LegacyMessages.RESPONSE, reply.message.msgType)
        assertEquals("this phone is the device that answers", NODE, reply.message.deviceId)
        assertEquals("4", reply.message.data.str("volume"))
        assertEquals("25", reply.message.data.str("maxVolume"))
        assertEquals(APP, reply.message.data.str("appId"))
        rig.silent()
        assertEquals("The watch is on for 60000 ms and asks for volume, audio_output, oneui_version", rig.lines.last())

        // The phone's volume changed.
        rig.host.volume = rig.host.volume.copy(volume = 9)
        rig.control.pushVolume(rig.manager.connection!!)

        val pushed = rig.next("the volume change")
        assertEquals(LegacyMessages.NOTIFY, pushed.message.msgType)
        assertEquals("9", pushed.message.data.str("volume"))
        rig.silent()
    }

    @Test
    fun theSameStateAgainIsNotAnsweredAndTheWatchIsOnOnlyForAsLongAsItSaid() {
        val rig = connect(RecordingHost())
        rig.say(wake)
        rig.next("the watch waking")

        // The watch says it again every 59 s while its controller is up.
        now += 20_000
        rig.say(wake)
        rig.silent()
        rig.control.pushVolume(rig.manager.connection!!)
        rig.next("still on: the push goes out")

        // Then its 60 s ran out without a new word from it.
        now += 61_000
        rig.control.pushVolume(rig.manager.connection!!)
        rig.silent()
    }

    @Test
    fun aWatchThatWentOffIsAnsweredAndPushedNothing() {
        val rig = connect(RecordingHost())
        rig.say(wake)
        rig.next("the watch waking")

        rig.say(wake(state = "off", request = "[]"))
        rig.silent()
        rig.control.pushVolume(rig.manager.connection!!)
        rig.control.pushAudioOutputs(rig.manager.connection!!)
        rig.silent()

        // From off to the always-on display counts as waking too, and so does on from there.
        rig.say(wake(state = "aod", request = "[]"))
        rig.next("the always-on display")
        rig.say(wake(state = "on", request = "[]"))
        rig.next("on")
        // Staying on does not.
        rig.say(wake(state = "on", request = "[]"))
        rig.silent()
    }

    @Test
    fun nothingIsPushedThatTheWatchDidNotAskFor() {
        val rig = connect(RecordingHost())
        rig.say(wake(state = "on", request = """["audio_output"]"""))
        // Waking sends the volume once, whether asked for or not, as the stock plugin does.
        rig.next("the watch waking")

        rig.control.pushVolume(rig.manager.connection!!)
        rig.silent()

        rig.control.pushAudioOutputs(rig.manager.connection!!)
        val outputs = rig.next("the outputs the watch asked for")
        assertEquals(LegacyMessages.ROOT + "audio_output", outputs.path)
        assertEquals(1, outputs.message.data.arr("audioOutputs")!!.items.size)
        rig.silent()
    }

    @Test
    fun aVolumeRequestIsAnsweredWithAResponse() {
        val rig = connect(RecordingHost())

        rig.say("""{"msgId":"volume","msgType":"0","deviceId":"$WATCH","data":{"appId":""}}""")

        val reply = rig.next("the volume request")
        assertEquals(LegacyMessages.RESPONSE, reply.message.msgType)
        assertEquals("4", reply.message.data.str("volume"))
        rig.silent()
    }

    @Test
    fun aVolumeCommandRunsOnThePhoneAndTheNewVolumeFollows() {
        val rig = connect(RecordingHost())

        // The watch's RemoteDeviceModel sends the absolute value it shows.
        rig.say("""{"msgId":"control_volume","msgType":"1","deviceId":"$WATCH","data":{"appId":"","command":"0","value":"12"}}""")

        val reply = rig.next("the volume command")
        assertEquals(LegacyMessages.ROOT + "volume", reply.path)
        assertEquals(LegacyMessages.NOTIFY, reply.message.msgType)
        assertEquals("12", reply.message.data.str("volume"))
        assertEquals(listOf("volume 0 12"), rig.host.asked.toList())

        // The phone's volume broadcasts follow a command: that volume was just sent, also to a watch that is on.
        rig.say(wake)
        rig.next("the watch waking")
        rig.control.pushVolume(rig.manager.connection!!)
        rig.silent()

        rig.host.refuseVolume = true
        rig.say("""{"msgId":"control_volume","msgType":"1","deviceId":"$WATCH","data":{"appId":"","command":"3","value":""}}""")
        rig.silent()
        assertEquals("Volume command 3 0 from the watch: refused", rig.lines.last())
    }

    @Test
    fun theAudioOutputsAreSentOnRequestAndAfterAPick() {
        val rig = connect(RecordingHost())

        // What the watch sends once it found the capability node.
        rig.say("""{"msgId":"audio_output","msgType":"4","deviceId":"$WATCH","data":{"appId":""}}""")
        val list = rig.next("the audio output request")
        assertEquals(LegacyMessages.NOTIFY, list.message.msgType)
        assertEquals(listOf(2), list.message.data.arr("audioOutputs")!!.items.map { it.obj()!!.int("type") })
        assertTrue(rig.host.asked.isEmpty())

        // Picking one: its type and address, as numbers and strings.
        rig.say("""{"msgId":"audio_output","msgType":"1","deviceId":"$WATCH","data":{"appId":"","audioDeviceType":8,"audioDeviceAddress":"AA:BB:CC:DD:EE:FF"}}""")
        rig.next("the list after the pick")
        assertEquals(listOf("output 8 AA:BB:CC:DD:EE:FF"), rig.host.asked.toList())
        rig.silent()
    }

    @Test
    fun theOneUiVersionIsAnswered() {
        val rig = connect(RecordingHost())

        rig.say("""{"msgId":"oneui_version","msgType":"0","deviceId":"$WATCH","data":{"appId":""}}""")

        val reply = rig.next("the One UI version request")
        assertEquals(LegacyMessages.RESPONSE, reply.message.msgType)
        assertEquals("", reply.message.data.str("oneUIVersion"))
    }

    @Test
    fun theSessionsTrackStateAndQueueAreAnsweredForTheActiveAppAndNothingForAnother() {
        val rig = connect(RecordingHost())

        // What the watch sends four seconds after it found the node ("force get media meta and playback").
        rig.say("""{"msgId":"mediametadata","msgType":"0","deviceId":"$WATCH","data":{"appId":""}}""")
        val track = rig.next("the track")
        assertEquals(LegacyMessages.RESPONSE, track.message.msgType)
        assertEquals("Waited All Night", track.message.data.str("title"))
        assertEquals("Jamie xx", track.message.data.str("artist"))
        assertEquals("208334", track.message.data.str("duration"))

        rig.say("""{"msgId":"playbackstate","msgType":"0","deviceId":"$WATCH","data":{"appId":""}}""")
        val playback = rig.next("the playback state")
        assertEquals("2", playback.message.data.str("state"))
        assertEquals("33277", playback.message.data.str("position"))
        assertEquals("950", playback.message.data.str("actions"))

        rig.say("""{"msgId":"queue","msgType":"0","deviceId":"$WATCH","data":{"appId":"$APP"}}""")
        val queue = rig.next("the queue")
        assertEquals("1", queue.message.data.str("queueCount"))
        assertEquals("Waited All Night", queue.message.data.arr("queue")!!.items.single().obj()!!.str("title"))

        rig.say("""{"msgId":"media_app","msgType":"0","deviceId":"$WATCH","data":{"appId":"$APP"}}""")
        assertEquals("Resonus", rig.next("the app").message.data.str("appTitle"))

        rig.say("""{"msgId":"mediametadata","msgType":"0","deviceId":"$WATCH","data":{"appId":"org.example.other"}}""")
        rig.silent()
        assertEquals("No session of org.example.other: mediametadata is not answered", rig.lines.last())
    }

    @Test
    fun aPhoneWithoutASessionAnswersEmptyValues() {
        val rig = connect(RecordingHost().also { it.hasSession = false })

        rig.say("""{"msgId":"playbackstate","msgType":"0","deviceId":"$WATCH","data":{"appId":""}}""")

        val playback = rig.next("the playback state")
        assertEquals("0", playback.message.data.str("state"))
        assertEquals("", playback.message.data.str("appId"))
    }

    @Test
    fun resumePlaybackSendsTheKeyAndTheAnswerThatLetsTheWatchGoOn() {
        val rig = connect(RecordingHost())
        rig.say(wake)
        rig.next("the watch waking")

        // The watch's source picker, for the app it last controlled on the phone.
        rig.say("""{"msgId":"remote_control","msgType":"1","deviceId":"$WATCH","data":{"appId":"$APP","keyCode":"126","extra":""}}""")

        val answer = rig.next("the answer to the resume")
        assertEquals(LegacyMessages.ROOT + "app_response", answer.path)
        assertEquals(LegacyMessages.RESPONSE, answer.message.msgType)
        assertEquals(APP, answer.message.data.str("appId"))
        assertEquals("0", answer.message.data.str("response"))
        assertEquals("Media key 126 for $APP from the watch: sent", rig.lines.last())
        // The stock plugin's "no app answer" comes with the volume.
        val volume = rig.next("the volume after the resume")
        assertEquals(LegacyMessages.NOTIFY, volume.message.msgType)
        rig.silent()

        // An action bit instead of a key: 32 is next.
        rig.say("""{"msgId":"remote_action","msgType":"1","deviceId":"$WATCH","data":{"appId":"","action":"32","extra":""}}""")
        rig.silent()
        assertEquals(listOf("key $APP 126", "key active 87"), rig.host.asked.toList())
    }

    @Test
    fun aCustomActionRunsByItsId() {
        val rig = connect(RecordingHost())

        rig.say("""{"msgId":"custom_action","msgType":"1","deviceId":"$WATCH","data":{"appId":"$APP","index":"1","action":"expo.modules.audio.action.SKIP_NEXT"}}""")

        rig.silent()
        assertEquals(listOf("custom $APP 1 expo.modules.audio.action.SKIP_NEXT"), rig.host.asked.toList())
    }

    @Test
    fun anOffBridgeAnswersNothingAndRunsNothing() {
        val rig = connect(RecordingHost(), enabled = { false })

        rig.say(wake)
        rig.say("""{"msgId":"control_volume","msgType":"1","deviceId":"$WATCH","data":{"appId":"","command":"0","value":"12"}}""")
        rig.say(wake(state = "off"))
        rig.control.pushVolume(rig.manager.connection!!)
        rig.control.pushAudioOutputs(rig.manager.connection!!)
        rig.silent()
        assertTrue(rig.host.asked.isEmpty())
    }

    @Test
    fun otherRequestsGoToTheRestOfTheChain() {
        val rig = connect(RecordingHost())

        rig.watch.send(RootMessage(rpcRequest = Request(requestId = 7, path = "/w_media_control/volume", rawData = "{}".encodeToByteArray().toByteString(), sourceNodeId = WATCH)))
        rig.watch.send(RootMessage(rpcRequest = Request(requestId = 8, path = "/adaptive_media_bridging/rpc/watch_request", rawData = "{}".encodeToByteArray().toByteString(), sourceNodeId = WATCH)))
        rig.watch.send(RootMessage(rpcRequest = Request(requestId = 9, path = "/some/other/path", rawData = "{}".encodeToByteArray().toByteString(), sourceNodeId = WATCH)))

        rig.silent()
        assertEquals(listOf("/w_media_control/volume", "/adaptive_media_bridging/rpc/watch_request", "/some/other/path"), rig.rest.rpcs.toList())
    }

    @Test
    fun messagesTheStockPluginDropsAreDropped() {
        val rig = connect(RecordingHost())

        rig.say("""{"msgId":"volume","msgType":"3","deviceId":"$WATCH","data":{}}""") // an answer, not a request
        rig.say(LegacyMessages.ROOT + "request_data", """not json""")
        rig.say("""{"msgId":"volume","msgType":"0","data":{}}""") // no node
        rig.say("""{"msgId":"block_list","msgType":"0","deviceId":"$WATCH","data":{"version":"1"}}""") // not handled: the watch keeps its own list

        rig.silent()
        assertEquals(
            listOf(
                "Ignoring /w_apps_media_controller/request_data: not a media control message",
                "Ignoring /w_apps_media_controller/volume: not a media control message",
                "Ignoring block_list from the watch: not handled",
            ),
            rig.lines.toList(),
        )
    }

    @Test
    fun aFailingReadIsLoggedAndTheAnswerStillGoesOut() {
        val rig = connect(RecordingHost().also { it.failVolumeRead = true })

        rig.say("""{"msgId":"volume","msgType":"0","deviceId":"$WATCH","data":{"appId":""}}""")

        val reply = rig.next("the volume request")
        assertEquals(LegacyMessages.RESPONSE, reply.message.msgType)
        assertEquals("0", reply.message.data.str("volume"))
        assertEquals("Could not read the volume: java.lang.IllegalStateException: no audio service", rig.lines.last())
    }

    @Test
    fun afterADisconnectNothingIsPushed() {
        val rig = connect(RecordingHost())
        rig.say(wake)
        rig.next("the watch waking")
        val connection = rig.manager.connection!!

        rig.manager.disconnect(awaitMillis = 3_000)
        awaitState(rig.manager) { it == SessionState.Idle }
        rig.control.pushVolume(connection)

        rig.silent()
    }

    private companion object {
        const val NODE = "23e5c93d"
        const val WATCH = "73be8fe4"
        const val APP = "com.juananzzz.resonus"
    }

    @Test
    fun aVolumeThatDidNotChangeIsNotPushedTwice() {
        val rig = connect(RecordingHost())
        rig.say(wake)
        rig.next("the watch waking")

        // The phone announces one volume change more than once.
        rig.control.pushVolume(rig.manager.connection!!)
        rig.next("the first notify goes out")
        rig.control.pushVolume(rig.manager.connection!!)
        rig.silent()

        rig.host.volume = rig.host.volume.copy(volume = 11)
        rig.control.pushVolume(rig.manager.connection!!)
        rig.next("a changed volume goes out")
        rig.silent()
    }
}
