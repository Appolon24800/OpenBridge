/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

import org.openbridge.transport.proto.AckAsset
import org.openbridge.transport.proto.Connect
import org.openbridge.transport.proto.FetchAsset
import org.openbridge.transport.proto.FilePiece
import org.openbridge.transport.proto.MessagePiece
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetAsset
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.test.assertTrue
import kotlin.test.fail

const val PHONE_ID = "phone-node"
const val WATCH_ID = "watch-node"
val SEQ_IDS = SeqIdProvider { if (it == PHONE_ID) 7L else 3L }

fun phoneConfig(customize: (TransportConfig) -> TransportConfig = { it }): TransportConfig =
    customize(TransportConfig(ConnectionRole.PHONE, TransportConfig.microgConnect(PHONE_ID, "Phone", 1234L), seqIds = SEQ_IDS))

fun watchConfig(customize: (TransportConfig) -> TransportConfig = { it }): TransportConfig =
    customize(TransportConfig(ConnectionRole.WATCH, TransportConfig.microgConnect(WATCH_ID, "Watch", 5678L), seqIds = SEQ_IDS))

/** Two connected loopback TCP sockets. */
fun socketPair(): Pair<Socket, Socket> =
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        val client = Socket(server.inetAddress, server.localPort)
        val accepted = server.accept()
        client.tcpNoDelay = true
        accepted.tcpNoDelay = true
        client to accepted
    }

/** Short name of the populated RootMessage field. */
fun RootMessage.kind(): String = when {
    setAsset != null -> "setAsset"
    ackAsset != null -> "ackAsset"
    fetchAsset != null -> "fetchAsset"
    connect != null -> "connect"
    syncStart != null -> "syncStart"
    setDataItem != null -> "setDataItem"
    rpcRequest != null -> "rpcRequest"
    heartbeat != null -> "heartbeat"
    filePiece != null -> "filePiece"
    channelRequest != null -> "channelRequest"
    else -> "unknown"
}

class Event(val type: String, val value: Any? = null, val channel: WearableChannel? = null, val flag: Boolean? = null) {
    override fun toString(): String = "Event($type, $value, ch=${channel?.channelId}, flag=$flag)"
}

/** Records every callback, in order, and lets tests wait for them. */
open class RecordingListener : TransportListener {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val events = ArrayList<Event>()

    fun record(event: Event) {
        lock.withLock {
            events += event
            changed.signalAll()
        }
    }

    fun snapshot(): List<Event> = lock.withLock { events.toList() }

    fun of(type: String): List<Event> = snapshot().filter { it.type == type }

    fun awaitCount(count: Int, timeoutMs: Long = 5000, predicate: (Event) -> Boolean): List<Event> {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (true) {
                val matches = events.filter(predicate)
                if (matches.size >= count) return matches
                val left = deadline - System.nanoTime()
                if (left <= 0) fail("Timed out waiting for $count matching events; have ${events.size}: $events")
                changed.awaitNanos(left)
            }
        }
    }

    fun await(type: String, timeoutMs: Long = 5000, predicate: (Event) -> Boolean = { true }): Event =
        awaitCount(1, timeoutMs) { it.type == type && predicate(it) }.first()

    /** Kinds of all raw inbound messages, in order. */
    fun messageKinds(): List<String> = of("message").map { (it.value as RootMessage).kind() }

    override fun onMessage(connection: TransportConnection, message: RootMessage) = record(Event("message", message))
    override fun onHandshakeComplete(connection: TransportConnection, remote: Connect) = record(Event("handshake", remote))
    override fun onSyncStart(connection: TransportConnection, syncStart: SyncStart) = record(Event("syncStart", syncStart))
    override fun onRpcRequest(connection: TransportConnection, request: Request) = record(Event("rpc", request))
    override fun onUnroutableRpc(connection: TransportConnection, request: Request) = record(Event("unroutableRpc", request))
    override fun onHeartbeat(connection: TransportConnection) = record(Event("heartbeat"))
    override fun onDataItem(connection: TransportConnection, item: SetDataItem) = record(Event("dataItem", item))
    override fun onSetAsset(connection: TransportConnection, setAsset: SetAsset, hasAsset: Boolean) =
        record(Event("setAsset", setAsset, flag = hasAsset))
    override fun onAckAsset(connection: TransportConnection, ackAsset: AckAsset) = record(Event("ackAsset", ackAsset))
    override fun onFetchAsset(connection: TransportConnection, fetchAsset: FetchAsset) = record(Event("fetchAsset", fetchAsset))
    override fun onFilePiece(connection: TransportConnection, filePiece: FilePiece) = record(Event("filePiece", filePiece))
    override fun onAssetReceived(connection: TransportConnection, digest: String, data: ByteArray) =
        record(Event("asset", digest to data))
    override fun onChannelOpened(channel: WearableChannel) = record(Event("channelOpened", channel = channel))
    override fun onChannelData(channel: WearableChannel, payload: ByteArray, finalMessage: Boolean) =
        record(Event("channelData", payload.decodeToString(), channel, finalMessage))
    override fun onChannelAck(channel: WearableChannel, requestId: Long, finalMessage: Boolean) =
        record(Event("channelAck", requestId, channel, finalMessage))
    override fun onChannelClosed(channel: WearableChannel, errorCode: Int?, closedByPeer: Boolean) =
        record(Event("channelClosed", errorCode, channel, closedByPeer))
    override fun onUnknownMessage(connection: TransportConnection, message: RootMessage) = record(Event("unknownMessage", message))
    override fun onProtocolError(connection: TransportConnection, error: ProtocolError) = record(Event("protocolError", error))
    override fun onDisconnected(connection: TransportConnection, cause: Throwable?) = record(Event("disconnected", cause))

    fun protocolErrors(): List<ProtocolError> = of("protocolError").map { it.value as ProtocolError }
}

/** A phone-role and a watch-role connection over a loopback socket pair, handshake completed. */
class ConnectedPair(
    phoneConfig: TransportConfig = phoneConfig(),
    watchConfig: TransportConfig = watchConfig(),
    val phoneListener: RecordingListener = RecordingListener(),
    val watchListener: RecordingListener = RecordingListener(),
) : Closeable {
    val phone: WearableConnection
    val watch: WearableConnection

    init {
        val (a, b) = socketPair()
        phone = WearableConnection.overSocket(a, phoneConfig, phoneListener)
        watch = WearableConnection.overSocket(b, watchConfig, watchListener)
        watch.start()
        phone.start()
        // Both sides have received the other's Connect and SyncStart.
        phoneListener.await("syncStart")
        watchListener.await("syncStart")
    }

    override fun close() {
        phone.close()
        watch.close()
        assertTrue(phone.awaitClosed(5, TimeUnit.SECONDS), "phone threads did not stop")
        assertTrue(watch.awaitClosed(5, TimeUnit.SECONDS), "watch threads did not stop")
    }
}

/** The far end of a socket driven by hand: raw bytes or single-piece frames. */
class RawPeer(private val socket: Socket) : Closeable {
    private val link = StreamFrameLink.forSocket(socket)
    private val encoder = PieceEncoder(null)

    fun send(message: RootMessage) = link.writeFrames(encoder.encode(message))

    fun sendPiece(piece: MessagePiece) = link.writeFrames(listOf(piece.encode()))

    fun sendFrame(body: ByteArray) = link.writeFrames(listOf(body))

    fun sendRaw(bytes: ByteArray) {
        socket.getOutputStream().write(bytes)
        socket.getOutputStream().flush()
    }

    fun read(timeoutMs: Int = 5000): RootMessage {
        socket.soTimeout = timeoutMs
        val frame = link.readFrame() as Frame.Data
        val piece = MessagePiece.ADAPTER.decode(frame.bytes)
        return RootMessage.ADAPTER.decode(piece.data_!!)
    }

    /** Reads messages until one matches (skipping e.g. heartbeats). */
    fun readUntil(timeoutMs: Int = 5000, predicate: (RootMessage) -> Boolean): RootMessage {
        while (true) {
            val message = read(timeoutMs)
            if (predicate(message)) return message
        }
    }

    fun expectSilence(ms: Int) {
        socket.soTimeout = ms
        try {
            val frame = link.readFrame()
            fail("Expected no traffic for $ms ms, got $frame")
        } catch (expected: SocketTimeoutException) {
        }
    }

    override fun close() = socket.close()
}

/** Serves [data] in reads no larger than the given chunk sizes (simulates RFCOMM/TCP PDU boundaries). */
class ChunkedInputStream(private val data: ByteArray, chunkSizes: List<Int>) : InputStream() {
    private val chunks = ArrayDeque<Int>().apply {
        var covered = 0
        for (size in chunkSizes) {
            if (covered >= data.size) break
            val n = minOf(size, data.size - covered)
            addLast(n)
            covered += n
        }
        if (covered < data.size) addLast(data.size - covered)
    }
    private var pos = 0
    private var leftInChunk = 0

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (leftInChunk == 0) {
            if (chunks.isEmpty()) return -1
            leftInChunk = chunks.removeFirst()
        }
        val n = minOf(len, leftInChunk)
        data.copyInto(b, off, pos, pos + n)
        pos += n
        leftInChunk -= n
        return n
    }

    /** One read() call never crosses a chunk boundary. */
    override fun available(): Int = leftInChunk
}
