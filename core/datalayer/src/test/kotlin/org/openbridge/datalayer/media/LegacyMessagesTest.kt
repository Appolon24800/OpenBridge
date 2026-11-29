// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.openbridge.datalayer.json.Jsons.int
import org.openbridge.datalayer.json.Jsons.str

/** The JSON of the legacy media control against what the stock plugin's builders write (`SMediaMessageHead`, `SMediaVolumeData`, ...). */
class LegacyMessagesTest {
    private val app = LegacyApp("com.juananzzz.resonus", "Resonus", "1.9.4", "iVBORw0K")

    private fun text(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8)

    /** The `data` of an encoded message, as text. */
    private fun data(msgId: String, body: () -> ByteArray): String =
        text(body()).substringAfter("\"data\":").dropLast(1)

    @Test
    fun aVolumeIsWrittenAsTheStockPluginWritesIt() {
        val volume = LegacyVolume(volume = 4, maxVolume = 25, warningVolume = 16, headsetConnected = true, app = app)

        assertEquals(
            """{"msgId":"volume","msgType":"3","result":"0","reason":"0","deviceId":"23e5c93d",""" +
                """"data":{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","playbackType":"1","volume":"4",""" +
                """"headsetConnected":"1","btOutput":"0","maxVolume":"25","warningVolume":"16","dndModeOn":"0","muteAllSoundsOn":"0"}}""",
            text(LegacyMessages.encode("volume", "3", "23e5c93d", LegacyMessages.volume(volume))),
        )
    }

    @Test
    fun aVolumeWithoutASessionNamesNoApp() {
        assertEquals(
            """{"playbackType":"1","volume":"4","headsetConnected":"0","btOutput":"1","maxVolume":"25","warningVolume":"0","dndModeOn":"1","muteAllSoundsOn":"0"}""",
            data("volume") { LegacyMessages.encode("volume", "4", "23e5c93d", LegacyMessages.volume(LegacyVolume(4, 25, btOutput = true, dndModeOn = true))) },
        )
    }

    @Test
    fun aMissingPlaybackStateIsTheEmptyOneOfTheStockPlugin() {
        // What `new PlaybackState.Builder().build()` gives: none, at 0, speed 1, no queue item, no actions.
        assertEquals(
            """{"appId":"","appTitle":"","appVersion":"","queueItemId":"-1","state":"0","position":"0","actions":"0","speed":"1.0",""" +
                """"reserveSlotPrev":"0","reserveSlotNext":"0","customActions":[]}""",
            data("playbackstate") { LegacyMessages.encode("playbackstate", "3", "23e5c93d", LegacyMessages.playback(null)) },
        )
    }

    @Test
    fun aPlaybackStateCarriesItsCustomActionsWithAnIconField() {
        val playback = LegacyPlayback(
            app = app,
            state = 3,
            positionMillis = 33277,
            actions = 950,
            speed = 1f,
            queueItemId = 12,
            customActions = listOf(LegacyCustomAction(0, "Skip Next", "expo.modules.audio.action.SKIP_NEXT", showOnWear = "1")),
        )

        // The watch drops a custom action whose `icon` is missing (V0.b: Base64.decode of null throws), so it is there, empty.
        assertEquals(
            """{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","queueItemId":"12","state":"3","position":"33277",""" +
                """"actions":"950","speed":"1.0","reserveSlotPrev":"0","reserveSlotNext":"0","customActions":[""" +
                """{"index":"0","name":"Skip Next","action":"expo.modules.audio.action.SKIP_NEXT","showOnWear":"1","iconId":"0","icon":""}]}""",
            data("playbackstate") { LegacyMessages.encode("playbackstate", "4", "23e5c93d", LegacyMessages.playback(playback)) },
        )
    }

    @Test
    fun aTrackAndAQueueNameTheirAppAndItems() {
        val track = LegacyTrack(app, mediaId = "m1", title = "Waited All Night", artist = "Jamie xx", durationMillis = 208334)
        assertEquals(
            """{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","mediaId":"m1","title":"Waited All Night",""" +
                """"artist":"Jamie xx","album":"","duration":"208334","albumArt":""}""",
            data("mediametadata") { LegacyMessages.encode("mediametadata", "3", "23e5c93d", LegacyMessages.track(track)) },
        )

        val queue = LegacyQueue(app, items = listOf(LegacyQueueItem(12, "m1", "Waited All Night"), LegacyQueueItem(13, "m2", "Loud Places", subtitle = "Jamie xx")))
        assertEquals(
            """{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","queueTitle":"","queueCount":"2","queue":[""" +
                """{"queueItemId":"12","mediaId":"m1","title":"Waited All Night","subtitle":"","description":"","mediaUri":""},""" +
                """{"queueItemId":"13","mediaId":"m2","title":"Loud Places","subtitle":"Jamie xx","description":"","mediaUri":""}]}""",
            data("queue") { LegacyMessages.encode("queue", "3", "23e5c93d", LegacyMessages.queue(queue)) },
        )
    }

    @Test
    fun anAppIsNamedWithItsIcon() {
        assertEquals(
            """{"appId":"com.juananzzz.resonus","appTitle":"Resonus","appVersion":"1.9.4","appIcon":"iVBORw0K"}""",
            data("media_app") { LegacyMessages.encode("media_app", "3", "23e5c93d", LegacyMessages.app(app)) },
        )
        assertEquals("""{}""", data("media_app") { LegacyMessages.encode("media_app", "3", "23e5c93d", LegacyMessages.app(null)) })
    }

    @Test
    fun audioOutputsAreNumbersAndBooleansAsTheStockPluginPutsThem() {
        val outputs = listOf(
            LegacyAudioOutput(id = 2, type = 2, productName = "Pixel 10a Speaker", isActive = true),
            LegacyAudioOutput(id = 9, type = 8, address = "AA:BB:CC:DD:EE:FF", productName = "Pixel Buds", isActive = false),
        )

        assertEquals(
            """{"audioOutputs":[{"id":2,"type":2,"address":"","isActive":true,"productName":"Pixel 10a Speaker",""" +
                """"isAudioOutputConnected":true,"bluetoothDeviceBatteryLevel":-1},""" +
                """{"id":9,"type":8,"address":"AA:BB:CC:DD:EE:FF","isActive":false,"productName":"Pixel Buds",""" +
                """"isAudioOutputConnected":true,"bluetoothDeviceBatteryLevel":-1}]}""",
            data("audio_output") { LegacyMessages.encode("audio_output", "4", "23e5c93d", LegacyMessages.audioOutputs(outputs)) },
        )
    }

    @Test
    fun theAnswerToAResumeIsTheOneTheStockPluginSendsForOtherPlayers() {
        assertEquals(
            """{"appId":"com.juananzzz.resonus","response":"0"}""",
            data("app_response") { LegacyMessages.encode("app_response", "3", "23e5c93d", LegacyMessages.appResponse("com.juananzzz.resonus")) },
        )
        assertEquals("""{"oneUIVersion":""}""", data("oneui_version") { LegacyMessages.encode("oneui_version", "3", "23e5c93d", LegacyMessages.oneUiVersion("")) })
    }

    @Test
    fun aMessageIsReadWithItsHeaderAndData() {
        // The watch's own request, as its SendMessageHeader writes it.
        val message = LegacyMessages.decode(
            """{"msgId":"control_volume","msgType":"1","deviceId":"73be8fe4","data":{"appId":"","command":"0","value":"12"}}""".toByteArray(),
        )!!

        assertEquals("control_volume", message.msgId)
        assertEquals("1", message.msgType)
        assertEquals("73be8fe4", message.deviceId)
        assertNull(message.result)
        assertEquals("0", message.data.str("command"))
        assertEquals(12, message.data.int("value"))
    }

    @Test
    fun aMessageWithoutItsIdTypeOrNodeIsDropped() {
        assertNull(LegacyMessages.decode("""{"msgType":"1","deviceId":"73be8fe4","data":{}}""".toByteArray()))
        assertNull(LegacyMessages.decode("""{"msgId":"volume","deviceId":"73be8fe4","data":{}}""".toByteArray()))
        assertNull(LegacyMessages.decode("""{"msgId":"volume","msgType":"0","data":{}}""".toByteArray()))
        assertNull(LegacyMessages.decode("""not json""".toByteArray()))
        assertNull(LegacyMessages.decode(ByteArray(0)))
    }

    @Test
    fun aMessageMayComeWithoutData() {
        val message = LegacyMessages.decode("""{"msgId":"volume","msgType":"0","deviceId":"73be8fe4"}""".toByteArray())!!

        assertEquals(0, message.data.members.size)
    }
}
