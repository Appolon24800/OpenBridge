package org.openbridge.app.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.Person
import android.app.RemoteInput
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.graphics.drawable.VectorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import android.text.Html
import android.text.Spanned
import android.util.Log
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import org.openbridge.app.Platform

/** The longest side of each image in pixels, as the stock plugin sends them (`zzetf`). */
private const val APP_ICON_PIXELS = 56
private const val SMALL_ICON_PIXELS = 40
private const val LARGE_ICON_PIXELS = 48
private const val PICTURE_PIXELS = 320

/** Notification extras that are not in the public SDK. */
private const val EXTRA_SUMMARY = "android.summary"
private const val EXTRA_LINES = "android.lines"

/** Keys of the bundles in the `android.messages` of a MessagingStyle notification. */
private const val MESSAGE_TEXT = "text"
private const val MESSAGE_SENDER = "sender"
private const val MESSAGE_TIME = "time"
private const val MESSAGE_PERSON = "sender_person"

/**
 * One notification in the JSON of docs/rust/contracts.md. It reads the same extras and takes the same
 * images as the parser of the Watch6 plugin (`C0888fr`, 2026-11-29).
 */
internal class NotificationReader(
    private val sbn: StatusBarNotification,
    private val ranking: RankingMap?,
    private val images: Images,
) {
    private val context = Platform.context
    private val notification = sbn.notification
    private val extras = notification.extras ?: Bundle.EMPTY

    @Suppress("DEPRECATION") // userId has no other public form; priority and vibrate still hold what apps without channels ask for
    fun read(): JSONObject {
        val small = smallIcon()
        return jsonObject(
            "package" to sbn.packageName,
            "id" to sbn.id,
            "tag" to sbn.tag,
            "key" to sbn.key,
            "path" to "",
            "postTime" to sbn.postTime,
            "userId" to sbn.userId,
            "workProfile" to (UserHandle.getUserHandleForUid(sbn.uid) != Process.myUserHandle()),
            "flags" to notification.flags,
            "template" to extras.getString(Notification.EXTRA_TEMPLATE),
            "groupKey" to sbn.groupKey,
            "group" to notification.group,
            "category" to notification.category,
            "color" to notification.color,
            "priority" to notification.priority,
            "groupAlertBehavior" to notification.groupAlertBehavior,
            "when" to notification.`when`,
            "vibrate" to notification.vibrate?.let { jsonArray(it.asList()) },
            "channel" to channel()?.let(::describe),
            "title" to text(Notification.EXTRA_TITLE),
            "text" to text(Notification.EXTRA_TEXT),
            "subText" to text(Notification.EXTRA_SUB_TEXT),
            "bigText" to text(Notification.EXTRA_BIG_TEXT),
            "summary" to text(EXTRA_SUMMARY),
            "lines" to jsonArray(extras.getCharSequenceArray(EXTRA_LINES).orEmpty().mapNotNull(::textOf)),
            "conversationTitle" to text(Notification.EXTRA_CONVERSATION_TITLE),
            "isGroupConversation" to extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION),
            "showWhen" to extras.getBoolean(Notification.EXTRA_SHOW_WHEN),
            "chronometer" to extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER),
            "chronometerDown" to extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN),
            "progress" to extras.getInt(Notification.EXTRA_PROGRESS),
            "progressMax" to extras.getInt(Notification.EXTRA_PROGRESS_MAX),
            "progressIndeterminate" to extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE),
            "contentIntent" to (notification.contentIntent != null),
            "actions" to jsonArray(notification.actions.orEmpty().map(::describe)),
            "messages" to messages(),
            "images" to images(small),
            "smallIsVector" to (small is VectorDrawable),
        )
    }

    // ------------------------------------------------------------------ texts

    private fun text(key: String): JSONObject? = textOf(extras.getCharSequence(key))

    /** The two forms the watch expects: styled text as HTML, plain text as it is. */
    private fun textOf(value: CharSequence?): JSONObject? = when {
        value.isNullOrEmpty() -> null
        value is Spanned -> jsonObject("html" to Html.toHtml(value, Html.TO_HTML_PARAGRAPH_LINES_INDIVIDUAL))
        else -> jsonObject("plain" to value.toString())
    }

    /** The messages of a MessagingStyle notification. Empty for any other style. */
    @Suppress("DEPRECATION") // the typed form refuses an array Android restored as Parcelable[]
    private fun messages(): JSONArray {
        val bundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES).orEmpty().filterIsInstance<Bundle>()
        return jsonArray(bundles.mapNotNull(::message))
    }

    private fun message(bundle: Bundle): JSONObject? {
        val text = textOf(bundle.getCharSequence(MESSAGE_TEXT)) ?: return null
        val person = person(bundle)
        return jsonObject(
            "sender" to (textOf(person?.name) ?: textOf(bundle.getCharSequence(MESSAGE_SENDER))),
            "senderKey" to person?.key,
            "text" to text,
            "time" to bundle.getLong(MESSAGE_TIME),
        )
    }

    private fun person(bundle: Bundle): Person? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            bundle.getParcelable(MESSAGE_PERSON, Person::class.java)
        } else {
            @Suppress("DEPRECATION")
            bundle.getParcelable(MESSAGE_PERSON) as? Person
        }

    // ------------------------------------------------------------------ actions and channel

    private fun describe(action: Notification.Action): JSONObject = jsonObject(
        "title" to textOf(action.title),
        "intent" to (action.actionIntent != null),
        "allowGeneratedReplies" to action.allowGeneratedReplies,
        "inputs" to jsonArray(action.remoteInputs.orEmpty().filter { it.resultKey != null }.map(::describe)),
    )

    private fun describe(input: RemoteInput): JSONObject = jsonObject(
        "resultKey" to input.resultKey,
        "label" to textOf(input.label),
        "allowFreeForm" to input.allowFreeFormInput,
        "choices" to jsonArray(input.choices.orEmpty().mapNotNull { it?.toString() }),
    )

    private fun channel(): NotificationChannel? {
        val entry = Ranking()
        return if (ranking?.getRanking(sbn.key, entry) == true) entry.channel else null
    }

    private fun describe(channel: NotificationChannel): JSONObject = jsonObject(
        "id" to channel.id,
        "importance" to channel.importance,
        "vibrates" to channel.shouldVibrate(),
        "sound" to (channel.sound != null),
        "vibration" to channel.vibrationPattern?.let { jsonArray(it.asList()) },
    )

    // ------------------------------------------------------------------ images

    private fun images(small: Drawable?): JSONObject = jsonObject(
        "app" to images.shared(sbn.packageName) { appIcon(sbn.packageName) },
        "small" to images.add(small?.toBitmap(SMALL_ICON_PIXELS)?.png()),
        "large" to images.add(notification.getLargeIcon()?.let(::load)?.toBitmap(LARGE_ICON_PIXELS)?.png()),
        "picture" to images.add(runCatching { picture()?.png() }.getOrNull()),
    )

    private fun appIcon(packageName: String): ByteArray? {
        appIcons.get(packageName)?.let { return it }
        val icon = runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull()
        return icon?.toBitmap(APP_ICON_PIXELS)?.png()?.also { appIcons.put(packageName, it) }
    }

    /** A notification that carries only the resource id has its icon loaded from the app's resources. */
    private fun smallIcon(): Drawable? {
        notification.smallIcon?.let(::load)?.let { return it }
        @Suppress("DEPRECATION")
        val resource = notification.icon
        if (resource == 0) return null
        return runCatching {
            val packages = context.packageManager
            packages.getDrawable(sbn.packageName, resource, packages.getApplicationInfo(sbn.packageName, 0))
        }.getOrNull()
    }

    /** The picture of a BigPictureStyle notification, a bitmap or an icon. */
    @Suppress("DEPRECATION") // the value has one of two types
    private fun picture(): Bitmap? = when (val picture = extras.get(Notification.EXTRA_PICTURE)) {
        is Bitmap -> picture.fitting(PICTURE_PIXELS)
        is Icon -> load(picture)?.toBitmap(PICTURE_PIXELS)
        else -> null
    }

    /** The resources of the icon belong to the other app and can be missing. */
    private fun load(icon: Icon): Drawable? = try {
        icon.loadDrawable(context)
    } catch (e: RuntimeException) {
        Log.d("OpenBridge", "Cannot load an icon of ${sbn.packageName}: $e")
        null
    }

    private companion object {
        /** An app's icon does not change while it runs, so it is drawn once per app. */
        val appIcons = LruCache<String, ByteArray>(256)
    }
}
