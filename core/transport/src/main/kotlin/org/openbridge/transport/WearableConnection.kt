/*
 * SPDX-FileCopyrightText: 2015, microG Project Team
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Ported from microg/Wearable WearableConnection.java (run loop, writeMessage) and
 * ServerMessageListener.java (hello), with the handshake/RPC/asset behaviour of microG GmsCore
 * MessageHandler.java and WearableImpl.java. Modified by OpenBridge contributors, 2026:
 * - single writer thread: frames are never interleaved (upstream wrote from any thread without a lock);
 * - malformed input is reported and skipped instead of ending the session;
 * - role-driven hello order, sync table, heartbeats, RPCs, assets and acknowledged channels in one place.
 */

package org.openbridge.transport

import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.openbridge.transport.proto.AckAsset
import org.openbridge.transport.proto.AccountMatch
import org.openbridge.transport.proto.AccountMatch.Operation
import org.openbridge.transport.proto.AppKey
import org.openbridge.transport.proto.AppKeys
import org.openbridge.transport.proto.ChannelRequest
import org.openbridge.transport.proto.Connect
import org.openbridge.transport.proto.ControlMessage
import org.openbridge.transport.proto.FetchAsset
import org.openbridge.transport.proto.FilePiece
import org.openbridge.transport.proto.Heartbeat
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetAsset
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart
import org.openbridge.transport.proto.SyncTableEntry
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** No inbound traffic within [TransportConfig.peerTimeoutMillis]. */
public class PeerTimeoutException(message: String) : IOException(message)

/** The peers disagree about whether this is a phone transfer. */
public class MigrationModeMismatchException(message: String) : IOException(message)

/**
 * The peer answered a phone-switching connection with something other than the expected step (accounts
 * that do not match, a cancellation, an error). Unlike a link that simply closes, repeating the same
 * exchange cannot change the answer.
 */
public class TransferRefusedException(message: String) : IOException(message)

/**
 * The data-layer session engine. Owns one reader thread (decode + dispatch, in wire order) and one writer
 * thread (the only code that touches the link's output). See [TransportConnection] for the API contract.
 */
public class WearableConnection(
    private val link: FrameLink,
    override val config: TransportConfig,
    private val listener: TransportListener,
) : TransportConnection {

    private class Outbound(val frames: List<ByteArray>, val future: CompletableFuture<Unit>) {
        val bytes: Int = frames.sumOf { it.size }
    }

    private enum class TransferStage { CONNECT, ACCOUNTS, CONFIRMATION, SYNC }

    private val stateRef = AtomicReference(ConnectionState.NEW)
    private val log = config.logger
    private val encoder = PieceEncoder(config.maxOutboundPieceSize)
    private val assemblyBudget = AssemblyBudget(
        config.maxIncompleteAssemblyBytes,
        config.maxIncompleteAssemblies,
    ) { id -> reportError(ProtocolError(ProtocolError.Kind.MESSAGE_TOO_LARGE, "Dropped oldest incomplete assembly $id", null)) }
    private val assembler = PieceAssembler(config.maxMessageSize, assemblyBudget) { reportError(it) }
    private val assets = AssetAssembler(config.maxAssetSize, assemblyBudget)
    private val queue = ArrayBlockingQueue<Outbound>(config.maxOutboundBatches)
    private val queueMonitor = Object()
    private var queuedBytes = 0
    private val poison = Outbound(emptyList(), CompletableFuture())
    private val heartbeatFrames = encoder.encode(RootMessage(heartbeat = Heartbeat()))
    /** Used only without [TransportConfig.rpcSequence]: microG's counter, from 1 on each connection. */
    private val rpcRequestIds = AtomicInteger(0)
    private val channelRequestIds = AtomicInteger(0)
    private val connectSent = AtomicBoolean(false)
    private val terminated = CountDownLatch(3) // reader exit, writer exit, shutdown done
    private var transferStage = config.transferAccounts?.let { TransferStage.CONNECT }

    @Volatile private var writerDone = false

    @Volatile private var readerThread: Thread? = null

    @Volatile private var lastReceivedNanos = System.nanoTime()

    @Volatile private var lastSentNanos = System.nanoTime()

    @Volatile override var remoteConnect: Connect? = null
        private set

    @Volatile override var remoteSyncStart: SyncStart? = null
        private set

    private val host = object : ChannelHost {
        override val connection: TransportConnection get() = this@WearableConnection
        override val config: TransportConfig get() = this@WearableConnection.config
        override fun isReaderThread(): Boolean = Thread.currentThread() === readerThread
        override fun sendChannelRequest(
            request: ChannelRequest,
            packageName: String?,
            signatureDigest: String?,
        ): CompletableFuture<Unit> = send(
            RootMessage(
                channelRequest = Request(
                    requestId = config.rpcSequence?.nextRequestId() ?: channelRequestIds.incrementAndGet(),
                    // Required on a stock peer, like the next four: present even when empty.
                    packageName = packageName ?: "",
                    signatureDigest = signatureDigest ?: "",
                    targetNodeId = peerNodeId,
                    // The stock watch requires this field even when its value is zero.
                    unknown5 = 0,
                    path = "",
                    request = request,
                    priority = REQUEST_PRIORITY_NORMAL,
                    // Zero makes the peer deliver the request at once, out of its reordering queue.
                    generation = 0,
                    sourceNodeId = localNodeId,
                ),
            ),
        )
        override fun notifyListener(block: (TransportListener) -> Unit) = callListener(block)
        override fun reportError(error: ProtocolError) = this@WearableConnection.reportError(error)
    }

    private val channelManager = ChannelManager(host)

    override val role: ConnectionRole get() = config.role
    override val state: ConnectionState get() = stateRef.get()
    override val channels: Collection<WearableChannel> get() = channelManager.snapshot()

    override fun start() {
        check(stateRef.compareAndSet(ConnectionState.NEW, ConnectionState.HANDSHAKING)) { "Connection already started (state=$state)" }
        val now = System.nanoTime()
        lastReceivedNanos = now
        lastSentNanos = now
        val name = config.localNodeId
        Thread(::writeLoop, "wear-writer-$name").apply { isDaemon = true }.start()
        if (config.sendConnectOnStart) sendConnect()
        val reader = Thread(::readLoop, "wear-reader-$name").apply { isDaemon = true }
        readerThread = reader
        reader.start()
    }

    // ------------------------------------------------------------------ sending

    override fun send(message: RootMessage): CompletableFuture<Unit> = enqueue(encoder.encode(message))

    private fun enqueue(frames: List<ByteArray>): CompletableFuture<Unit> {
        val future = CompletableFuture<Unit>()
        if (state == ConnectionState.CLOSED) {
            future.completeExceptionally(ConnectionClosedException("Connection is closed"))
            return future
        }
        val item = Outbound(frames, future)
        synchronized(queueMonitor) {
            while (state != ConnectionState.CLOSED && !writerDone &&
                ((queuedBytes + item.bytes > config.maxOutboundBytes && queuedBytes > 0) || queue.remainingCapacity() == 0)
            ) {
                queueMonitor.wait()
            }
            if (state == ConnectionState.CLOSED || writerDone) {
                future.completeExceptionally(ConnectionClosedException("Connection closed before write"))
                return future
            }
            queue.put(item)
            queuedBytes += item.bytes
        }
        if (writerDone) drainAndFail() // lost the race with shutdown: never leave a future pending
        return future
    }

    override fun sendHeartbeat(): CompletableFuture<Unit> = enqueue(heartbeatFrames)

    override fun sendRpc(
        path: String,
        data: ByteArray,
        packageName: String,
        signatureDigest: String?,
        targetNodeId: String?,
    ): SentRpc {
        val sequence = config.rpcSequence
        val request = Request(
            requestId = sequence?.nextRequestId() ?: rpcRequestIds.incrementAndGet(),
            packageName = packageName,
            signatureDigest = signatureDigest,
            targetNodeId = targetNodeId ?: peerNodeId,
            // The stock watch requires this field even when its value is zero.
            unknown5 = 0,
            path = path,
            rawData = data.toByteString(),
            sourceNodeId = localNodeId,
            generation = sequence?.generation ?: config.rpcGeneration,
        )
        return SentRpc(request, send(RootMessage(rpcRequest = request)))
    }

    override fun sendDataItem(item: SetDataItem): CompletableFuture<Unit> = send(RootMessage(setDataItem = item))

    override fun sendAsset(data: ByteArray, appKeys: List<AppKey>): AssetTransfer {
        val digest = Digests.calculateDigest(data)
        val announce = RootMessage(setAsset = SetAsset(digest = digest, appkeys = AppKeys(appKeys)), hasAsset = true)
        val fileName = Digests.calculateDigest(announce.encode())
        send(announce)
        val pieceSize = config.assetPieceSize
        var offset = 0
        var last: CompletableFuture<Unit>
        do {
            val end = minOf(data.size, offset + pieceSize)
            val isFinal = end == data.size
            last = send(
                RootMessage(
                    filePiece = FilePiece(
                        fileName = fileName,
                        finalPiece = isFinal,
                        piece = if (end > offset) data.toByteString(offset, end - offset) else ByteString.EMPTY,
                        digest = if (isFinal) digest else null,
                    ),
                ),
            )
            offset = end
        } while (offset < data.size)
        return AssetTransfer(digest, fileName, last)
    }

    override fun sendAckAsset(digest: String): CompletableFuture<Unit> = send(RootMessage(ackAsset = AckAsset(digest = digest)))

    override fun sendFetchAsset(fetchAsset: FetchAsset): CompletableFuture<Unit> = send(RootMessage(fetchAsset = fetchAsset))

    override fun openChannel(path: String, packageName: String, signatureDigest: String?): WearableChannel {
        check(state != ConnectionState.CLOSED) { "Connection is closed" }
        return channelManager.open(path, packageName, signatureDigest)
    }

    private fun sendConnect() {
        if (connectSent.compareAndSet(false, true)) send(RootMessage(connect = config.localConnect))
    }

    private fun buildSyncStart(peerId: String?): SyncStart {
        val table = ArrayList<SyncTableEntry>(3)
        config.cloudSeqId?.let { table += SyncTableEntry(key = "cloud", value_ = it) }
        table += SyncTableEntry(key = localNodeId, value_ = config.seqIds.currentSeqId(localNodeId))
        if (!peerId.isNullOrEmpty() && peerId != localNodeId) {
            table += SyncTableEntry(key = peerId, value_ = config.seqIds.currentSeqId(peerId))
        }
        return SyncStart(receivedSeqId = -1L, syncTable = table, version = config.syncStartVersion)
    }

    // ------------------------------------------------------------------ reader thread

    private fun readLoop() {
        var cause: Throwable? = null
        try {
            while (state != ConnectionState.CLOSED) {
                val frame = link.readFrame()
                lastReceivedNanos = System.nanoTime()
                when (frame) {
                    is Frame.Oversized -> reportError(
                        ProtocolError(ProtocolError.Kind.OVERSIZED_FRAME, "Skipped ${frame.length}-byte frame (limit ${config.maxFrameSize})", null),
                    )
                    is Frame.Data -> assembler.accept(frame.bytes)?.let(::dispatch)
                }
            }
        } catch (e: IOException) {
            cause = e
        } catch (e: RuntimeException) {
            log.log(TransportLogger.Level.WARN, "Reader loop crashed", e)
            cause = e
        } finally {
            shutdown(cause ?: EOFException("Reader stopped"))
            terminated.countDown()
        }
    }

    /** Typed dispatch, in the field order of upstream MessageListener.onMessage. */
    private fun dispatch(message: RootMessage) {
        if (transferStage != null) {
            when {
                message.connect != null && transferStage == TransferStage.CONNECT -> onConnect(message.connect)
                message.controlMessage != null -> onTransferControl(message.controlMessage)
                message.syncStart != null && transferStage == TransferStage.SYNC -> {
                    transferStage = null
                    remoteSyncStart = message.syncStart
                    completeHandshake(checkNotNull(remoteConnect))
                }
            }
            if (transferStage != null) return
        }
        callListener { it.onMessage(this, message) }
        val setAsset = message.setAsset
        val ackAsset = message.ackAsset
        val fetchAsset = message.fetchAsset
        val connect = message.connect
        val syncStart = message.syncStart
        val setDataItem = message.setDataItem
        val rpcRequest = message.rpcRequest
        val filePiece = message.filePiece
        val channelRequest = message.channelRequest
        when {
            setAsset != null -> callListener { it.onSetAsset(this, setAsset, message.hasAsset == true) }
            ackAsset != null -> callListener { it.onAckAsset(this, ackAsset) }
            fetchAsset != null -> callListener { it.onFetchAsset(this, fetchAsset) }
            connect != null -> onConnect(connect)
            syncStart != null -> {
                remoteSyncStart = syncStart
                callListener { it.onSyncStart(this, syncStart) }
            }
            setDataItem != null -> callListener { it.onDataItem(this, setDataItem) }
            rpcRequest != null -> onRpcRequest(rpcRequest)
            message.heartbeat != null -> callListener { it.onHeartbeat(this) }
            filePiece != null -> onFilePiece(filePiece)
            channelRequest != null -> channelManager.handle(channelRequest)
            else -> callListener { it.onUnknownMessage(this, message) }
        }
    }

    /** ServerMessageListener.onConnect + MessageHandler.onConnect. */
    private fun onConnect(connect: Connect) {
        val remoteMigrating = connect.isMigrating == true
        if (remoteMigrating != (config.localConnect.isMigrating == true)) {
            val reason = if (remoteMigrating) "Peer is in phone transfer mode" else "Peer is not in phone transfer mode"
            throw MigrationModeMismatchException(reason)
        }
        remoteConnect = connect
        sendConnect() // watch role: our hello goes out only now
        if (transferStage != null) {
            transferStage = TransferStage.ACCOUNTS
            log.log(TransportLogger.Level.INFO, "Phone transfer hello accepted. Checking watch accounts.", null)
            sendAccountMatch(Operation.GET_ACCOUNTS)
            return
        }
        completeHandshake(connect)
    }

    private fun onTransferControl(control: ControlMessage) {
        if (control.type != ACCOUNT_MATCHING) {
            throw TransferRefusedException("Watch ended the phone transfer before data sync")
        }
        val match = control.accountMatch ?: throw TransferRefusedException("Watch sent an incomplete account check")
        when {
            transferStage == TransferStage.ACCOUNTS && match.operation == Operation.ACCOUNTS_RESPONSE -> {
                val expected = checkNotNull(config.transferAccounts)
                if (match.accounts.isEmpty() || match.accounts.any { it.name !in expected }) {
                    throw TransferRefusedException("The entered accounts do not match all accounts on the watch")
                }
                transferStage = TransferStage.CONFIRMATION
                // In the stock exchange an empty removal list keeps every watch account.
                sendAccountMatch(Operation.REMOVE_ACCOUNTS)
            }
            transferStage == TransferStage.CONFIRMATION && match.operation == Operation.REMOVE_ACCOUNTS_CONFIRM -> {
                transferStage = TransferStage.SYNC
                log.log(TransportLogger.Level.INFO, "Watch confirmed account matching. Waiting for data sync.", null)
            }
            else -> throw TransferRefusedException("Watch rejected or interrupted the phone transfer")
        }
    }

    private fun sendAccountMatch(operation: Operation) {
        send(RootMessage(controlMessage = ControlMessage(ACCOUNT_MATCHING, AccountMatch(operation))))
    }

    private fun completeHandshake(connect: Connect) {
        if (config.sendSyncStart) {
            send(RootMessage(syncStart = buildSyncStart(connect.id)))
            if (config.heartbeatAfterHandshake) sendHeartbeat()
        }
        stateRef.compareAndSet(ConnectionState.HANDSHAKING, ConnectionState.ESTABLISHED)
        callListener { it.onHandshakeComplete(this, connect) }
    }

    /** MessageHandler.onRpcRequest: deliver if addressed to us, then answer with a heartbeat. */
    private fun onRpcRequest(request: Request) {
        val target = request.targetNodeId
        if (target.isNullOrEmpty() || target == localNodeId) {
            callListener { it.onRpcRequest(this, request) }
        } else {
            callListener { it.onUnroutableRpc(this, request) }
        }
        if (config.heartbeatAfterRpc) sendHeartbeat()
    }

    private fun onFilePiece(piece: FilePiece) {
        callListener { it.onFilePiece(this, piece) }
        if (!config.assembleAssets) return
        when (val result = assets.accept(piece)) {
            is AssetAssembler.Result.Pending -> Unit
            is AssetAssembler.Result.Failed -> reportError(ProtocolError(ProtocolError.Kind.ASSET, result.message, null))
            is AssetAssembler.Result.Complete -> {
                sendAckAsset(result.digest)
                callListener { it.onAssetReceived(this, result.digest, result.data) }
            }
        }
    }

    private fun callListener(block: (TransportListener) -> Unit) {
        try {
            block(listener)
        } catch (e: Exception) {
            reportError(ProtocolError(ProtocolError.Kind.LISTENER_FAILURE, "Listener threw: $e", e))
        }
    }

    private fun reportError(error: ProtocolError) {
        log.log(TransportLogger.Level.WARN, "${error.kind}: ${error.message}", error.cause)
        try {
            listener.onProtocolError(this, error)
        } catch (e: Exception) {
            log.log(TransportLogger.Level.WARN, "onProtocolError threw", e)
        }
    }

    // ------------------------------------------------------------------ writer thread

    private fun writeLoop() {
        try {
            while (true) {
                val item = nextOutbound() ?: continue
                if (item === poison) break
                releaseQueued(item)
                try {
                    link.writeFrames(item.frames)
                    lastSentNanos = System.nanoTime()
                    item.future.complete(Unit)
                } catch (e: IOException) {
                    item.future.completeExceptionally(e)
                    shutdown(e)
                    break
                }
            }
        } catch (e: InterruptedException) {
            shutdown(ConnectionClosedException("Writer interrupted"))
        } finally {
            writerDone = true
            drainAndFail()
            terminated.countDown()
        }
    }

    /** Next queued item, or a heartbeat / timeout action when the configured timers fire. */
    private fun nextOutbound(): Outbound? {
        val heartbeat = config.heartbeatIntervalMillis
        val peerTimeout = config.peerTimeoutMillis
        if (heartbeat == null && peerTimeout == null) return queue.take()
        val now = System.nanoTime()
        var waitNanos = Long.MAX_VALUE
        if (peerTimeout != null) {
            val deadline = lastReceivedNanos + TimeUnit.MILLISECONDS.toNanos(peerTimeout)
            if (now - deadline >= 0) {
                shutdown(PeerTimeoutException("Nothing received for $peerTimeout ms"))
                return poison
            }
            waitNanos = minOf(waitNanos, deadline - now)
        }
        if (heartbeat != null) {
            val interval = TimeUnit.MILLISECONDS.toNanos(heartbeat)
            if (state == ConnectionState.ESTABLISHED) {
                val due = lastSentNanos + interval
                if (now - due >= 0 && queue.isEmpty()) return Outbound(heartbeatFrames, CompletableFuture())
                waitNanos = minOf(waitNanos, maxOf(due - now, 1L))
            } else {
                waitNanos = minOf(waitNanos, interval)
            }
        }
        return queue.poll(waitNanos, TimeUnit.NANOSECONDS)
    }

    private fun drainAndFail() {
        synchronized(queueMonitor) {
            while (true) {
                val item = queue.poll() ?: break
                queuedBytes -= item.bytes
                if (item !== poison) item.future.completeExceptionally(ConnectionClosedException("Connection closed before write"))
            }
            queueMonitor.notifyAll()
        }
    }

    private fun releaseQueued(item: Outbound) {
        synchronized(queueMonitor) {
            queuedBytes -= item.bytes
            queueMonitor.notifyAll()
        }
    }

    // ------------------------------------------------------------------ teardown

    override fun close() {
        shutdown(null)
    }

    private fun shutdown(cause: Throwable?) {
        val previous = stateRef.getAndSet(ConnectionState.CLOSED)
        if (previous == ConnectionState.CLOSED) return
        if (cause != null) log.log(TransportLogger.Level.INFO, "Connection closed: $cause", null)
        synchronized(queueMonitor) {
            if (!queue.offer(poison)) {
                while (true) {
                    val item = queue.poll() ?: break
                    queuedBytes -= item.bytes
                    item.future.completeExceptionally(ConnectionClosedException("Connection closed before write"))
                }
                queue.offer(poison)
            }
            queueMonitor.notifyAll()
        }
        try {
            link.close()
        } catch (e: IOException) {
            log.log(TransportLogger.Level.DEBUG, "Error closing link", e)
        }
        if (previous == ConnectionState.NEW) {
            // Threads were never started.
            writerDone = true
            drainAndFail()
            terminated.countDown()
            terminated.countDown()
        }
        channelManager.closeAll()
        try {
            listener.onDisconnected(this, cause)
        } catch (e: Exception) {
            log.log(TransportLogger.Level.WARN, "onDisconnected threw", e)
        }
        terminated.countDown()
    }

    override fun awaitClosed(timeout: Long, unit: TimeUnit): Boolean = terminated.await(timeout, unit)

    override fun toString(): String = "WearableConnection(role=$role, local=$localNodeId, peer=$peerNodeId, state=$state)"

    public companion object {
        private const val ACCOUNT_MATCHING = 5

        /** `Request.priority` of a stock node for ordinary work (1; 2 is high). */
        public const val REQUEST_PRIORITY_NORMAL: Int = 1

        /** A connection framed over [socket] (the upstream `SocketWearableConnection`). Call [start] next. */
        @JvmStatic
        @Throws(IOException::class)
        public fun overSocket(socket: Socket, config: TransportConfig, listener: TransportListener): WearableConnection =
            WearableConnection(
                StreamFrameLink.forSocket(socket, config.maxFrameSize, config.maxSkippableFrameSize),
                config,
                listener,
            )
    }
}
