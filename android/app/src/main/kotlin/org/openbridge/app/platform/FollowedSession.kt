package org.openbridge.app.platform

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import org.openbridge.app.Native
import kotlin.math.abs

/** Where the watch's media app reads a player's request to keep a button free for a skip (`R3/f` of WearMediaSessions). */
private const val RESERVE_PREVIOUS = "android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_PREVIOUS"
private const val RESERVE_NEXT = "android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_NEXT"

/** The names the stock phone plugin reads the same request under (`SMediaConstants.EXTRA_RESERVE_SLOT_*`). */
private const val RESERVE_PREVIOUS_WEAR = "android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_PREVIOUS"
private const val RESERVE_NEXT_WEAR = "android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_NEXT"

/** A position this far from where the last report leads to is a seek, in ms. */
private const val SEEK = 1_500

/** With this extra a player says whether a watch shows one of its custom actions. */
private const val SHOW_ON_WEAR = "android.support.wearable.media.extra.CUSTOM_ACTION_SHOW_ON_WEAR"

/** One media session: what it plays, its changes, and the commands it takes. */
internal class FollowedSession(val number: Long, val controller: MediaController) : MediaController.Callback() {
    /** When the state or the metadata changed last. */
    @Volatile
    private var updated = SystemClock.elapsedRealtime()

    private val artwork = Artwork()

    /** The last state Rust was told of, and when it came. Only the main thread uses them. */
    private var told: PlaybackState? = null
    private var toldAt = 0L

    /**
     * Many players report their position every second or more often. The watch and the window move it on by
     * themselves, so a report that says nothing else is left out.
     */
    override fun onPlaybackStateChanged(state: PlaybackState?) {
        val now = SystemClock.elapsedRealtime()
        if (goesOn(state, now)) {
            updated = now
            return
        }
        told = state
        toldAt = now
        changed()
    }

    private fun goesOn(state: PlaybackState?, now: Long): Boolean {
        val before = told ?: return false
        if (state == null) return false
        val same = state.state == before.state && state.playbackSpeed == before.playbackSpeed &&
            state.actions == before.actions && state.activeQueueItemId == before.activeQueueItemId &&
            state.customActions.map { it.action to it.name?.toString() } ==
            before.customActions.map { it.action to it.name?.toString() }
        if (!same) return false
        val moved = if (before.state == PlaybackState.STATE_PLAYING) (now - toldAt) * before.playbackSpeed else 0f
        return abs(state.position - before.position - moved.toLong()) <= SEEK
    }

    override fun onMetadataChanged(metadata: MediaMetadata?) = changed()

    override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) = Native.mediaChanged()

    override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) = Native.mediaChanged()

    private fun changed() {
        updated = SystemClock.elapsedRealtime()
        Native.mediaChanged()
    }

    fun describe(): JSONObject {
        val state = controller.playbackState
        val metadata = controller.metadata
        return jsonObject(
            "token" to number,
            "package" to controller.packageName,
            "label" to Apps.label(controller.packageName),
            "state" to state?.state,
            "position" to state?.position,
            "speed" to state?.playbackSpeed?.takeIf { it.isFinite() }?.toDouble(),
            "updated" to updated,
            "actions" to state?.actions,
            "queueId" to state?.activeQueueItemId,
            "playbackType" to controller.playbackInfo?.playbackType,
            "title" to metadata?.text(MediaMetadata.METADATA_KEY_TITLE),
            "artist" to metadata?.text(MediaMetadata.METADATA_KEY_ARTIST),
            "album" to metadata?.text(MediaMetadata.METADATA_KEY_ALBUM),
            "duration" to metadata?.duration(),
            "mediaId" to metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
            "art" to metadata?.let(artwork::of),
            "custom" to jsonArray(state?.customActions.orEmpty().map(::describe)),
            "reservePrevious" to state?.extras.has(RESERVE_PREVIOUS, RESERVE_PREVIOUS_WEAR),
            "reserveNext" to state?.extras.has(RESERVE_NEXT, RESERVE_NEXT_WEAR),
            "queue" to queue(),
        )
    }

    /** False when the command is not known or its value is missing. */
    fun command(command: String, value: String?): Boolean {
        val controls = controller.transportControls
        when (command) {
            "play" -> controls.play()
            "pause" -> controls.pause()
            "next" -> controls.skipToNext()
            "previous" -> controls.skipToPrevious()
            "seek" -> controls.seekTo(value?.toLongOrNull() ?: return false)
            "custom" -> custom(value ?: return false)
            "queue" -> controls.skipToQueueItem(value?.toLongOrNull() ?: return false)
            "key" -> pressKey(value?.toIntOrNull() ?: return false)
            else -> return false
        }
        return true
    }

    /** The player gets back the extras it declared the action with, as from the controls of the phone. */
    private fun custom(id: String) {
        val declared = controller.playbackState?.customActions?.firstOrNull { it.action == id }
        controller.transportControls.sendCustomAction(id, declared?.extras)
    }

    private fun pressKey(code: Int) {
        controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun describe(action: PlaybackState.CustomAction): JSONObject = jsonObject(
        "name" to action.name?.toString(),
        "action" to action.action,
        "showOnWear" to action.extras?.takeIf { it.containsKey(SHOW_ON_WEAR) }?.getBoolean(SHOW_ON_WEAR),
    )

    private fun queue(): JSONArray = jsonArray(
        controller.queue.orEmpty().map { item ->
            val description = item.description
            jsonObject(
                "id" to item.queueId,
                "mediaId" to description.mediaId,
                "title" to description.title?.toString(),
                "subtitle" to description.subtitle?.toString(),
                "description" to description.description?.toString(),
                "uri" to description.mediaUri?.toString(),
            )
        },
    )
}

internal fun MediaMetadata.text(key: String): String? = getText(key)?.toString()

/** Android gives 0 for a player that says no duration. */
private fun MediaMetadata.duration(): Long? =
    if (containsKey(MediaMetadata.METADATA_KEY_DURATION)) getLong(MediaMetadata.METADATA_KEY_DURATION) else null

private fun Bundle?.has(vararg names: String): Boolean = this != null && names.any { getBoolean(it, false) }
