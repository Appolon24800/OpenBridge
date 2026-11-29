/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Channel handling written against microG PR #3473's ChannelManager (reference only, see
 * docs/porting/risk-notes.md §1 rank 5) with its defects fixed: inbound data is acknowledged with
 * ChannelDataAckRequest, and channels are keyed by (channelId, who opened it) using fromChannelOperator.
 */

package org.openbridge.transport

import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.openbridge.transport.proto.ChannelControlRequest
import org.openbridge.transport.proto.ChannelDataAckRequest
import org.openbridge.transport.proto.ChannelDataHeader
import org.openbridge.transport.proto.ChannelDataRequest
import org.openbridge.transport.proto.ChannelRequest
import org.openbridge.transport.proto.Request
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** `ChannelControlRequest.type` values (from the PR; unverified against a watch, see message-catalog §9). */
public object ChannelControlType {
    public const val OPEN: Int = 1
    public const val CLOSE: Int = 2
}

/** What a [WearableChannel] needs from its connection. */
internal interface ChannelHost {
    val connection: TransportConnection
    val config: TransportConfig
    fun isReaderThread(): Boolean
    fun sendChannelRequest(path: String, request: ChannelRequest): CompletableFuture<Unit>
    fun notifyListener(block: (TransportListener) -> Unit)
    fun reportError(error: ProtocolError)
}

/**
 * One channel on a [TransportConnection].
 *
 * A channel is identified by ([channelId], [isOperator]): the same numeric id may be in use by a channel
 * we opened and by one the peer opened. Every request we send carries `fromChannelOperator = isOperator`.
 */
public class WearableChannel internal constructor(
    private val host: ChannelHost,
    public val channelId: Long,
    /** `true` if we opened this channel (we are its "channel operator"). */
    public val isOperator: Boolean,
    public val path: String,
    public val packageName: String?,
    public val signatureDigest: String?,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var nextRequestId = 0L
    private val unacked = LinkedHashSet<Long>()
    private var outputFinished = false
    private val window: Semaphore? = host.config.channelSendWindow?.let { Semaphore(it) }

    @Volatile private var closed = false

    @Volatile private var inputFinished = false

    public val connection: TransportConnection get() = host.connection
    public val isOpen: Boolean get() = !closed

    /** The peer sent its final data message. */
    public val isInputClosed: Boolean get() = inputFinished

    /** We sent our final data message. */
    public val isOutputClosed: Boolean get() = lock.withLock { outputFinished }

    /** Data requests we sent that the peer has not acknowledged yet. */
    public val unackedRequestIds: List<Long> get() = lock.withLock { unacked.toList() }

    /**
     * Sends [payload]. [finalMessage] ends our output direction (no more sends allowed). With a
     * [TransportConfig.channelSendWindow] this blocks while the window is full (not allowed on the
     * connection's reader thread, i.e. inside a listener callback, because acks are processed there).
     */
    public fun send(payload: ByteArray, finalMessage: Boolean = false): CompletableFuture<Unit> {
        if (window != null && !window.tryAcquire()) {
            if (host.isReaderThread()) {
                return failed(IllegalStateException("Channel $channelId send window full; cannot wait on the reader thread"))
            }
            if (!window.tryAcquire(host.config.channelWindowTimeoutMillis, TimeUnit.MILLISECONDS)) {
                return failed(TimeoutException("Channel $channelId: no ack within ${host.config.channelWindowTimeoutMillis} ms"))
            }
        }
        lock.withLock {
            if (closed || outputFinished) {
                window?.release()
                return failed(ConnectionClosedException("Channel $channelId output is closed"))
            }
            val requestId = nextRequestId++
            unacked.add(requestId)
            if (finalMessage) outputFinished = true
            // Enqueue under the lock so wire order equals requestId order.
            return host.sendChannelRequest(
                "",
                ChannelRequest(
                    channelDataRequest = ChannelDataRequest(
                        header_ = header(requestId),
                        payload = payload.toByteString(),
                        finalMessage = finalMessage,
                    ),
                ),
            )
        }
    }

    /** Sends an empty final data message, ending our output direction. */
    public fun finishOutput(): CompletableFuture<Unit> = send(ByteArray(0), finalMessage = true)

    /** Waits until every data request we sent has been acknowledged (or the channel closed). */
    public fun awaitAllAcked(timeout: Long, unit: TimeUnit): Boolean {
        val deadline = System.nanoTime() + unit.toNanos(timeout)
        lock.withLock {
            while (unacked.isNotEmpty() && !closed) {
                val left = deadline - System.nanoTime()
                if (left <= 0) return false
                changed.awaitNanos(left)
            }
            return unacked.isEmpty()
        }
    }

    /** Closes the channel and tells the peer. */
    public fun close(errorCode: Int = 0): CompletableFuture<Unit> {
        if (!markClosed()) return failed(ConnectionClosedException("Channel $channelId already closed"))
        val future = host.sendChannelRequest(
            "",
            ChannelRequest(
                channelControlRequest = ChannelControlRequest(
                    type = ChannelControlType.CLOSE,
                    channelId = channelId,
                    fromChannelOperator = isOperator,
                    closeErrorCode = errorCode,
                ),
            ),
        )
        onLocalClose?.invoke(this)
        host.notifyListener { it.onChannelClosed(this, errorCode, closedByPeer = false) }
        return future
    }

    override fun toString(): String = "WearableChannel(id=$channelId, operator=$isOperator, path=$path, open=${!closed})"

    // ---- internal, driven by ChannelManager on the reader thread ----

    internal var onLocalClose: ((WearableChannel) -> Unit)? = null

    internal fun header(requestId: Long) = ChannelDataHeader(
        channelId = channelId,
        fromChannelOperator = isOperator,
        requestId = requestId,
    )

    /** Returns `false` if it was already closed. */
    internal fun markClosed(): Boolean {
        lock.withLock {
            if (closed) return false
            closed = true
            changed.signalAll()
        }
        window?.release(WINDOW_RELEASE_ON_CLOSE)
        return true
    }

    internal fun onInboundData(payload: ByteString?, finalMessage: Boolean, requestId: Long?) {
        if (inputFinished) {
            host.reportError(ProtocolError(ProtocolError.Kind.CHANNEL, "Data after final message on $this", null))
            return
        }
        if (finalMessage) inputFinished = true
        host.notifyListener { it.onChannelData(this, payload?.toByteArray() ?: ByteArray(0), finalMessage) }
        host.sendChannelRequest(
            "",
            ChannelRequest(
                channelDataAckRequest = ChannelDataAckRequest(
                    header_ = header(requestId ?: -1L),
                    finalMessage = finalMessage,
                ),
            ),
        )
    }

    internal fun onInboundAck(requestId: Long?, finalMessage: Boolean) {
        val known = lock.withLock {
            val removed = requestId != null && unacked.remove(requestId)
            if (removed) changed.signalAll()
            removed
        }
        if (!known) {
            host.reportError(ProtocolError(ProtocolError.Kind.CHANNEL, "Ack for unknown request $requestId on $this", null))
            return
        }
        window?.release()
        host.notifyListener { it.onChannelAck(this, requestId!!, finalMessage) }
    }

    private companion object {
        const val WINDOW_RELEASE_ON_CLOSE = 1 shl 20

        fun failed(e: Throwable): CompletableFuture<Unit> = CompletableFuture<Unit>().apply { completeExceptionally(e) }
    }
}

/** Channel table of one connection. Inbound handling runs on the reader thread; opens/closes on any thread. */
internal class ChannelManager(private val host: ChannelHost) {
    private data class Key(val channelId: Long, val operator: Boolean)

    private val channels = ConcurrentHashMap<Key, WearableChannel>()
    private val nextChannelId = AtomicLong(1)

    fun snapshot(): Collection<WearableChannel> = channels.values.toList()

    fun open(path: String, packageName: String, signatureDigest: String?): WearableChannel {
        var id: Long
        do {
            id = nextChannelId.getAndIncrement()
            // Skip ids the peer is using, so peers that ignore fromChannelOperator are not confused either.
        } while (channels.containsKey(Key(id, operator = false)))
        val channel = register(WearableChannel(host, id, isOperator = true, path, packageName, signatureDigest))
        host.sendChannelRequest(
            path,
            ChannelRequest(
                channelControlRequest = ChannelControlRequest(
                    type = ChannelControlType.OPEN,
                    channelId = id,
                    fromChannelOperator = true,
                    packageName = packageName,
                    signatureDigest = signatureDigest,
                    path = path,
                ),
            ),
        )
        return channel
    }

    private fun register(channel: WearableChannel): WearableChannel {
        val key = Key(channel.channelId, channel.isOperator)
        channel.onLocalClose = { channels.remove(key, it) }
        channels[key] = channel
        return channel
    }

    /** Handles `RootMessage.channelRequest`. */
    fun handle(request: Request) {
        val channelRequest = request.request
        if (channelRequest == null) {
            error("channelRequest without a ChannelRequest body")
            return
        }
        var handled = false
        channelRequest.channelControlRequest?.let { handled = true; onControl(it, request) }
        channelRequest.channelDataRequest?.let { data ->
            handled = true
            val header = data.header_
            val channel = resolve(header?.channelId, header?.fromChannelOperator, "data")
            channel?.onInboundData(data.payload, data.finalMessage == true, header?.requestId)
        }
        channelRequest.channelDataAckRequest?.let { ack ->
            handled = true
            val header = ack.header_
            val channel = resolve(header?.channelId, header?.fromChannelOperator, "ack")
            channel?.onInboundAck(header?.requestId, ack.finalMessage == true)
        }
        if (!handled) error("Empty ChannelRequest")
    }

    private fun onControl(control: ChannelControlRequest, request: Request) {
        when (control.type) {
            ChannelControlType.OPEN -> {
                val id = control.channelId
                if (id == null || id <= 0) {
                    error("OPEN with invalid channel id $id")
                    return
                }
                // The opener is the operator; from our side this channel is peer-opened.
                val key = Key(id, operator = false)
                if (channels.containsKey(key)) {
                    error("Duplicate OPEN for peer channel $id")
                    return
                }
                val channel = register(
                    WearableChannel(
                        host,
                        id,
                        isOperator = false,
                        path = control.path ?: request.path ?: "",
                        packageName = control.packageName ?: request.packageName,
                        signatureDigest = control.signatureDigest ?: request.signatureDigest,
                    ),
                )
                host.notifyListener { it.onChannelOpened(channel) }
            }
            ChannelControlType.CLOSE -> {
                val channel = resolve(control.channelId, control.fromChannelOperator, "close") ?: return
                channels.remove(Key(channel.channelId, channel.isOperator), channel)
                if (channel.markClosed()) {
                    host.notifyListener { it.onChannelClosed(channel, control.closeErrorCode, closedByPeer = true) }
                }
            }
            else -> error("Unknown channel control type ${control.type} for channel ${control.channelId}")
        }
    }

    /**
     * Maps an inbound (channelId, fromChannelOperator) to our channel. `fromChannelOperator=true` means the
     * sender opened the channel, i.e. it is one the peer opened. If the flag is missing, or the derived key
     * is unknown (peers like PR #3473 always send `true`), fall back to the other direction.
     */
    private fun resolve(channelId: Long?, senderIsOperator: Boolean?, what: String): WearableChannel? {
        if (channelId == null) {
            error("Channel $what without channel id")
            return null
        }
        val preferred = Key(channelId, operator = senderIsOperator == false)
        val channel = channels[preferred] ?: channels[Key(channelId, !preferred.operator)]
        if (channel == null) error("Channel $what for unknown channel $channelId (fromChannelOperator=$senderIsOperator)")
        return channel
    }

    /** Link went down: close every channel locally (nothing is sent). */
    fun closeAll() {
        for ((key, channel) in channels) {
            channels.remove(key, channel)
            if (channel.markClosed()) host.notifyListener { it.onChannelClosed(channel, null, closedByPeer = false) }
        }
    }

    private fun error(message: String) {
        host.reportError(ProtocolError(ProtocolError.Kind.CHANNEL, message, null))
    }
}
