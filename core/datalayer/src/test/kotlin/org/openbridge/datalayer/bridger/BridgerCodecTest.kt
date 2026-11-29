// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.bridger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.transport.proto.DataBundle

/**
 * The golden strings are `SetDataItem.data` bodies from the stock capture of 2026-11-27
 * (captures/2026-11-27_stock-transfer/hci.log, decoded with tools/datalayer_trace.py): the S21's
 * `dynamic_ringer/enabled`, the watch's `bridge_mode` item, its `NotificationTimeTracker/android` item
 * and its `c_alarm/noti_map` item. They show a bool, an int, a long and a string as both ends write them.
 */
class BridgerCodecTest {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun encode(writer: DataBundleWriter): ByteArray = DataBundle.ADAPTER.encode(writer.build())

    @Test
    fun dataBundle_isByteIdenticalToTheStockBodies() {
        assertEquals("0a110a07656e61626c65641206080812024000", hex(encode(DataBundleWriter().putBoolean("enabled", false))))
        assertEquals("0a150a0b6272696467655f6d6f64651206080612023001", hex(encode(DataBundleWriter().putInt("bridge_mode", 1))))
        assertEquals(
            "0a200a166e6f74696669636174696f6e5f6672657175656e63791206080612023001" +
                "0a100a0174120b0805120728ab88d9e9a134",
            hex(encode(DataBundleWriter().putInt("notification_frequency", 1).putLong("t", 1_795_786_425_387L))),
        )
        assertEquals(
            "0a310a096e6f74695f64617461122408021220121e7b226e6f74695f6d6170223a7b223733626538666534223a747275657d7d",
            hex(encode(DataBundleWriter().putString("noti_data", """{"noti_map":{"73be8fe4":true}}"""))),
        )
    }

    @Test
    fun imagesAreReferredToByTheirIndexAmongTheAssets() {
        val app = BridgerImage(byteArrayOf(1))
        val small = BridgerImage(byteArrayOf(2))
        val large = BridgerImage(byteArrayOf(3))
        val base = BridgerContent(packageName = "org.example", id = 1, tag = null, key = "k", appName = "Example", whenMillis = 1L, postTimeMillis = 1L, groupKey = "g")

        val all = base.copy(appIcon = app, smallIcon = small, smallIconIsVector = true, largeIcon = large, appIconDominantColor = 0xff0033)
        val payload = DataBundle.ADAPTER.decode(BridgerPayloads.item(all, revision = 1L))
        assertEquals(0, DataBundles.assetRef(payload, "app_icon"))
        assertEquals(1, DataBundles.assetRef(payload, "icon"))
        assertEquals(2, DataBundles.assetRef(payload, "large_icon"))
        assertNull(DataBundles.assetRef(payload, "big_picture"))
        assertTrue(DataBundles.boolean(payload, "is_small_icon_vector_drawable"))
        assertEquals(0xff0033, DataBundles.int(payload, "appIconDominantColor"))
        assertEquals(listOf(app, small, large), BridgerPayloads.assets(all))

        // An image that is not there leaves no gap: the next one takes its index.
        val two = base.copy(smallIcon = small, largeIcon = large, appIconDominantColor = 0xff0033)
        val payloadTwo = DataBundle.ADAPTER.decode(BridgerPayloads.item(two, revision = 1L))
        assertNull(DataBundles.assetRef(payloadTwo, "app_icon"))
        assertEquals(0, DataBundles.assetRef(payloadTwo, "icon"))
        assertEquals(1, DataBundles.assetRef(payloadTwo, "large_icon"))
        assertEquals("no color without an app icon", 0, DataBundles.int(payloadTwo, "appIconDominantColor"))
        assertEquals(listOf(small, large), BridgerPayloads.assets(two))

        val big = base.copy(appIcon = app, bigPicture = large, style = BridgerStyle.BIG_PICTURE)
        val payloadBig = DataBundle.ADAPTER.decode(BridgerPayloads.item(big, revision = 1L))
        assertEquals(0, DataBundles.assetRef(payloadBig, "app_icon"))
        assertEquals(1, DataBundles.assetRef(payloadBig, "big_picture"))
        assertEquals(listOf(app, large), BridgerPayloads.assets(big))

        val none = DataBundle.ADAPTER.decode(BridgerPayloads.item(base, revision = 1L))
        assertNull(DataBundles.assetRef(none, "app_icon"))
        assertFalse(DataBundles.boolean(none, "is_small_icon_vector_drawable"))
    }

    @Test
    fun dataBundle_roundTripsEveryTypeTheWatchReads() {
        val bundle = DataBundleWriter()
            .putString("title_raw", "Hi\nthere ü")
            .putInt("color", -0x10000)
            .putLong("when", -5L)
            .putBoolean("show_when", true)
            .putFloat("progress", 0.5f)
            .putStringArray("inbox_lines", listOf("a", "b"))
            .putLongArray("vibrate", listOf(0L, 250L))
            .putByteArray("blob", okio.ByteString.of(1, 2, 3))
            .putAssetRef("icon", 2)
            .putDataBundle("inner", DataBundleWriter().putString("k", "v").build())
            .putDataBundleArrayList("actions", listOf(DataBundleWriter().putString("title_html", "Reply").build()))
            .putDataBundleArrayList("wearable_actions", emptyList())
            .build()
        val decoded = DataBundle.ADAPTER.decode(DataBundle.ADAPTER.encode(bundle))
        assertEquals("Hi\nthere ü", DataBundles.string(decoded, "title_raw"))
        assertEquals(-0x10000, DataBundles.int(decoded, "color"))
        assertEquals(-5L, DataBundles.long(decoded, "when"))
        assertTrue(DataBundles.boolean(decoded, "show_when"))
        assertEquals(0.5f, DataBundles.field(decoded, "progress")!!.typedValue!!.value_!!.valueFloat)
        assertEquals(listOf("a", "b"), DataBundles.stringArray(decoded, "inbox_lines"))
        assertEquals(listOf(0L, 250L), DataBundles.longArray(decoded, "vibrate"))
        assertEquals(okio.ByteString.of(1, 2, 3), DataBundles.field(decoded, "blob")!!.typedValue!!.value_!!.valueByteArray)
        assertEquals(2L, DataBundles.field(decoded, "icon")!!.typedValue!!.value_!!.valueAssetIndex)
        assertEquals("v", DataBundles.string(DataBundles.dataBundle(decoded, "inner")!!, "k"))
        assertEquals("Reply", DataBundles.string(DataBundles.dataBundleArrayList(decoded, "actions")!!.single(), "title_html"))
        assertEquals(emptyList<DataBundle>(), DataBundles.dataBundleArrayList(decoded, "wearable_actions"))
        assertNull(DataBundles.string(decoded, "absent"))
        assertEquals(7L, DataBundles.long(decoded, "absent", 7L))
    }

    @Test
    fun aNullValueAddsNoField() {
        val bundle = DataBundleWriter().putString("a", null).putInt("b", null).putBoolean("c", null).build()
        assertTrue(bundle.field_.isEmpty())
    }

    @Test
    fun itemPath_isTheStockFormat() {
        assertEquals(
            "/bridger/stream_item:23e5c93d:org.example:7:null_tag:0~7Corg.example~7C7~7Cnull~7C10123",
            BridgerPaths.item("23e5c93d", "org.example", 7, null, "0|org.example|7|null|10123"),
        )
        assertEquals(
            "wear://23e5c93d/bridger/stream_item:23e5c93d:org.example:8:tag:key",
            BridgerPaths.uri("23e5c93d", "org.example", 8, "tag", "key"),
        )
    }

    @Test
    fun pathEncoding_keepsNoColonAndDecodesBack() {
        // Android Uri.encode leaves letters, digits and _-!.~'()*; then '%' becomes '~'.
        assertEquals("a~20b~2Fc~7Ed~25e~3Af", BridgerPaths.encode("a b/c~d%e:f"))
        for (text in listOf("a b/c~d%e:f", "ü 😀", "0|org.example|7|null|10123", "a:b:c", "", "50%")) {
            assertEquals(text, BridgerPaths.decode(BridgerPaths.encode(text)))
            val ref = BridgerPaths.parse(BridgerPaths.item("n", "p", 1, text, "$text k"))!!
            assertEquals(text, ref.tag)
            assertEquals("$text k", ref.key)
            assertEquals("n", ref.creatorNodeId)
            assertEquals("p", ref.packageName)
            assertEquals(1, ref.id)
        }
        val bare = BridgerPaths.parse("/bridger/stream_item:n:p:3:null_tag")!!
        assertNull(bare.tag)
        assertNull(bare.key)
        assertNull(BridgerPaths.parse("/bridger/stream_item:n:p"))
        assertNull(BridgerPaths.parse("/bridger/stream_item:n:p:x:null_tag"))
        assertNull(BridgerPaths.parse("/bridge_mode/bridge_mode/p"))
        assertEquals(
            "/bridger/stream_item:n:p:3:null_tag",
            BridgerPaths.pathOfUri("wear://n/bridger/stream_item:n:p:3:null_tag"),
        )
        assertNull(BridgerPaths.pathOfUri("wear://n/bridge_mode/x"))
        assertNull(BridgerPaths.pathOfUri("/bridger/stream_item:n:p:3:t"))
        // The form the Galaxy Watch6 Classic writes its records in (session of 2026-11-29 01:45): the path
        // came back percent-encoded, every colon as %3A, with the phone's own ~7C escapes untouched.
        assertEquals(
            "/bridger/stream_item:23e5c93d:app.seamlessupdate.client:4:null_tag:0~7Capp.seamlessupdate.client~7C4~7Cnull~7C10083",
            BridgerPaths.pathOfUri(
                "wear://23e5c93d/bridger/stream_item%3A23e5c93d%3Aapp.seamlessupdate.client%3A4%3Anull_tag%3A" +
                    "0~7Capp.seamlessupdate.client~7C4~7Cnull~7C10083",
            ),
        )
        assertEquals("/bridger/stream_item:n:p:3:caf\u00e9", BridgerPaths.pathOfUri("wear://n/bridger/stream_item%3An%3Ap%3A3:caf%C3%A9"))
        assertEquals("50:", BridgerPaths.percentDecode("50%3A"))
        assertEquals("50%3", BridgerPaths.percentDecode("50%3")) // not a complete escape: kept
    }

    @Test
    fun itemPayload_hasTheKeysTheWatchReads() {
        val content = BridgerContent(
            packageName = "org.example",
            id = 7,
            tag = null,
            key = "0|org.example|7|null|10123",
            appName = "Example",
            title = BridgerText.plain("Hi\nthere"),
            text = BridgerText.plain("Body <b>"),
            subText = BridgerText.styled("<i>sub</i>"),
            whenMillis = 5L,
            postTimeMillis = 10L,
            userId = 0,
            flags = 8,
            priority = 1,
            category = "msg",
            color = -0x10000,
            groupKey = "0|org.example|g|null|10123",
            group = "g",
            isGroupSummary = true,
            onlyAlertOnce = true,
            vibrate = true,
            sound = true,
            contentIntentId = "content",
            actions = listOf(
                BridgerAction(
                    title = BridgerText.plain("Reply"),
                    intentId = "a0",
                    remoteInputs = listOf(BridgerRemoteInput("reply", BridgerText.plain("Say it"), true, listOf("Yes", "No"))),
                    allowGeneratedReplies = true,
                ),
            ),
        )
        val b = DataBundle.ADAPTER.decode(BridgerPayloads.item(content, revision = 10L))

        assertEquals(5L, DataBundles.long(b, "when"))
        assertEquals(10L, DataBundles.long(b, "post_time_millis"))
        assertTrue(DataBundles.boolean(b, "show_when"))
        assertEquals("Example", DataBundles.string(b, "app_name"))
        assertEquals("0|org.example|g|null|10123", DataBundles.string(b, "group_key"))
        assertTrue(DataBundles.boolean(b, "is_group_summary"))
        assertEquals(-0x10000, DataBundles.int(b, "color"))
        assertTrue(DataBundles.boolean(b, "has_content_intent"))
        assertEquals("content", DataBundles.string(b, "content_intent_id"))
        assertEquals(8, DataBundles.int(b, "notification_flags"))
        assertEquals(1, DataBundles.int(b, "priority"))
        assertEquals("msg", DataBundles.string(b, "category"))
        assertEquals("g", DataBundles.string(b, "group"))
        assertTrue(DataBundles.boolean(b, "only_alert_once"))
        assertTrue(DataBundles.boolean(b, "has_sound"))
        assertEquals(2, DataBundles.int(b, "defaults"))
        assertEquals(listOf(0L, 250L), DataBundles.longArray(b, "vibrate"))
        assertEquals(10L, DataBundles.long(b, "revision"))
        assertEquals(1, DataBundles.int(b, "notification_style"))
        assertFalse(DataBundles.boolean(b, "is_emergency"))
        assertFalse(DataBundles.boolean(b, "is_work_profile"))

        assertEquals("Hi<br>there", DataBundles.string(b, "title_html"))
        assertEquals("Hi\nthere", DataBundles.string(b, "title_raw"))
        assertEquals("Body <b>", DataBundles.string(b, "text_html"))
        assertEquals("Body <b>", DataBundles.string(b, "text_raw"))
        // Styled text has no raw form: the watch renders the HTML.
        assertEquals("<i>sub</i>", DataBundles.string(b, "sub_text_html"))
        assertNull(DataBundles.string(b, "sub_text_raw"))

        val action = DataBundles.dataBundleArrayList(b, "actions")!!.single()
        assertEquals("Reply", DataBundles.string(action, "title_html"))
        assertEquals("a0", DataBundles.string(action, "intent_id"))
        assertTrue(DataBundles.boolean(action, "allow_generated_replies"))
        assertFalse(DataBundles.boolean(action, "remote_content_intent"))
        val input = DataBundles.dataBundleArrayList(action, "remote_inputs")!!.single()
        assertEquals("reply", DataBundles.string(input, "return_key"))
        assertTrue(DataBundles.boolean(input, "allowFreeFormInput"))
        assertEquals(listOf("Yes", "No"), DataBundles.stringArray(input, "choices_html"))
        assertEquals("Say it", DataBundles.string(input, "label_html"))
        assertEquals(emptyList<DataBundle>(), DataBundles.dataBundleArrayList(b, "wearable_actions"))
    }

    @Test
    fun aSilentNotificationCarriesNoVibrationKeys() {
        val content = BridgerContent(packageName = "p", id = 1, tag = null, key = "k", appName = "P", whenMillis = 1L, postTimeMillis = 1L, groupKey = "g")
        val b = DataBundle.ADAPTER.decode(BridgerPayloads.item(content, revision = 1L))
        assertFalse(DataBundles.keys(b).contains("vibrate"))
        assertFalse(DataBundles.keys(b).contains("defaults"))
        assertFalse(DataBundles.keys(b).contains("has_sound"))
        assertFalse(DataBundles.keys(b).contains("content_intent_id"))
        assertEquals(listOf(0L, 250L), DataBundles.longArray(DataBundle.ADAPTER.decode(BridgerPayloads.item(content.copy(sound = true), 1L)), "vibrate"))
    }

    @Test
    fun conversationAndProgressStylesWriteTheirKeys() {
        val base = BridgerContent(packageName = "p", id = 1, tag = null, key = "k", appName = "P", whenMillis = 1L, postTimeMillis = 1L, groupKey = "g")
        val chat = DataBundle.ADAPTER.decode(
            BridgerPayloads.item(
                base.copy(
                    style = BridgerStyle.MESSAGING,
                    conversationTitle = BridgerText.plain("Team"),
                    displayName = BridgerText.plain("Me"),
                    isGroupConversation = true,
                    messages = listOf(BridgerMessage(BridgerText.plain("Ann"), "ann", BridgerText.plain("hello"), 99L)),
                ),
                1L,
            ),
        )
        assertEquals(9, DataBundles.int(chat, "notification_style"))
        assertEquals("Team", DataBundles.string(chat, "conversation_title_raw"))
        assertTrue(DataBundles.boolean(chat, "is_group_conversation"))
        val message = DataBundles.dataBundleArrayList(chat, "messages")!!.single()
        assertEquals("Ann", DataBundles.string(message, "message_sender_raw"))
        assertEquals("ann", DataBundles.string(message, "message_sender_key"))
        assertEquals("hello", DataBundles.string(message, "message_text_raw"))
        assertEquals(99L, DataBundles.long(message, "message_timestamp"))

        val progress = DataBundle.ADAPTER.decode(
            BridgerPayloads.item(base.copy(style = BridgerStyle.PROGRESS, progress = 20, progressMax = 100, vibrationPattern = emptyList()), 1L),
        )
        assertEquals(10, DataBundles.int(progress, "notification_style"))
        assertEquals(20, DataBundles.int(progress, "progress_int"))
        assertEquals(100, DataBundles.int(progress, "progress_max"))
        assertEquals(20f, DataBundles.field(progress, "progress")!!.typedValue!!.value_!!.valueFloat!!, 0.001f)
    }

    @Test
    fun actionRpc_readsWhatTheWatchSendsAndAnswers() {
        val path = BridgerPaths.item("n", "org.example", 7, null, "k")
        // The body as WatchBridgerHandler builds it on the watch.
        val body = DataBundleWriter()
            .putString("rpc_command", "bridged_action")
            .putString("remote_stream_item_id", path)
            .putInt("action_index", 0)
            .putBoolean("is_wearable_action", false)
            .putString("intent_id", "a0")
            .putString("com.google.android.clockwork.actions.RpcWithCallback.invocation_id", "1f")
            .putDataBundle(
                "remote_input_results",
                DataBundleWriter().putDataBundle("reply", DataBundleWriter().putString("string_result", "ok").build()).build(),
            )
            .build()
            .let { DataBundle.ADAPTER.encode(it) }

        val request = BridgerPayloads.parseAction(body)!!
        assertEquals(path, request.path)
        assertEquals("org.example", request.ref!!.packageName)
        assertEquals(7, request.ref!!.id)
        assertEquals("k", request.ref!!.key)
        assertEquals("a0", request.intentId)
        assertEquals(0, request.actionIndex)
        assertFalse(request.isWearableAction)
        assertEquals(mapOf("reply" to "ok"), request.remoteInputResults)
        assertEquals("1f", request.invocationId)

        val result = DataBundle.ADAPTER.decode(BridgerPayloads.actionResult(request, successful = true))
        assertEquals("1f", DataBundles.string(result, "com.google.android.clockwork.actions.RpcWithCallback.invocation_id"))
        val inner = DataBundles.dataBundle(result, "com.google.android.clockwork.actions.RpcWithCallback.result")!!
        assertTrue(DataBundles.boolean(inner, "com.google.android.clockwork.actions.RpcWithCallback.successful"))
        assertEquals(1, DataBundles.int(inner, "com.google.android.clockwork.actions.RpcWithCallback.message_id"))

        val other = DataBundleWriter().putString("rpc_command", "something_else").build().let { DataBundle.ADAPTER.encode(it) }
        assertNull(BridgerPayloads.parseAction(other))
        assertNull(BridgerPayloads.parseAction(byteArrayOf(0xff.toByte())))
    }
}
