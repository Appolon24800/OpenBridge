// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.NotificationManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.os.Parcelable
import android.text.Spanned
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.Html
import org.openbridge.datalayer.bridger.BridgerAction
import org.openbridge.datalayer.bridger.BridgerContent
import org.openbridge.datalayer.bridger.BridgerImage
import org.openbridge.datalayer.bridger.BridgerItem
import org.openbridge.datalayer.bridger.BridgerMessage
import org.openbridge.datalayer.bridger.BridgerPaths
import org.openbridge.datalayer.bridger.BridgerPayloads
import org.openbridge.datalayer.bridger.BridgerPublisher
import org.openbridge.datalayer.bridger.BridgerRemoteInput
import org.openbridge.datalayer.bridger.BridgerStyle
import org.openbridge.datalayer.bridger.BridgerText
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Puts the phone's notifications on the watch through a [BridgerPublisher], and runs on the phone what
 * the watch asks for (dismissals and actions).
 *
 * Source of the mapping: the Watch6 plugin SDK's parser (`C0888fr`, 2026-11-29). It reads the same
 * extras and takes the same images: the application's icon, the small icon and the large icon, each as
 * a small picture that goes to the watch as an asset of the item. What is left out on purpose are the
 * actions of the wearable extender.
 *
 * An app the [filter] does not allow sends nothing; what it had on the watch is removed by [refresh].
 *
 * All methods may be called from any thread. [listenerConnected], [posted] and [removed] come from the
 * notification listener; the two [BridgerPublisher.Host] methods run on the publisher's action thread.
 */
public class AndroidBridger(
    private val context: Context,
    private val publisher: BridgerPublisher,
    private val nodeId: () -> String,
    private val ownPackage: String,
    /** Dismisses the phone notification with this system key (the listener's `cancelNotification`). */
    private val dismiss: (String) -> Unit,
    /** The per-app switches. An app that is not allowed sends nothing. */
    private val filter: NotificationFilter = NotificationFilter { true },
    private val log: (String) -> Unit = {},
) : BridgerPublisher.Host {

    init {
        publisher.host = this
    }

    /** The bound listener, while there is one. */
    @Volatile
    private var service: NotificationListenerService? = null

    private class Targets(
        val contentIntent: PendingIntent?,
        val actions: List<PendingIntent?>,
        val remoteInputs: List<Array<RemoteInput>?>,
    )

    private val targets = ConcurrentHashMap<String, Targets>()

    /** Whether a failure to read a small icon by reflection was logged, so that it is logged once. */
    @Volatile
    private var smallIconFailureLogged = false

    private val refreshExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "openbridge-bridger-refresh").apply { isDaemon = true }
    }

    /** From `NotificationListenerService.onListenerConnected`: every notification now on the phone. */
    public fun listenerConnected(service: NotificationListenerService) {
        this.service = service
        val ranking = service.currentRanking
        val items = ArrayList<BridgerItem>()
        val live = HashSet<String>()
        for (sbn in service.activeNotifications) {
            val item = item(sbn, ranking) ?: continue
            live += item.path
            items += item
        }
        // A notification that came and went while no listener was bound has no PendingIntents to keep.
        targets.keys.retainAll(live)
        publisher.listenerReady(items)
    }

    /** From `onListenerDisconnected`: nothing can be listed again until a listener is bound. */
    public fun listenerDisconnected() {
        service = null
    }

    /**
     * The per-app switches changed. Lists the phone's notifications again: an app that was switched off
     * has its notifications removed on the watch, one that was switched on sends what is on the phone.
     * The work runs on its own thread, since the screens call this from the main thread.
     */
    public fun refresh() {
        refreshExecutor.execute {
            val bound = service ?: return@execute
            listenerConnected(bound)
        }
    }

    /** From `onNotificationPosted`. Does nothing for a notification that is not bridged. */
    public fun posted(sbn: StatusBarNotification, ranking: NotificationListenerService.RankingMap?) {
        val item = item(sbn, ranking)
        if (item == null) {
            targets.remove(path(sbn))
            publisher.removed(path(sbn))
        } else {
            publisher.posted(item)
        }
    }

    /** From `onNotificationRemoved`. */
    public fun removed(sbn: StatusBarNotification) {
        targets.remove(path(sbn))
        publisher.removed(path(sbn))
    }

    // ------------------------------------------------------------------ BridgerPublisher.Host

    override fun onDismissedByWatch(dismissed: BridgerPublisher.Dismissed) {
        val key = dismissed.key
        if (key == null) {
            log("The watch dismissed ${dismissed.packageName} ${dismissed.id}, which has no key to cancel")
            return
        }
        dismiss(key)
    }

    override fun onAction(request: BridgerPayloads.ActionRequest): Boolean {
        val target = targets[request.path]
        val pendingIntent: PendingIntent?
        val remoteInputs: Array<RemoteInput>?
        when {
            target == null -> {
                log("The watch asked for an action on ${request.path}, which is not on the phone")
                return false
            }
            request.intentId == CONTENT_INTENT_ID -> {
                pendingIntent = target.contentIntent
                remoteInputs = null
            }
            !request.isWearableAction && request.actionIndex in target.actions.indices -> {
                pendingIntent = target.actions[request.actionIndex]
                remoteInputs = target.remoteInputs[request.actionIndex]
            }
            else -> {
                log("The watch asked for action ${request.actionIndex} of ${request.path}, which does not exist")
                return false
            }
        }
        if (pendingIntent == null) return false
        val fillIn = Intent()
        if (request.remoteInputResults.isNotEmpty()) {
            val inputs = remoteInputs?.takeIf { it.isNotEmpty() } ?: return false
            val results = Bundle()
            for ((resultKey, text) in request.remoteInputResults) results.putCharSequence(resultKey, text)
            RemoteInput.addResultsToIntent(inputs, fillIn, results)
        }
        try {
            send(pendingIntent, fillIn)
        } catch (e: PendingIntent.CanceledException) {
            log("The action of ${request.path} is no longer valid: $e")
            return false
        }
        return true
    }

    /**
     * Sends the app's intent. From Android 14 on it asks to let the app open an activity from the
     * background, as the stock plugin does (its mode 1, MODE_BACKGROUND_ACTIVITY_START_ALLOWED, is not in
     * the public SDK, hence the number).
     */
    @SuppressLint("WrongConstant") // the named constant is hidden; 1 is MODE_BACKGROUND_ACTIVITY_START_ALLOWED
    private fun send(pendingIntent: PendingIntent, fillIn: Intent) {
        val options = if (Build.VERSION.SDK_INT >= 34) {
            ActivityOptions.makeBasic().apply { setPendingIntentBackgroundActivityStartMode(1) }.toBundle()
        } else {
            null
        }
        pendingIntent.send(context, 0, fillIn, null, null, null, options)
    }

    // ------------------------------------------------------------------ StatusBarNotification -> item

    private fun path(sbn: StatusBarNotification): String =
        BridgerPaths.item(nodeId(), sbn.packageName, sbn.id, sbn.tag, sbn.key)

    /**
     * Null for a notification that is not bridged: ours, ongoing, local-only, or a media session's controls
     * (the watch has its media bridge for those).
     */
    private fun item(sbn: StatusBarNotification, ranking: NotificationListenerService.RankingMap?): BridgerItem? {
        val notification = sbn.notification
        val flags = notification.flags
        if (sbn.packageName == ownPackage) return null
        if (!filter.allows(sbn.packageName)) return null
        if (flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0) return null
        // The framework's own "do not show this anywhere else" flag.
        if (flags and Notification.FLAG_LOCAL_ONLY != 0) return null
        val extras = notification.extras ?: Bundle.EMPTY
        val template = extras.getString(Notification.EXTRA_TEMPLATE)
        if (template != null && (template.endsWith("MediaStyle") || template.contains("MediaCustomViewStyle"))) return null

        val channel = channel(sbn.key, ranking)
        val importance = channel?.importance
        // A channel below DEFAULT (low, min, none) is silent on the phone, so it is silent on the watch.
        val audible = importance == null || importance >= NotificationManager.IMPORTANCE_DEFAULT
        val channelVibrates = channel?.shouldVibrate() ?: true
        val vibrate = audible && channelVibrates &&
            (flags and Notification.DEFAULT_VIBRATE != 0 || notification.vibrate != null || channel != null)
        val sound = audible && (channel?.sound != null || flags and Notification.DEFAULT_SOUND != 0)
        val vibrationPattern = notification.vibrate?.toList() ?: channel?.vibrationPattern?.toList() ?: emptyList()

        val path = path(sbn)
        val actions = notification.actions.orEmpty()
        targets[path] = Targets(
            contentIntent = notification.contentIntent,
            actions = actions.map { it.actionIntent },
            remoteInputs = actions.map { it.remoteInputs },
        )

        val messages = messages(extras)
        val icons = Icons()
        appIcon(sbn.packageName)?.let { (image, color) ->
            icons.app = image
            icons.appColor = color
        }
        smallIcon(sbn)?.let { drawable ->
            icons.smallIsVector = isVectorDrawable(drawable)
            icons.small = drawableImage(drawable, SMALL_ICON_PIXELS)?.let(::BridgerImage)
        }
        notification.getLargeIcon()?.let { icon -> runCatching { icon.loadDrawable(context) }.getOrNull() }?.let { drawable ->
            icons.large = drawableImage(drawable, LARGE_ICON_PIXELS)?.let(::BridgerImage)
        }
        val progress = extras.getInt(Notification.EXTRA_PROGRESS)
        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX)
        val progressIndeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)
        val style = when {
            messages.isNotEmpty() -> BridgerStyle.MESSAGING
            template == BIG_TEXT_STYLE -> BridgerStyle.BIG_TEXT
            template == INBOX_STYLE -> BridgerStyle.INBOX
            template == BIG_PICTURE_STYLE -> BridgerStyle.BIG_PICTURE
            progress != 0 || progressMax != 0 || progressIndeterminate -> BridgerStyle.PROGRESS
            else -> BridgerStyle.STANDARD
        }
        // The big styles replace EXTRA_TITLE with their big title (BigTextStyle.apply and friends), so it is
        // sent as both: the stock writer sends `title_html` for every style and `big_title_html` on top.
        val expanded = style == BridgerStyle.BIG_TEXT || style == BridgerStyle.INBOX || style == BridgerStyle.BIG_PICTURE
        val title = text(extras.getCharSequence(Notification.EXTRA_TITLE))
        val showWhen = extras.getBoolean(Notification.EXTRA_SHOW_WHEN)
        val content = BridgerContent(
            packageName = sbn.packageName,
            id = sbn.id,
            tag = sbn.tag,
            key = sbn.key,
            appName = appName(sbn.packageName),
            style = style,
            title = title,
            text = text(extras.getCharSequence(Notification.EXTRA_TEXT)),
            subText = text(extras.getCharSequence(Notification.EXTRA_SUB_TEXT)),
            bigTitle = if (expanded) title else null,
            bigText = if (style == BridgerStyle.BIG_TEXT) text(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)) else null,
            summary = text(extras.getCharSequence(EXTRA_SUMMARY)),
            inboxLines = extras.getCharSequenceArray(EXTRA_LINES).orEmpty().mapNotNull(::text),
            whenMillis = if (showWhen) notification.`when` else sbn.postTime,
            postTimeMillis = sbn.postTime,
            userId = sbn.userId,
            flags = flags,
            priority = notification.priority,
            category = notification.category,
            color = notification.color,
            groupKey = sbn.groupKey,
            group = notification.group,
            isGroupSummary = flags and Notification.FLAG_GROUP_SUMMARY != 0,
            groupAlertBehavior = notification.groupAlertBehavior,
            onlyAlertOnce = flags and Notification.FLAG_ONLY_ALERT_ONCE != 0,
            vibrate = vibrate,
            vibrationPattern = vibrationPattern,
            sound = sound,
            usesChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER),
            chronometerCountDown = extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN),
            isWorkProfile = UserHandle.getUserHandleForUid(sbn.uid) != Process.myUserHandle(),
            contentIntentId = if (notification.contentIntent != null) CONTENT_INTENT_ID else null,
            actions = actions.mapIndexed { index, action -> action(action, index) },
            conversationTitle = text(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)),
            isGroupConversation = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION),
            messages = messages,
            progress = progress.takeIf { it > 0 },
            progressMax = progressMax,
            progressIndeterminate = progressIndeterminate,
            appIcon = icons.app,
            smallIcon = icons.small,
            smallIconIsVector = icons.smallIsVector,
            largeIcon = icons.large,
            bigPicture = if (style == BridgerStyle.BIG_PICTURE) bigPicture(extras) else null,
            appIconDominantColor = icons.appColor,
        )
        return BridgerItem(path, sbn.packageName, sbn.key, BridgerPayloads.item(content, sbn.postTime), BridgerPayloads.assets(content))
    }

    /** The images of one notification, in the making. */
    private class Icons {
        var app: BridgerImage? = null
        var appColor = 0
        var small: BridgerImage? = null
        var smallIsVector = false
        var large: BridgerImage? = null
    }

    /** The application icons made so far, by package: the image and its dominant color. */
    private val appIcons = ConcurrentHashMap<String, Pair<BridgerImage, Int>>()

    /**
     * The application's icon as the item carries it, with its dominant color, as the stock plugin takes
     * it (`Jx.a`). Null for an app whose icon this phone cannot load or draw. An app's icon does not
     * change, so it is made once per package.
     */
    private fun appIcon(packageName: String): Pair<BridgerImage, Int>? =
        appIcons.getOrPut(packageName) {
            val drawable = runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull()
                ?: return@getOrPut null
            val image = drawableImage(drawable, APP_ICON_PIXELS)?.let(::BridgerImage) ?: return@getOrPut null
            val color = drawableBitmap(drawable, 32)?.let { dominantColor(it) } ?: 0
            image to color
        }

    /**
     * The notification's small icon. `Notification.getSmallIcon` is not in the public SDK (the stock
     * plugin is a system app), so it is read by reflection. A notification that carries only the resource
     * id has its icon loaded from the app's resources. Null when there is none or it cannot be loaded.
     */
    private fun smallIcon(sbn: StatusBarNotification): Drawable? {
        val notification = sbn.notification
        val icon = runCatching { Notification::class.java.getMethod("getSmallIcon").invoke(notification) as? Icon }
            .onFailure {
                if (!smallIconFailureLogged) log("The small icon of a notification cannot be read by reflection on this Android: $it")
                smallIconFailureLogged = true
            }
            .getOrNull()
        icon?.let { runCatching { it.loadDrawable(context) }.getOrNull() }?.let { return it }
        val resource = notification.icon
        if (resource == 0) return null
        return runCatching {
            val pm = context.packageManager
            pm.getDrawable(sbn.packageName, resource, pm.getApplicationInfo(sbn.packageName, 0))
        }.getOrNull()
    }

    /** The picture of a big picture style (`Notification.EXTRA_PICTURE`), a bitmap or an icon. */
    private fun bigPicture(extras: Bundle): BridgerImage? {
        val bitmap = when (val picture = extras.get(Notification.EXTRA_PICTURE)) {
            is Bitmap -> picture
            is Icon -> runCatching { picture.loadDrawable(context) }.getOrNull()?.let { drawableBitmap(it, BIG_PICTURE_PIXELS) }
            else -> null
        }
        return bitmap?.let { bitmapImage(it, BIG_PICTURE_PIXELS) }?.let(::BridgerImage)
    }

    private fun action(action: Notification.Action, index: Int): BridgerAction = BridgerAction(
        title = text(action.title),
        intentId = if (action.actionIntent != null) "$ACTION_INTENT_PREFIX$index" else null,
        remoteInputs = action.remoteInputs.orEmpty().mapNotNull { input ->
            val resultKey = input.resultKey ?: return@mapNotNull null
            BridgerRemoteInput(
                resultKey = resultKey,
                label = text(input.label),
                allowFreeForm = input.allowFreeFormInput,
                choices = input.choices.orEmpty().mapNotNull { it?.toString() },
            )
        },
        allowGeneratedReplies = action.allowGeneratedReplies,
    )

    /** The messages of a `MessagingStyle` notification, from its extras. Empty for any other style. */
    private fun messages(extras: Bundle): List<BridgerMessage> {
        val bundles = parcelableArray(extras, Notification.EXTRA_MESSAGES).orEmpty()
        return bundles.mapNotNull { bundle ->
            val text = text(bundle.getCharSequence(MESSAGE_TEXT)) ?: return@mapNotNull null
            val person = person(bundle)
            BridgerMessage(
                sender = person?.name?.let { text(it) } ?: text(bundle.getCharSequence(MESSAGE_SENDER)),
                senderKey = person?.key,
                text = text,
                timestampMillis = bundle.getLong(MESSAGE_TIMESTAMP),
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun person(bundle: Bundle): Person? {
        if (Build.VERSION.SDK_INT < 28) return null
        return if (Build.VERSION.SDK_INT >= 33) {
            bundle.getParcelable(MESSAGE_SENDER_PERSON, Person::class.java)
        } else {
            bundle.getParcelable<Parcelable>(MESSAGE_SENDER_PERSON) as? Person
        }
    }

    @Suppress("DEPRECATION")
    private fun parcelableArray(bundle: Bundle, key: String): List<Bundle>? =
        bundle.getParcelableArray(key)?.mapNotNull { it as? Bundle }

    private fun channel(key: String, ranking: NotificationListenerService.RankingMap?): NotificationChannel? {
        ranking ?: return null
        val current = NotificationListenerService.Ranking()
        return if (ranking.getRanking(key, current)) current.channel else null
    }

    private fun appName(packageName: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        packageName
    }

    /** The two forms the watch expects: styled text as HTML, plain text as it is. */
    private fun text(value: CharSequence?): BridgerText? = when (value) {
        null, "" -> null
        is Spanned -> BridgerText.styled(Html.toHtml(value, Html.TO_HTML_PARAGRAPH_LINES_INDIVIDUAL))
        else -> BridgerText.plain(value)
    }

    private companion object {
        const val BIG_TEXT_STYLE = "android.app.Notification\$BigTextStyle"
        const val INBOX_STYLE = "android.app.Notification\$InboxStyle"
        const val BIG_PICTURE_STYLE = "android.app.Notification\$BigPictureStyle"

        /** Notification extras that are not in the public SDK. */
        const val EXTRA_SUMMARY = "android.summary"
        const val EXTRA_LINES = "android.lines"

        /** Keys of the bundles in a MessagingStyle notification's `android.messages`. */
        const val MESSAGE_TEXT = "text"
        const val MESSAGE_SENDER = "sender"
        const val MESSAGE_TIMESTAMP = "time"
        const val MESSAGE_SENDER_PERSON = "sender_person"

        /** What the watch sends back for the notification's content intent. */
        const val CONTENT_INTENT_ID = "content"
        const val ACTION_INTENT_PREFIX = "a"
    }
}
