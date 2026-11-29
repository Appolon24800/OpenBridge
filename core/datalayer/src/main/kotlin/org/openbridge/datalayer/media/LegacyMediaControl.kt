// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

import org.openbridge.datalayer.companion.AppIdentity
import org.openbridge.datalayer.json.Json
import org.openbridge.datalayer.json.Jsons.int
import org.openbridge.datalayer.json.Jsons.long
import org.openbridge.datalayer.json.Jsons.str
import org.openbridge.datalayer.json.Jsons.strings
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.Request
import java.util.Locale

/**
 * The plugin's older media control, which the watch's media controller (`com.samsung.android.mediacontroller`)
 * uses next to the adaptive bridge: its volume, the list of places the phone can play on, and the
 * "resume playback" it sends when the phone is picked as the source (docs/samsung/media-bridge.md,
 * section 5).
 *
 * The watch sends every request to the node it last found with the capability `w_apps_media_controller`
 * (`CompanionProfile.LEGACY_MEDIA_CONTROL`), on `/w_apps_media_controller/<msgId>`, and reads answers
 * under the same prefix. A node that does not advertise the capability is never asked, and the watch
 * keeps the last node that did: on 2026-11-29 it still addressed `2a83c3b1`, this phone under stock
 * Play services, and every request ended in `TARGET_NODE_NOT_CONNECTED`.
 *
 * Requests are answered as the stock plugin answers them. Two things are pushed while the watch said
 * it is on and asked for them: the volume ([pushVolume]) and the audio outputs ([pushAudioOutputs]).
 *
 * This is a [TransportListener] that forwards every callback to [delegate] and adds its handling of
 * `onRpcRequest`. [host] is what the app supplies: the phone's volume, outputs and media session.
 */
public class LegacyMediaControl(
    private val owner: AppIdentity,
    private val host: Host,
    private val delegate: TransportListener = object : TransportListener {},
    private val enabled: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) : TransportListener by delegate {
    /** What the phone does for the control. Called on the transport's reader thread. */
    public interface Host {
        /** The phone's volume, for the `volume` message. */
        public fun volume(): LegacyVolume

        /**
         * Runs a `control_volume` command: "0" sets [value], "1" is one step down, "2" one step up,
         * "3" mutes, "4" unmutes. Returns false when the phone refused.
         */
        public fun controlVolume(command: String, value: Int): Boolean

        /** Where the phone can play now, the one it plays on first. */
        public fun audioOutputs(): List<LegacyAudioOutput>

        /** Makes the phone play on the output with [type] and [address]. False when this phone cannot. */
        public fun selectAudioOutput(type: Int, address: String): Boolean

        /**
         * The app behind [appId], or behind the active session when [appId] is empty. Null when the
         * phone has no session of that app, so the watch is told nothing about it.
         */
        public fun app(appId: String): LegacyApp?

        /** What [appId] plays. Null by the rule of [app]. */
        public fun track(appId: String): LegacyTrack?

        /** How [appId] plays. Null by the rule of [app]. */
        public fun playback(appId: String): LegacyPlayback?

        /** The queue of [appId]. Null by the rule of [app]. */
        public fun queue(appId: String): LegacyQueue?

        /**
         * Sends a media key, an `android.view.KeyEvent` code, to [appId] (empty: the active app).
         * False when there was no session to send it to.
         */
        public fun sendKey(appId: String, keyCode: Int): Boolean

        /** Runs the custom action of the app, found by its [action] or else by its [index]. */
        public fun customAction(appId: String, index: Int, action: String): Boolean = false

        /** The One UI version the `oneui_version` message carries. Empty on a phone without One UI, as the stock plugin sends. */
        public fun oneUiVersion(): String = ""
    }

    /** What the watch last said about itself with `request_data`, per connection. */
    private class Watch {
        var state: String = LegacyMessages.WATCH_OFF
        var requested: List<String> = emptyList()

        /** Until when that state holds. The watch says it again every 59 s while its controller is up. */
        var activeUntil: Long = 0L

        /** The last notify sent per `msgId`. The stock plugin sends a notify only when it differs from the last one. */
        val lastNotify = HashMap<String, Json.Obj>()

        fun isActive(now: Long): Boolean = state != LegacyMessages.WATCH_OFF && now < activeUntil

        fun asksFor(msgId: String): Boolean = requested.any { msgId.contains(it, ignoreCase = true) }

        /** Whether [data] differs from the last notify of [msgId]; remembers it when it does. */
        fun takeChange(msgId: String, data: Json.Obj): Boolean = synchronized(this) {
            if (lastNotify[msgId] == data) return false
            lastNotify[msgId] = data
            true
        }
    }

    private val lock = Any()
    private val watches = HashMap<TransportConnection, Watch>()

    /** Queues a message back, on its own path, to the watch that is being answered. */
    private typealias Answer = (msgId: String, msgType: String, data: Json.Obj) -> Unit

    override fun onRpcRequest(connection: TransportConnection, request: Request) {
        val path = request.path
        if (path == null || !path.startsWith(LegacyMessages.ROOT)) {
            delegate.onRpcRequest(connection, request)
            return
        }
        val message = request.rawData?.toByteArray()?.let(LegacyMessages::decode)
        if (message == null) {
            log("Ignoring $path: not a media control message")
            return
        }
        if (message.msgType == LegacyMessages.RESPONSE) return
        if (!enabled()) {
            log("Media control is off: ${message.msgId} from the watch is not answered")
            return
        }
        val watch = request.sourceNodeId?.takeIf { it.isNotEmpty() } ?: message.deviceId
        val answer: Answer = { msgId, msgType, data ->
            connection.sendRpc(LegacyMessages.ROOT + msgId, LegacyMessages.encode(msgId, msgType, connection.localNodeId, data), owner.packageName, owner.signatureDigest, watch)
        }
        val data = message.data
        when (val id = message.msgId) {
            LegacyMessages.REQUEST_DATA -> requestData(connection, data, answer)
            LegacyMessages.VOLUME -> answer(id, LegacyMessages.RESPONSE, volumeData())
            LegacyMessages.CONTROL_VOLUME -> controlVolume(connection, data, answer)
            LegacyMessages.AUDIO_OUTPUT -> audioOutput(message.msgType, data, answer)
            LegacyMessages.ONEUI_VERSION -> answer(id, LegacyMessages.RESPONSE, LegacyMessages.oneUiVersion(call("read the One UI version") { host.oneUiVersion() }.orEmpty()))
            LegacyMessages.PLAYBACK_STATE -> info(data, answer, id) { wanted -> LegacyMessages.playback(call("read the playback state") { host.playback(wanted) }) }
            LegacyMessages.MEDIA_METADATA -> info(data, answer, id) { wanted -> LegacyMessages.track(call("read the track") { host.track(wanted) }) }
            LegacyMessages.QUEUE -> info(data, answer, id) { wanted -> LegacyMessages.queue(call("read the queue") { host.queue(wanted) }) }
            LegacyMessages.MEDIA_APP -> appId(data).let { wanted ->
                // As the stock plugin: an app the phone does not know gets no answer.
                call("read the app") { host.app(wanted) }?.let { answer(id, LegacyMessages.RESPONSE, LegacyMessages.app(it)) }
            }
            LegacyMessages.REMOTE_CONTROL -> remoteControl(connection, data, data.int("keyCode") ?: 0, resume = true, answer)
            LegacyMessages.REMOTE_ACTION -> remoteControl(connection, data, keyCodeFor(data.long("action") ?: 0L), resume = false, answer)
            LegacyMessages.CUSTOM_ACTION -> appId(data).let { wanted ->
                val action = data.str("action").orEmpty()
                val run = call("run the custom action") { host.customAction(wanted, data.int("index") ?: -1, action) } == true
                log("Custom action $action for ${named(wanted)} from the watch: ${if (run) "applied" else "not run"}")
            }
            else -> log("Ignoring ${message.msgId} from the watch: not handled")
        }
    }

    /**
     * The watch says whether it is on, in the always-on display or off, for how long, and what it wants
     * pushed. When it woke (`off` to `aod` or `on`, or `aod` to `on`), the stock plugin sends it the
     * volume, the one thing it asked for that is pushed.
     */
    private fun requestData(connection: TransportConnection, data: Json.Obj, answer: Answer) {
        val state = data.str("watchState") ?: return
        val timeOut = data.long("timeOut") ?: 0L
        val requested = data.strings("request").map { it.lowercase(Locale.ROOT) }
        val watch = watch(connection)
        val woke = synchronized(lock) {
            val previous = watch.state
            watch.state = state
            watch.requested = requested
            watch.activeUntil = if (state != LegacyMessages.WATCH_OFF && timeOut > 0L) clock() + timeOut else 0L
            (previous == LegacyMessages.WATCH_OFF && state != LegacyMessages.WATCH_OFF) ||
                (previous == LegacyMessages.WATCH_AOD && state == LegacyMessages.WATCH_ON)
        }
        log("The watch is $state for $timeOut ms and asks for ${requested.joinToString()}")
        if (woke) answer(LegacyMessages.VOLUME, LegacyMessages.RESPONSE, volumeData())
    }

    private fun controlVolume(connection: TransportConnection, data: Json.Obj, answer: Answer) {
        val command = data.str("command") ?: return
        val value = data.int("value") ?: 0
        val applied = call("set the volume") { host.controlVolume(command, value) } == true
        log("Volume command $command $value from the watch: ${if (applied) "applied" else "refused"}")
        if (!applied) return
        // The stock plugin sends the new volume from its listener on the phone's volume; this is that push.
        val payload = volumeData()
        answer(LegacyMessages.VOLUME, LegacyMessages.NOTIFY, payload)
        // The phone's own volume broadcasts follow a moment later: that volume was just sent.
        watch(connection).takeChange(LegacyMessages.VOLUME, payload)
    }

    private fun audioOutput(msgType: String, data: Json.Obj, answer: Answer) {
        if (msgType == LegacyMessages.SET) {
            val type = data.int("audioDeviceType") ?: -1
            val address = data.str("audioDeviceAddress").orEmpty()
            val changed = call("change the audio output") { host.selectAudioOutput(type, address) } == true
            log("Audio output $type $address from the watch: ${if (changed) "selected" else "not changed"}")
        }
        answer(LegacyMessages.AUDIO_OUTPUT, LegacyMessages.NOTIFY, LegacyMessages.audioOutputs(call("read the audio outputs") { host.audioOutputs() }.orEmpty()))
    }

    /**
     * A `remote_control` carries a media key; a `remote_action` an action bit, converted to its key.
     * The key goes to the session of the app the watch names, or to the active session when it names none.
     *
     * With a key the watch resumes playback on the phone: it does that when the phone is picked as the
     * source, with a play key and the package of the app it last controlled. Then it waits for the
     * answer the stock plugin sends for a player that is not Samsung's, which lets it go on at once, and
     * gets the volume with it. An action bit is not answered, as on the stock phone.
     */
    private fun remoteControl(connection: TransportConnection, data: Json.Obj, keyCode: Int, resume: Boolean, answer: Answer) {
        val wanted = appId(data)
        val sent = keyCode != 0 && call("send the media key") { host.sendKey(wanted, keyCode) } == true
        log("Media key $keyCode for ${named(wanted)} from the watch: ${if (sent) "sent" else "no session took it"}")
        if (!resume) return
        val appId = wanted.ifEmpty { call("read the app") { host.app("") }?.appId.orEmpty() }
        answer(LegacyMessages.APP_RESPONSE, LegacyMessages.RESPONSE, LegacyMessages.appResponse(appId))
        pushVolume(connection)
    }

    /**
     * The answer to a get for a session's state, track or queue. The stock plugin answers the active
     * app when the watch names none, with empty values when the phone has no session, and answers
     * nothing for an app that has no session.
     */
    private fun info(data: Json.Obj, answer: Answer, msgId: String, body: (String) -> Json.Obj) {
        val wanted = appId(data)
        if (wanted.isNotEmpty() && call("find the app") { host.app(wanted) } == null) {
            log("No session of $wanted: $msgId is not answered")
            return
        }
        answer(msgId, LegacyMessages.RESPONSE, body(wanted))
    }

    /** The app the watch names, or empty for the active one. */
    private fun appId(data: Json.Obj): String = data.str("appId").orEmpty()

    private fun named(appId: String): String = appId.ifEmpty { "the active app" }

    private fun volumeData(): Json.Obj = LegacyMessages.volume(call("read the volume") { host.volume() } ?: LegacyVolume(0, 0))

    /** The key code of a `remote_action` action bit, as the stock plugin converts it. 0 for any other. */
    private fun keyCodeFor(action: Long): Int = when (action) {
        1L -> 86
        2L -> 127
        4L -> 126
        8L -> 89
        16L -> 88
        32L -> 87
        64L -> 90
        512L -> 85
        else -> 0
    }

    /** The phone's volume changed: tells the watch on [connection] when it is on and asked for the volume. */
    public fun pushVolume(connection: TransportConnection): Unit =
        push(connection, LegacyMessages.VOLUME) { LegacyMessages.volume(host.volume()) }

    /** The phone's outputs changed: tells the watch on [connection] when it is on and asked for the audio outputs. */
    public fun pushAudioOutputs(connection: TransportConnection): Unit =
        push(connection, LegacyMessages.AUDIO_OUTPUT) { LegacyMessages.audioOutputs(host.audioOutputs()) }

    private fun watch(connection: TransportConnection): Watch = synchronized(lock) { watches.getOrPut(connection) { Watch() } }

    /**
     * Sends [body] as a notify to the watch on [connection] when it is on, asked for [msgId], and the
     * data differs from the last notify of that id. A volume change on the phone is announced by the
     * system more than once, and the volume a command just set is already known to the watch.
     */
    private fun push(connection: TransportConnection, msgId: String, body: () -> Json.Obj) {
        if (!enabled() || !connection.isOpen) return
        val watch = synchronized(lock) { watches[connection] } ?: return
        if (!watch.isActive(clock()) || !watch.asksFor(msgId)) return
        val data = call("read $msgId", body) ?: return
        if (!watch.takeChange(msgId, data)) return
        connection.sendRpc(LegacyMessages.ROOT + msgId, LegacyMessages.encode(msgId, LegacyMessages.NOTIFY, connection.localNodeId, data), owner.packageName, owner.signatureDigest)
    }

    /** Runs [body]; a failure is logged and returned as null, so one bad read cannot stop the chain. */
    private inline fun <T> call(what: String, body: () -> T): T? = try {
        body()
    } catch (e: RuntimeException) {
        log("Could not $what: $e")
        null
    }

    override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
        synchronized(lock) { watches.remove(connection) }
        delegate.onDisconnected(connection, cause)
    }
}
