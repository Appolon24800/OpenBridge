// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.bridger

/**
 * One text of a bridged notification, in the two forms the stock phone sends: `title_html` with the
 * styled form, and `title_raw` with the plain text. The watch shows `raw` when it is there, and renders
 * `html` otherwise (plugin SDK `AbstractC1724uH.s`, watch `NotificationTextUtils.maybeExtractHtml`).
 */
public class BridgerText(public val html: String, public val raw: String?) {
    public companion object {
        /** A text without spans: the watch shows it as it is. The html form breaks lines with `<br>`. */
        public fun plain(text: CharSequence): BridgerText = BridgerText(text.lines().joinToString("<br>"), text.toString())

        /** A styled text, converted with `Html.toHtml` by the caller. */
        public fun styled(html: String): BridgerText = BridgerText(html, null)
    }
}

/** The notification styles the wire format knows. [wire] is the `notification_style` value. */
public enum class BridgerStyle(public val wire: Int) {
    BIG_PICTURE(2),
    STANDARD(1),
    BIG_TEXT(3),
    CUSTOM(5),
    INBOX(7),
    MESSAGING(9),
    PROGRESS(10),
}

/** One reply field of an action (`RemoteInput` on the phone). */
public class BridgerRemoteInput(
    public val resultKey: String,
    public val label: BridgerText?,
    public val allowFreeForm: Boolean,
    public val choices: List<String> = emptyList(),
)

/** One action of a bridged notification. [intentId] is what the watch sends back when it is tapped. */
public class BridgerAction(
    public val title: BridgerText?,
    public val intentId: String?,
    public val remoteInputs: List<BridgerRemoteInput> = emptyList(),
    public val allowGeneratedReplies: Boolean = false,
    public val inline: Boolean = false,
    public val launchesActivity: Boolean = false,
)

/** One message of a conversation. */
public class BridgerMessage(
    public val sender: BridgerText?,
    public val senderKey: String?,
    public val text: BridgerText?,
    public val timestampMillis: Long,
)

/**
 * An image of a notification as the watch shows it: the bytes of a small lossless picture (OpenBridge
 * sends PNG, the stock plugin lossless WebP). It travels as an asset of the notification's data item,
 * and the payload refers to it by its index among the item's assets.
 */
public class BridgerImage(public val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is BridgerImage && other.bytes.contentEquals(bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = "BridgerImage(${bytes.size} bytes)"
}

/**
 * What goes into one notification's data item, without any Android type. [BridgerPayloads] turns it into
 * the `DataBundle` bytes. Field names and defaults follow the Watch6 plugin SDK's writer (`zzewl`,
 * `C0333Pr`, 2026-11-29) so the watch's WearServices finds every key it reads.
 */
public data class BridgerContent(
    public val packageName: String,
    public val id: Int,
    public val tag: String?,
    /** The phone notification's system key (`StatusBarNotification.getKey`). */
    public val key: String,
    /** The app's label, shown by the watch as the notification's source. */
    public val appName: String,
    public val style: BridgerStyle = BridgerStyle.STANDARD,
    public val title: BridgerText? = null,
    public val text: BridgerText? = null,
    public val subText: BridgerText? = null,
    public val bigTitle: BridgerText? = null,
    public val bigText: BridgerText? = null,
    public val summary: BridgerText? = null,
    public val inboxLines: List<BridgerText> = emptyList(),
    /** The application's icon. The stock plugin draws it at most 56 pixels on a side (`zzetf` `APP_ICON`). */
    public val appIcon: BridgerImage? = null,
    /** The notification's small icon, the status bar icon, at most 40 pixels. */
    public val smallIcon: BridgerImage? = null,
    /** The small icon is a vector drawable on the phone, which the watch takes into account when it draws it. */
    public val smallIconIsVector: Boolean = false,
    /** The notification's large icon, at most 48 pixels. */
    public val largeIcon: BridgerImage? = null,
    /** The picture of a big picture style, at most 320 pixels. */
    public val bigPicture: BridgerImage? = null,
    /** The dominant color of the application's icon, which the watch uses for the notification. 0 is none. */
    public val appIconDominantColor: Int = 0,
    /** `Notification.when` when the notification shows it, else the post time. */
    public val whenMillis: Long,
    public val postTimeMillis: Long,
    public val userId: Int = 0,
    public val flags: Int = 0,
    public val priority: Int = 0,
    public val category: String? = null,
    public val color: Int = 0,
    /** The phone notification's group key (`StatusBarNotification.getGroupKey`). */
    public val groupKey: String,
    public val group: String? = null,
    public val isGroupSummary: Boolean = false,
    public val groupAlertBehavior: Int = 0,
    public val onlyAlertOnce: Boolean = false,
    public val vibrate: Boolean = false,
    public val vibrationPattern: List<Long> = emptyList(),
    public val sound: Boolean = false,
    public val usesChronometer: Boolean = false,
    public val chronometerCountDown: Boolean = false,
    public val isWorkProfile: Boolean = false,
    /** Set when the notification opens something on the phone; the watch sends it back as `intent_id`. */
    public val contentIntentId: String? = null,
    public val actions: List<BridgerAction> = emptyList(),
    public val wearableActions: List<BridgerAction> = emptyList(),
    public val conversationTitle: BridgerText? = null,
    public val displayName: BridgerText? = null,
    public val deviceUserKey: String? = null,
    public val isGroupConversation: Boolean = false,
    public val messages: List<BridgerMessage> = emptyList(),
    public val progress: Int? = null,
    public val progressMax: Int = 0,
    public val progressIndeterminate: Boolean = false,
)
