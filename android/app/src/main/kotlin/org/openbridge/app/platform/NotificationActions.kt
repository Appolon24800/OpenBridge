package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.openbridge.app.Platform
import java.util.concurrent.ConcurrentHashMap

/** The intents of the notifications Rust knows, by the key of the notification, for what the watch asks to run. */
internal object NotificationActions {
    private const val TAG = "OpenBridge"
    private const val CONTENT = -1

    private class Action(val intent: PendingIntent?, val inputs: Array<out RemoteInput>)

    private class Targets(val content: PendingIntent?, val actions: List<Action>)

    private val targets = ConcurrentHashMap<String, Targets>()

    fun remember(sbn: StatusBarNotification) {
        val actions = sbn.notification.actions.orEmpty().map { Action(it.actionIntent, it.remoteInputs.orEmpty()) }
        targets[sbn.key] = Targets(sbn.notification.contentIntent, actions)
    }

    fun forget(key: String) {
        targets.remove(key)
    }

    fun keepOnly(keys: String) {
        targets.keys.retainAll(JSONArray(keys).strings().toSet())
    }

    /** False when the notification, the action or its intent is gone, or when it takes no text and gets one. */
    fun run(key: String, action: Int, inputs: String): Boolean {
        val known = targets[key] ?: return false
        val target = if (action == CONTENT) Action(known.content, emptyArray()) else known.actions.getOrNull(action)
        val intent = target?.intent ?: return false
        val texts = JSONObject(inputs)
        if (texts.length() > 0 && target.inputs.isEmpty()) return false
        return send(intent, fillIn(target.inputs, texts))
    }

    /** The user's texts in the form the app reads them from. */
    private fun fillIn(inputs: Array<out RemoteInput>, texts: JSONObject): Intent {
        val intent = Intent()
        if (texts.length() == 0) return intent
        val results = Bundle()
        for (key in texts.keys()) results.putCharSequence(key, texts.getString(key))
        RemoteInput.addResultsToIntent(inputs, intent, results)
        return intent
    }

    private fun send(intent: PendingIntent, fillIn: Intent): Boolean = try {
        intent.send(Platform.context, 0, fillIn, null, null, null, options())
        true
    } catch (e: PendingIntent.CanceledException) {
        Log.i(TAG, "The action is no longer valid: $e")
        false
    }

    /**
     * From Android 14 on, lets the app open an activity from the background, as the stock plugin does.
     * 1 is its mode, MODE_BACKGROUND_ACTIVITY_START_ALLOWED.
     */
    @SuppressLint("WrongConstant")
    private fun options(): Bundle? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(1).toBundle()
    }
}
