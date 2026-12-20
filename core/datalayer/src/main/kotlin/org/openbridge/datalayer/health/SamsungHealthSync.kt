// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.health

import com.google.gson.JsonObject
import org.openbridge.datalayer.companion.AppIdentity
import org.openbridge.datalayer.health.HealthCapture.Direction
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableChannel
import org.openbridge.transport.proto.DataBundle
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The phone side of Samsung Health's data sync (docs/health/samsung-health-sync.md).
 *
 * What the watch does, and so what this class answers (`h9c.java:876-970`, `rlf.java:78-93`,
 * `koa.java:200-225`):
 *
 * 1. When a node advertises [SamsungHealth.CAPABILITY], the watch sends a capability JSON with
 *    `capability_type` `REQUEST_CAPABILITY` on [SamsungHealth.PATH_CAPABILITY]. This answers it with
 *    [capability], and from then on the watch takes this phone for its own.
 * 2. A run starts only when the watch's sync manager exists, and a message for it creates the manager.
 *    So this sends a `CHECK_STATUS` request every [pollIntervalMillis] until the watch answers, at most
 *    [pollAttempts] times.
 * 3. The watch sends `REQUEST_DATA`, then chunks of rows as `SYNC_DATA`, then `LOG_DATA`. Each is a
 *    `REQUEST` that waits for a `RESPONSE` with the same `sequence_num`. While [acknowledge] is on, this
 *    answers `SUCCESS` to each, which makes the watch commit the chunk it sent. Off, nothing is
 *    answered and the watch keeps its rows to send again.
 *
 * A chunk over 92160 characters travels in a channel the watch opens on the message path. This reads
 * the channel to its end and treats its content as the message.
 *
 * This is a [TransportListener] that forwards every callback to [delegate] and adds its handling of
 * the sync's paths. Callbacks run on the connection's reader thread; the poll runs on its own thread.
 * Sends only queue frames.
 */
public class SamsungHealthSync(
    /** This phone's node id on the data layer. */
    private val nodeId: () -> String,
    /** The phone's capability JSON, the answer to the watch's request. Null leaves the request unanswered. */
    private val capability: () -> HealthCapability? = { null },
    /** The app this phone speaks as. The stock phone speaks as its Samsung Health. */
    private val identity: AppIdentity = SamsungHealth.PHONE,
    private val delegate: TransportListener = object : TransportListener {},
    /** Off: nothing is answered and nothing is sent. What the watch sends is still recorded. */
    private val enabled: () -> Boolean = { true },
    /** Off: the watch's requests get no answer, for a capture that must not move its marking table. */
    private val acknowledge: () -> Boolean = { true },
    /** Off: no `CHECK_STATUS` request is sent. */
    private val poll: () -> Boolean = { true },
    /**
     * The `last_sync_time` of what this phone asks for: the time of the last chunk it stored. A 0 resets
     * the marking table of the watch, which then sends its whole window again (`fd2.java:100-121`). The
     * default is 0, right until the app has a store.
     */
    private val lastSyncTime: () -> Long = { LAST_SYNC_TIME_NEVER },
    /** Every exchange in both directions, as it was on the wire. */
    private val capture: (HealthCapture) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val pollAttempts: Int = POLL_ATTEMPTS,
    private val probeDelayMillis: Long = PROBE_DELAY_MILLIS,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "openbridge-health-sync").apply { isDaemon = true }
    },
) : TransportListener by delegate {

    /** What the app does with what the watch sends. Called on the connection's reader thread. */
    public interface Host {
        /** A message of the watch. [source] is the node that sent it, when the wire names it. */
        public fun onMessage(connection: TransportConnection, source: String?, envelope: HealthEnvelope)

        /** The watch's capability, each time it sends one. */
        public fun onCapability(connection: TransportConnection, source: String?, capability: HealthCapability) {}
    }

    public var host: Host? = null

    private val lock = Any()

    /** The capability the watch last sent, by node. */
    private val watchCapabilities = LinkedHashMap<String, HealthCapability>()

    /** The nodes of the current connection that hold our capability, because it was sent to them. */
    private val answered = HashSet<String>()

    /** The poll of the current connection: what was sent, and what stops it. */
    private var pollSent = 0
    private var pollTask: ScheduledFuture<*>? = null
    private var probeTask: ScheduledFuture<*>? = null
    private var polled: TransportConnection? = null

    /** The sequence numbers of this phone's own requests. */
    private val nextSequence = AtomicInteger(FIRST_PHONE_SEQUENCE)

    /** The content of the channels of the sync, by channel, until the watch is done writing. */
    private val channels = ConcurrentHashMap<WearableChannel, ByteArrayOutputStream>()

    /** The watch's last capability for [node]. */
    public fun watchCapability(node: String): HealthCapability? = synchronized(lock) { watchCapabilities[node] }

    /** The number of status checks sent on the current connection. */
    public val pollsSent: Int get() = synchronized(lock) { pollSent }

    /** True when the watch answered the status poll on the current connection. */
    public val watchAnswered: Boolean get() = synchronized(lock) { answeredPoll }
    private var answeredPoll = false

    // ------------------------------------------------------------------ transport callbacks

    override fun onSyncStart(connection: TransportConnection, syncStart: SyncStart) {
        delegate.onSyncStart(connection, syncStart)
        if (!enabled()) return
        synchronized(lock) {
            // A new connection: what the watch sent on the last one says nothing about this one.
            answered.clear()
            watchCapabilities.clear()
            // The watch sends no request when it kept our capability from an earlier connection: ask for its own.
            probeTask?.cancel(false)
            probeTask = scheduler.schedule({ probe(connection) }, probeDelayMillis, TimeUnit.MILLISECONDS)
        }
    }

    override fun onRpcRequest(connection: TransportConnection, request: Request) {
        val path = request.path
        if (path == null || !SamsungHealth.isPath(path)) {
            delegate.onRpcRequest(connection, request)
            return
        }
        val bytes = request.rawData?.toByteArray() ?: ByteArray(0)
        record(HealthCapture(Direction.IN, "message", request.sourceNodeId, path, bytes))
        receive(connection, request.sourceNodeId, path, bytes.toString(Charsets.UTF_8))
    }

    override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
        val path = SamsungHealth.pathOfUri(item.uri)
        if (path == null) {
            delegate.onDataItem(connection, item)
            return
        }
        val node = item.source ?: SamsungHealth.nodeOfUri(item.uri)
        val bytes = item.data_?.toByteArray() ?: ByteArray(0)
        record(HealthCapture(Direction.IN, "data_item", node, path, bytes))
        if (item.deleted == true) {
            log("Samsung Health removed its item $path")
            return
        }
        val bundle = runCatching { DataBundle.ADAPTER.decode(bytes) }.getOrNull()
        val payload = bundle?.let(SamsungHealth::payloadOf)
        if (payload == null) {
            log("Samsung Health item $path carries no text payload (${bytes.size} bytes)")
            return
        }
        receive(connection, node, path, payload)
    }

    override fun onChannelOpened(channel: WearableChannel) {
        if (!SamsungHealth.isPath(channel.path)) {
            delegate.onChannelOpened(channel)
            return
        }
        if (!enabled()) {
            log("Samsung Health channel on ${channel.path} ignored while health sync is off")
            channel.close()
            return
        }
        channels[channel] = ByteArrayOutputStream()
        log("Samsung Health opened a channel on ${channel.path} from ${channel.connection.peerNodeId}")
    }

    override fun onChannelData(channel: WearableChannel, payload: ByteArray, finalMessage: Boolean) {
        val buffer = channels[channel]
        if (buffer == null) {
            if (SamsungHealth.isPath(channel.path) && !enabled()) return
            delegate.onChannelData(channel, payload, finalMessage)
            return
        }
        if (!enabled()) {
            channels.remove(channel)
            log("Samsung Health channel on ${channel.path} ignored while health sync is off")
            channel.close()
            return
        }
        if (buffer.size() > MAX_CHANNEL_BYTES - payload.size) {
            channels.remove(channel)
            log("Samsung Health channel on ${channel.path} exceeded the ${MAX_CHANNEL_BYTES / (1024 * 1024)} MiB limit")
            channel.close()
            return
        }
        buffer.write(payload)
        if (finalMessage) complete(channel)
    }

    override fun onChannelClosed(channel: WearableChannel, errorCode: Int?, closedByPeer: Boolean) {
        if (channels.containsKey(channel)) complete(channel)
        else if (!SamsungHealth.isPath(channel.path) || enabled()) delegate.onChannelClosed(channel, errorCode, closedByPeer)
    }

    override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
        synchronized(lock) {
            pollTask?.cancel(false)
            pollTask = null
            probeTask?.cancel(false)
            probeTask = null
            polled = null
            answeredPoll = false
            pollSent = 0
        }
        channels.clear()
        delegate.onDisconnected(connection, cause)
    }

    // ------------------------------------------------------------------ what arrives

    /** The whole content of a channel the watch wrote, as a message. */
    private fun complete(channel: WearableChannel) {
        val buffer = channels.remove(channel) ?: return
        if (!enabled()) {
            log("Samsung Health channel on ${channel.path} ignored while health sync is off")
            return
        }
        val bytes = buffer.toByteArray()
        if (bytes.isEmpty()) return
        val connection = channel.connection
        val source = connection.peerNodeId
        record(HealthCapture(Direction.IN, "channel", source, channel.path, bytes))
        receive(connection, source, channel.path, bytes.toString(Charsets.UTF_8))
    }

    private fun receive(connection: TransportConnection, source: String?, path: String, text: String) {
        when {
            SamsungHealth.isCapabilityPath(path) -> onCapability(connection, source, text)
            SamsungHealth.isMessagePath(path) -> onMessage(connection, source, path, text)
            else -> log("Samsung Health message on $path from $source left alone (${text.length} chars)")
        }
    }

    private fun onCapability(connection: TransportConnection, source: String?, text: String) {
        val received = HealthCapability.decode(text)
        if (received == null) {
            log("Samsung Health capability from $source is not a JSON object (${text.length} chars)")
            return
        }
        source?.let { synchronized(lock) { watchCapabilities[it] = received } }
        val type = received.capabilityType
        log(
            "Samsung Health capability from $source ($type): ${received.modelNumber} ${received.modelName}, " +
                "health ${received.healthVersion}, protocol ${received.protocolVersion}, " +
                "bluetooth ${received.fields.string("bluetooth_address")}",
        )
        host?.onCapability(connection, source, received)
        if (!enabled()) return
        if (type == SamsungHealth.REQUEST_CAPABILITY) {
            answerCapability(connection, source, SamsungHealth.RESPONSE_CAPABILITY)
        } else if (source != null && source !in answered) {
            // The watch connected from a capability it kept: no request will come. Tell it ours again.
            answerCapability(connection, source, SamsungHealth.RESPONSE_CAPABILITY)
        }
    }

    /** Sends our capability to [source] as [type], then starts the status poll. */
    private fun answerCapability(connection: TransportConnection, source: String?, type: String) {
        val ours = capability() ?: run {
            log("Samsung Health capability request from $source: this phone has no capability to send")
            return
        }
        if (source != null && sendCapability(connection, source, ours, type)) {
            synchronized(lock) { answered += source }
            startPoll(connection, source)
        }
    }

    private fun onMessage(connection: TransportConnection, source: String?, path: String, text: String) {
        val envelope = HealthEnvelope.decode(text)
        if (envelope == null) {
            log("Samsung Health message on $path is not a JSON object (${text.length} chars)")
            return
        }
        val action = HealthBodies.action(envelope)
        log(
            "Samsung Health message from $source: ${envelope.message} $action sequence ${envelope.sequence} " +
                "from ${envelope.sender} via ${envelope.sourceNode}, body ${describeBody(envelope)}",
        )
        if (enabled()) host?.onMessage(connection, source, envelope)
        val watch = source ?: connection.peerNodeId
        if (envelope.message == "RESPONSE" && action == SamsungHealth.ACTION_CHECK_STATUS) {
            synchronized(lock) {
                if (connection === polled) {
                    answeredPoll = true
                    pollTask?.cancel(false)
                    pollTask = null
                }
            }
            log("The watch's Samsung Health answered the status check")
            // That answer reset the marking table of the watch. Only a request of this phone starts a run
            // on a filled table (`y38.java:1602-1607`); the one the watch starts by itself at the connect
            // finds the table empty and sends nothing.
            if (enabled()) askForRun(connection, watch)
            return
        }
        if (!enabled() || !acknowledge()) return
        if (envelope.message != "REQUEST" || envelope.sequence < 0 || watch == null) return
        if (action == null || action !in ANSWERED_ACTIONS || envelope.receiver != SamsungHealth.SYNC_ADDRESS) {
            // Another module of the watch's app asked for something that was not read. It gets no answer.
            log("Samsung Health request ${envelope.receiver} $action left alone")
            return
        }
        // The answer makes the watch commit what it sent, so it goes out only once the message is recorded.
        val answer = HealthEnvelope.build(
            message = "RESPONSE",
            sender = SamsungHealth.SYNC_ADDRESS,
            receiver = envelope.sender ?: SamsungHealth.WATCH_SYNC_ADDRESS,
            sequence = envelope.sequence,
            sourceNode = connection.localNodeId,
            destinationNode = watch,
            body = HealthBodies.answer(action, SamsungHealth.RESULT_SUCCESS, deviceModel(), HealthBodies.lastSyncTime(envelope.bodyJson) ?: 0L),
        )
        send(connection, SamsungHealth.messagePath(envelope.sequence), answer.text(), watch, what = "answer $action")
    }

    // ------------------------------------------------------------------ what this phone sends

    /** True when the text went out on [connection]. */
    private fun send(connection: TransportConnection, path: String, text: String, target: String, what: String): Boolean {
        if (!connection.isOpen) {
            log("Samsung Health $what to $target not sent: the connection is closed")
            return false
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        connection.sendRpc(path, bytes, identity.packageName, identity.signatureDigest, target)
        record(HealthCapture(Direction.OUT, "message", connection.localNodeId, path, bytes))
        log("Samsung Health $what sent to $target on $path (${bytes.size} bytes)")
        return true
    }

    private fun sendCapability(connection: TransportConnection, target: String, ours: HealthCapability, type: String): Boolean {
        val fields = JsonObject().also { copy -> ours.fields.entrySet().forEach { copy.add(it.key, it.value) } }
        fields.addProperty("capability_type", type)
        return send(connection, SamsungHealth.PATH_CAPABILITY, fields.toString(), target, what = "capability ${type.substringAfterLast('.')}")
    }

    /** Asks the watch for its own capability, when it sent none since the connection opened. */
    private fun probe(connection: TransportConnection) {
        synchronized(lock) { probeTask = null }
        if (!connection.isOpen || capability() == null) return
        if (synchronized(lock) { answered.isNotEmpty() || watchCapabilities.keys.any { it == connection.peerNodeId } }) return
        connection.peerNodeId?.let { watch ->
            log("Samsung Health sent no capability request: asking for it")
            sendCapability(connection, watch, capability()!!, SamsungHealth.REQUEST_CAPABILITY)
        }
    }

    private fun startPoll(connection: TransportConnection, watch: String) {
        synchronized(lock) {
            if (!poll()) return
            pollTask?.cancel(false)
            pollSent = 0
            answeredPoll = false
            polled = connection
            pollTask = scheduler.scheduleWithFixedDelay({ pollOnce(connection, watch) }, pollIntervalMillis, pollIntervalMillis, TimeUnit.MILLISECONDS)
        }
    }

    /** One `CHECK_STATUS` request. Runs on the scheduler until the watch answers or [pollAttempts] is reached. */
    private fun pollOnce(connection: TransportConnection, watch: String) {
        val sequence = synchronized(lock) {
            if (connection !== polled || answeredPoll || pollSent >= pollAttempts) {
                pollTask?.cancel(false)
                pollTask = null
                return
            }
            pollSent++
            nextSequence.getAndIncrement()
        }
        runCatching {
            val request = HealthEnvelope.build(
                message = "REQUEST",
                sender = SamsungHealth.SYNC_ADDRESS,
                receiver = SamsungHealth.WATCH_SYNC_ADDRESS,
                sequence = sequence,
                sourceNode = connection.localNodeId,
                destinationNode = watch,
                body = HealthBodies.request(SamsungHealth.ACTION_CHECK_STATUS, deviceModel(), lastSyncTime()),
            )
            send(connection, SamsungHealth.messagePath(sequence), request.text(), watch, what = "status check $sequence")
        }.onFailure { log("Samsung Health status check failed: $it") }
    }

    private fun deviceModel(): String = capability()?.modelName ?: "OpenBridge"

    private fun describeBody(envelope: HealthEnvelope): String {
        val body = envelope.bodyJson
        val tables = HealthBodies.tables(body)
        if (tables.isNotEmpty()) {
            return tables.joinToString(prefix = "tables ", separator = ", ") { (name, rows) -> "$name ${rows.size} rows" } +
                (if (HealthBodies.isLastChunk(body)) ", last chunk" else "")
        }
        return "${envelope.body.length} chars"
    }

    private fun record(exchange: HealthCapture) {
        runCatching { capture(exchange) }.onFailure { log("Health capture failed: $it") }
    }

    /** Asks the watch for a run, for the data since [lastSyncTime]. Returns the sequence of the request, or -1. */
    private fun askForRun(connection: TransportConnection, watch: String?): Int {
        if (watch == null || !connection.isOpen) return -1
        return runCatching { request(connection, SamsungHealth.ACTION_REQUEST_DATA, lastSyncTime()) }
            .onSuccess { sequence -> log("Samsung Health asked the watch for a run since ${lastSyncTime()} (request $sequence)") }
            .onFailure { log("Samsung Health run request failed: $it") }
            .getOrDefault(-1)
    }

    /** A request of the phone, with its own sequence number. For later use (`REQUEST_DATA`). */
    public fun request(connection: TransportConnection, action: String, lastSyncTime: Long = lastSyncTime()): Int {
        if (!enabled()) {
            log("Samsung Health $action request not sent while health sync is off")
            return -1
        }
        val watch = connection.peerNodeId ?: throw IllegalStateException("no peer node")
        val request = HealthEnvelope.build(
            message = "REQUEST",
            sender = SamsungHealth.SYNC_ADDRESS,
            receiver = SamsungHealth.WATCH_SYNC_ADDRESS,
            sequence = nextSequence.getAndIncrement(),
            sourceNode = connection.localNodeId,
            destinationNode = watch,
            body = HealthBodies.request(action, deviceModel(), lastSyncTime),
        )
        send(connection, SamsungHealth.messagePath(request.sequence), request.text(), watch, what = "$action request ${request.sequence}")
        return request.sequence
    }

    private companion object {
        /** The watch counts its own sequences from 10001 (`jmf.java:26`). The phone uses another range. */
        const val FIRST_PHONE_SEQUENCE = 1

        /** `CHECK_STATUS` every 5 s, 24 times at most, as the recipe of the protocol document says. */
        const val POLL_INTERVAL_MILLIS = 5_000L
        const val POLL_ATTEMPTS = 24

        /** When no capability request came this long after the sync, the phone asks for the watch's. */
        const val PROBE_DELAY_MILLIS = 5_000L

        /** No chunk stored yet. A `last_sync_time` of 0 makes the watch send its whole window. */
        const val LAST_SYNC_TIME_NEVER = 0L

        /** Bounds the channel content before converting it to text. */
        const val MAX_CHANNEL_BYTES = 32 * 1024 * 1024

        /** The actions of the data sync, the only requests this answers. */
        val ANSWERED_ACTIONS = setOf(SamsungHealth.ACTION_REQUEST_DATA, SamsungHealth.ACTION_SYNC_DATA, SamsungHealth.ACTION_LOG_DATA)
    }
}
