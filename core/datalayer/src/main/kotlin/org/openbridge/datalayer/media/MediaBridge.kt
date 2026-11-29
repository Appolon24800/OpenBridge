// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

import org.openbridge.datalayer.companion.AppIdentity
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.Request

/**
 * Puts the phone's media sessions on the watch and runs what the watch asks of the player.
 *
 * The watch's media app looks for a phone node with the [MediaMessages.CAPABILITY] record, then sends
 * a subscription on [MediaMessages.PATH_WATCH_REQUEST]. Every update goes back on
 * [MediaMessages.PATH_MEDIA_UPDATE] with the token of the subscription it answers: at once, and after
 * each change of the phone's sessions ([push]). Commands travel on the same request path, by session.
 *
 * Sources: the stock exchange of 2026-11-27 (the watch's `watch_request` of 293 bytes, the phone's two
 * `media_update`) and the named copy of the protocol in the watch's media app (`A3`).
 *
 * This is a [TransportListener] that forwards every callback to [delegate] and adds its handling of
 * `onRpcRequest`. [host] is what the app supplies: the phone's sessions and their controls.
 */
public class MediaBridge(
    private val owner: AppIdentity,
    private val host: Host,
    private val delegate: TransportListener = object : TransportListener {},
    private val enabled: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
) : TransportListener by delegate {
    /** What the phone does for the bridge. Both may be called from any thread. */
    public interface Host {
        /** The phone's media sessions, the one to show first. */
        public fun sessions(): List<MediaSessionInfo>

        /**
         * The image a session names by key ([MediaMetadata.artwork], [MediaSessionInfo.applicationIcon]), or
         * null when the phone no longer holds it.
         */
        public fun asset(key: String): ByteArray? = null

        /** Runs a command of the watch. A null [sessionId] means the first session. Returns false when it could not. */
        public fun apply(sessionId: String?, command: MediaCommand): Boolean
    }

    private val lock = Any()

    /** The connection and the token of the subscription the watch made last. */
    private var subscription: Pair<TransportConnection, String>? = null

    /** The connection and the asset keys that went out on it. The watch keeps an image once it got it. */
    private var assetsSent: Pair<TransportConnection?, MutableSet<String>> = Pair(null, mutableSetOf())

    override fun onRpcRequest(connection: TransportConnection, request: Request) {
        if (request.path != MediaMessages.PATH_WATCH_REQUEST) {
            delegate.onRpcRequest(connection, request)
            return
        }
        val watch = MediaMessages.decodeWatchRequest(request.rawData?.toByteArray() ?: ByteArray(0))
        if (watch == null) {
            log("Ignoring ${MediaMessages.PATH_WATCH_REQUEST}: not a media request")
            return
        }
        if (!enabled()) {
            // Off: the watch gets to know that this phone shows no session, and nothing is remembered.
            watch.subscription?.let {
                val update = MediaStateUpdate(activeSubscriptionRequestToken = it.requestToken)
                connection.sendRpc(MediaMessages.PATH_MEDIA_UPDATE, MediaMessages.encodeMediaUpdate(update), owner.packageName, owner.signatureDigest, request.sourceNodeId)
            }
            return
        }
        watch.subscription?.let {
            synchronized(lock) {
                subscription = connection to it.requestToken
                // The watch lost its state, images included: everything goes again.
                if (it.stateLost) assetsSent = Pair(connection, mutableSetOf())
            }
            log("The watch subscribed to the phone's media state (${it.names.joinToString()})")
        }
        watch.commands?.let { commands ->
            var applied = 0
            var failed = 0
            for (session in commands.sessions) {
                for (command in session.commands) {
                    val ok = runCatching { host.apply(session.sessionId, command) }
                        .onFailure { log("Media command failed: $it") }
                        .getOrDefault(false)
                    if (ok) applied++ else failed++
                }
            }
            log("Media commands from the watch: $applied applied, $failed failed")
        }
        send(connection, request.sourceNodeId, watch.commands?.requestToken)
    }

    /** Sends the sessions after a change on the phone, when the watch subscribed on this [connection]. */
    public fun push(connection: TransportConnection) {
        if (!enabled() || !connection.isOpen) return
        val known = synchronized(lock) { subscription } ?: return
        if (known.first !== connection) return
        send(connection, null, null)
    }

    private fun send(connection: TransportConnection, target: String?, lastCommandRequestToken: String?) {
        val token = synchronized(lock) { subscription }?.takeIf { it.first === connection }?.second
        val sessions = runCatching { host.sessions() }
            .onFailure { log("Media sessions failed: $it") }
            .getOrDefault(emptyList())
        val update = MediaStateUpdate(
            activeSubscriptionRequestToken = token,
            sessions = sessions,
            lastCommandRequestToken = lastCommandRequestToken,
            assets = newAssets(connection, sessions),
        )
        connection.sendRpc(MediaMessages.PATH_MEDIA_UPDATE, MediaMessages.encodeMediaUpdate(update), owner.packageName, owner.signatureDigest, target)
    }

    /**
     * The images [sessions] name that did not go out on [connection] yet. An image the phone no longer holds
     * stays owed: the next update asks for it again.
     */
    private fun newAssets(connection: TransportConnection, sessions: List<MediaSessionInfo>): Map<String, ByteArray> {
        val wanted = sessions.flatMap { listOfNotNull(it.metadata?.artwork, it.applicationIcon) }.distinct()
        val owed = synchronized(lock) {
            if (assetsSent.first !== connection) assetsSent = Pair(connection, mutableSetOf())
            wanted.filter { it !in assetsSent.second }
        }
        val assets = LinkedHashMap<String, ByteArray>()
        for (key in owed) {
            val image = runCatching { host.asset(key) }.getOrNull() ?: continue
            assets[key] = image
        }
        if (assets.isNotEmpty()) synchronized(lock) { assetsSent.second.addAll(assets.keys) }
        return assets
    }

    override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
        synchronized(lock) {
            if (subscription?.first === connection) subscription = null
            if (assetsSent.first === connection) assetsSent = Pair<TransportConnection?, MutableSet<String>>(null, mutableSetOf())
        }
        delegate.onDisconnected(connection, cause)
    }
}
