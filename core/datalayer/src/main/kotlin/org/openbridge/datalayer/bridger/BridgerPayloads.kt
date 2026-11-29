// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.bridger

import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.openbridge.transport.proto.DataBundle

/**
 * The `DataBundle` payloads of Google's notification bridge ("bridger"): the item of one notification
 * (phone to watch) and the RPC of an action (watch to phone) with its result.
 *
 * Keys and types follow the Watch6 plugin SDK (`zzewl`, `C0333Pr`, `C0333Pr`, `C0500Xq`, 2026-11-29) on
 * the sending side and the watch's WearServices (`WatchBridgedItemsController`,
 * `DataMapToStreamItemConverter`, `WatchBridgerHandler`) on the receiving side. Where the two versions
 * read or write different keys for one thing (inbox lines, progress, vibration), both are written.
 */
public object BridgerPayloads {
    /** Action RPC: `rpc_command`. */
    public const val COMMAND: String = "bridged_action"

    private const val INVOCATION_ID = "com.google.android.clockwork.actions.RpcWithCallback.invocation_id"
    private const val RESULT = "com.google.android.clockwork.actions.RpcWithCallback.result"
    private const val SUCCESSFUL = "com.google.android.clockwork.actions.RpcWithCallback.successful"
    private const val MESSAGE_ID = "com.google.android.clockwork.actions.RpcWithCallback.message_id"

    /** `Notification.defaults` bit for "vibrate", the only one the plugin writes. */
    private const val DEFAULT_VIBRATE = 2

    /**
     * The payload of [content]. [revision] rises when the notification changes (the plugin passes a
     * number of its own; the post time does the job). An image of [content] is not in the bytes: the
     * payload refers to it by its index among [assets].
     */
    public fun item(content: BridgerContent, revision: Long): ByteArray = buildItem(content, revision).encode()

    /**
     * The images of [content] that go with the payload as the item's assets, in the order the payload
     * refers to them. The payload names an image by its index here (`ASSET_INDEX`), and the watch looks
     * the asset up under that index written as a decimal string (`DataMapToStreamItemConverter`, and
     * Play services itself in `dclq`). The stock phone writes the four keys in this order.
     */
    public fun assets(content: BridgerContent): List<BridgerImage> =
        listOfNotNull(content.appIcon, content.smallIcon, content.largeIcon, content.bigPicture)

    /** An action tapped on the watch, for the item [path]. [remoteInputResults] maps each result key to the text typed on the watch. */
    public class ActionRequest(
        public val path: String,
        public val ref: BridgerPaths.Ref?,
        public val intentId: String?,
        public val actionIndex: Int,
        public val isWearableAction: Boolean,
        public val remoteInputResults: Map<String, String>,
        public val invocationId: String?,
    )

    /** The body of a `/bridger/rpc` message, or null if it is not a bridged action. */
    public fun parseAction(data: ByteArray): ActionRequest? {
        val bundle = runCatching { DataBundle.ADAPTER.decode(data) }.getOrNull() ?: return null
        if (DataBundles.string(bundle, "rpc_command") != COMMAND) return null
        val path = DataBundles.string(bundle, "remote_stream_item_id")
        val results = LinkedHashMap<String, String>()
        DataBundles.dataBundle(bundle, "remote_input_results")?.let { inputs ->
            for ((resultKey, inner) in DataBundles.entriesOf(inputs)) {
                val text = DataBundles.string(inner, "string_result") ?: DataBundles.string(inner, "char_sequence_html")
                if (text != null) results[resultKey] = text
            }
        }
        return ActionRequest(
            path = path ?: "",
            ref = path?.let(BridgerPaths::parse),
            intentId = DataBundles.string(bundle, "intent_id"),
            actionIndex = DataBundles.int(bundle, "action_index"),
            isWearableAction = DataBundles.boolean(bundle, "is_wearable_action"),
            remoteInputResults = results,
            invocationId = DataBundles.string(bundle, INVOCATION_ID),
        )
    }

    /** The `/bridger/result` body that answers [request] with [successful]. */
    public fun actionResult(request: ActionRequest, successful: Boolean): ByteArray = DataBundleWriter()
        .putString(INVOCATION_ID, request.invocationId)
        .putDataBundle(RESULT, DataBundleWriter().putBoolean(SUCCESSFUL, successful).putInt(MESSAGE_ID, 1).build())
        .build()
        .encode()

    private fun DataBundle.encode(): ByteArray = DataBundle.ADAPTER.encode(this)

    private fun buildItem(c: BridgerContent, revision: Long): DataBundle {
        val w = DataBundleWriter()
            .putLong("when", c.whenMillis)
            .putLong("post_time_millis", c.postTimeMillis)
            .putBoolean("show_when", true)
            .putString("app_name", c.appName)
            .putString("group_key", c.groupKey)
            .putBoolean("is_group_summary", c.isGroupSummary)
            .putInt("color", c.color)
            .putBoolean("has_content_intent", c.contentIntentId != null)
            .putInt("notification_flags", c.flags)
            .putInt("user_id", c.userId)
            .putString("group", c.group)
            .putBoolean("only_alert_once", c.onlyAlertOnce)
            .putBoolean("is_work_profile", c.isWorkProfile)
            .putBoolean("is_emergency", false)
            .putBoolean("is_small_icon_vector_drawable", c.smallIconIsVector)
            .putLong("revision", revision)
            .text("title", c.title)
            .text("sub_text", c.subText)
        if (c.vibrate) w.putInt("defaults", DEFAULT_VIBRATE)
        w.putString("content_intent_id", c.contentIntentId)
            .putDataBundleArrayList("actions", c.actions.map(::action))
            .putDataBundleArrayList("wearable_actions", c.wearableActions.map(::action))
        // The images, each as the index of its asset. The order is the one of [assets].
        var index = 0
        for ((name, image) in listOf("app_icon" to c.appIcon, "icon" to c.smallIcon, "large_icon" to c.largeIcon)) {
            if (image != null) w.putAssetRef(name, index++)
        }
        w.putInt("group_alert_behavior", c.groupAlertBehavior)
            .putString("category", c.category)
            .putInt("notification_style", c.style.wire)
        when (c.style) {
            BridgerStyle.STANDARD, BridgerStyle.CUSTOM -> w.text("text", c.text)
            BridgerStyle.BIG_TEXT -> w.text("text", c.text).text("big_text", c.bigText).text("big_title", c.bigTitle)
            BridgerStyle.BIG_PICTURE -> w.text("text", c.text).text("big_title", c.bigTitle).text("summary", c.summary)
                .putAssetRef("big_picture", c.bigPicture?.let { index })
            BridgerStyle.INBOX -> w.text("text", c.text)
                .putString("big_text_html", c.inboxLines.joinToString("<br><br>") { it.html })
                .putString("big_text_raw", c.inboxLines.joinToString("\n\n") { it.raw ?: it.html })
                .text("big_title", c.bigTitle)
                .putStringArray("inbox_lines", c.inboxLines.map { it.html })
            BridgerStyle.MESSAGING -> w.text("conversation_title", c.conversationTitle)
                .text("display_name", c.displayName)
                .putString("device_user_key", c.deviceUserKey)
                .putBoolean("is_group_conversation", c.isGroupConversation)
                .putDataBundleArrayList(
                    "messages",
                    c.messages.map { m ->
                        DataBundleWriter()
                            .text("message_sender", m.sender)
                            .putString("message_sender_key", m.senderKey)
                            .text("message_text", m.text)
                            .putLong("message_timestamp", m.timestampMillis)
                            .build()
                    },
                )
            BridgerStyle.PROGRESS -> w.text("text", c.text)
                .putInt("progress_int", c.progress)
                .putInt("progress_max", c.progressMax)
                .putBoolean("is_progress_indeterminate", c.progressIndeterminate)
                .putBoolean("is_styled_by_progress", false)
                .putFloat("progress", c.progress?.toFloat())
                .putBoolean("progressIndeterminate", c.progressIndeterminate)
        }
        // Keys the watch reads that the plugin of the S21 capture did not write yet.
        w.putInt("priority", c.priority)
            .putBoolean("uses_chronometer", c.usesChronometer)
            .putBoolean("chronometer_count_down", c.chronometerCountDown)
        if (c.sound) w.putBoolean("has_sound", true)
        if (c.vibrate || c.sound) w.putLongArray("vibrate", c.vibrationPattern.ifEmpty { DEFAULT_VIBRATION })
        // Read by the watch (`getInt("appIconDominantColor", 0)`), not written by the plugin of the S21.
        if (c.appIcon != null && c.appIconDominantColor != 0) w.putInt("appIconDominantColor", c.appIconDominantColor)
        return w.build()
    }

    /** The map of one action (plugin SDK `C0333Pr.a`). */
    private fun action(a: BridgerAction): DataBundle = DataBundleWriter()
        .putString("title_html", a.title?.html)
        .putString("intent_id", a.intentId)
        .putBoolean("allow_generated_replies", a.allowGeneratedReplies)
        .putDataBundleArrayList(
            "remote_inputs",
            a.remoteInputs.map { ri ->
                DataBundleWriter()
                    .putString("return_key", ri.resultKey)
                    .putBoolean("allowFreeFormInput", ri.allowFreeForm)
                    .putStringArray("choices_html", ri.choices.takeIf { it.isNotEmpty() })
                    .putString("label_html", ri.label?.html)
                    .build()
            },
        )
        .putBoolean("action_inline", a.inline)
        .putBoolean("action_launches_activity", a.launchesActivity)
        .putBoolean("remote_content_intent", false)
        .build()

    /** `ChannelConstants.DEFAULT_VIBRATION_PATTERN` scaled down for a watch: one 250 ms pulse. */
    private val DEFAULT_VIBRATION: List<Long> = listOf(0L, 250L)

    /** Puts `<prefix>_html`, and `<prefix>_raw` when the text is plain. */
    private fun DataBundleWriter.text(prefix: String, value: BridgerText?): DataBundleWriter {
        if (value == null) return this
        putString("${prefix}_html", value.html)
        return putString("${prefix}_raw", value.raw)
    }
}
