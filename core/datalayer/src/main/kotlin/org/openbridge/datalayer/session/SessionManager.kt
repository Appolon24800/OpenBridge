// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openbridge.transport.MigrationModeMismatchException
import org.openbridge.transport.RpcSequence
import org.openbridge.transport.SeqIdProvider
import org.openbridge.transport.TransferRefusedException
import org.openbridge.transport.StreamFrameLink
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.TransportLogger
import org.openbridge.transport.TransportLogger.Level
import org.openbridge.transport.WearableConnection
import org.openbridge.transport.proto.Connect
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns the phone-role data-layer session with one watch: opens a link through a [StreamPairFactory],
 * runs a core/transport [WearableConnection] in PHONE role over it, reconnects with exponential backoff,
 * and closes gracefully. Pure JVM (no Android imports).
 *
 * Threading: one worker thread per [connect] call runs the attempt loop. [state] may be collected from
 * any thread. [handshake] and [reconnect] are read at the start of every attempt, so changes apply on the
 * next (re)connect.
 *
 * Disconnect: [disconnect] sends a channel CLOSE for every open channel (core/transport `WearableChannel.close`),
 * waits up to [gracefulCloseTimeoutMillis] for those frames to be written, then closes the connection, which
 * closes the socket. The data layer has no "goodbye" message (handshake-sequence.md §3).
 *
 * Phone switching ([connect] with accounts): a refused exchange ends the run, and so does a link that
 * closes before the peer's `Connect`. A link the peer closes after its `Connect`, before the sync, gets one
 * more attempt with the same accounts. The Galaxy Watch6 Classic drops a first connection that way
 * (2026-11-28, 23:22).
 */
public class SessionManager(
    private val identity: () -> NodeIdentity,
    @Volatile public var handshake: HandshakeConfig = HandshakeConfig(),
    @Volatile public var reconnect: ReconnectPolicy = ReconnectPolicy(),
    private val seqIds: SeqIdProvider = SeqIdProvider { 0L },
    /** Numbers the RPCs of every session; null is microG's counter from 1 on each connection. A stock watch needs a sequence ([RpcSequence]). */
    private val rpcSequence: RpcSequence? = null,
    /** Upper-layer callbacks (data layer engine, tests). Called on the transport threads. */
    private val listener: TransportListener = object : TransportListener {},
    private val logger: TransportLogger = TransportLogger.NONE,
    private val gracefulCloseTimeoutMillis: Long = 2_000,
) {
    private val lock = Any()
    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    private val frameListeners = CopyOnWriteArrayList<FrameListener>()
    private val sessionCounter = AtomicInteger()
    private var currentRun: Run? = null

    /** Current session state. */
    public val state: StateFlow<SessionState> = _state.asStateFlow()

    /** The live transport connection (handshaking or established), if any. */
    @Volatile public var connection: TransportConnection? = null
        private set

    /** Receives every frame sent and received, in every session. */
    public fun addFrameListener(listener: FrameListener) {
        frameListeners += listener
    }

    public fun removeFrameListener(listener: FrameListener) {
        frameListeners -= listener
    }

    /**
     * Starts connecting through [factory] and keeps the session up until [disconnect]. Returns false (and
     * does nothing) if a session is already running.
     * Set [retryBeforeFirstHandshake] to false to require a new manual attempt if the first handshake fails.
     */
    public fun connect(
        factory: StreamPairFactory,
        transferAccounts: Set<String>? = null,
        retryBeforeFirstHandshake: Boolean = true,
    ): Boolean {
        val run = synchronized(lock) {
            if (currentRun != null) return false
            // Published before returning, so a caller that observes [state] right after connect() never sees a
            // stale Idle/Failed from the previous run.
            _state.value = SessionState.Connecting(factory.description, 1, SessionState.Phase.LINK, sessionCounter.get() + 1)
            Run(factory, transferAccounts?.toSet(), retryBeforeFirstHandshake).also { currentRun = it }
        }
        run.thread = Thread({ runLoop(run) }, "openbridge-session").apply {
            isDaemon = true
        }
        run.thread!!.start()
        return true
    }

    /**
     * Stops the session: aborts a pending connect or backoff, or closes an established session gracefully.
     * Blocks up to [awaitMillis] for the worker to finish (pass 0 to not wait; never blocks the worker
     * thread itself). The state becomes [SessionState.Idle] when the worker has finished. Also clears a
     * [SessionState.Failed] state.
     */
    public fun disconnect(awaitMillis: Long = gracefulCloseTimeoutMillis + 1_000) {
        val run = synchronized(lock) { currentRun }
        if (run == null) {
            synchronized(lock) { if (currentRun == null && _state.value is SessionState.Failed) _state.value = SessionState.Idle }
            return
        }
        run.requestStop()
        val worker = run.thread
        if (awaitMillis > 0 && worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join(awaitMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (worker == null || !worker.isAlive) {
            finish(run, SessionState.Idle)
        }
    }

    // ------------------------------------------------------------------ worker

    private class Run(
        val factory: StreamPairFactory,
        var transferAccounts: Set<String>?,
        val retryBeforeFirstHandshake: Boolean,
    ) {
        val startedWithTransfer = transferAccounts != null

        @Volatile var thread: Thread? = null

        @Volatile var stopped = false
        val stopSignal = CountDownLatch(1)

        /** Set once a dropped phone-switching connection has been repeated, so it happens at most once. */
        @Volatile var transferRetried = false

        @Volatile var events: LinkedBlockingQueue<Event>? = null

        fun requestStop() {
            stopped = true
            stopSignal.countDown()
            events?.offer(Event.Stop)
            try {
                factory.cancel()
            } catch (_: RuntimeException) {
            }
        }
    }

    private sealed interface Event {
        data class Handshake(val remote: Connect) : Event
        data class Disconnected(val cause: Throwable?, val atNanos: Long) : Event
        data object Stop : Event
    }

    private sealed interface Outcome {
        data object Stopped : Outcome

        data class Fatal(val reason: String, val cause: Throwable?) : Outcome

        /**
         * [establishedMillis] is set once the handshake completed. [peerConnected] is true when the peer's
         * `Connect` had arrived and the link then closed by itself, not because the peer refused the exchange.
         */
        data class Dropped(
            val reason: String,
            val cause: Throwable?,
            val establishedMillis: Long? = null,
            val peerConnected: Boolean = false,
        ) : Outcome
    }

    private fun runLoop(run: Run) {
        val target = run.factory.description
        var failures = 0
        var attempt = 0
        var finalState: SessionState = SessionState.Idle
        try {
            while (!run.stopped) {
                attempt++
                val outcome = runAttempt(run, target, attempt)
                if (outcome is Outcome.Stopped || run.stopped) break
                if (outcome is Outcome.Fatal) {
                    log(Level.WARN, "Session failed: ${outcome.reason}", outcome.cause)
                    finalState = SessionState.Failed(target, outcome.reason, outcome.cause)
                    break
                }
                outcome as Outcome.Dropped
                log(Level.INFO, outcome.reason, outcome.cause)
                val repeatTransfer = run.transferAccounts != null && outcome.peerConnected && !run.transferRetried
                if (run.transferAccounts != null && !repeatTransfer) {
                    finalState = SessionState.Failed(target, outcome.reason, outcome.cause)
                    break
                }
                if (repeatTransfer) {
                    run.transferRetried = true
                    log(Level.INFO, "The watch closed the phone-switching connection before the sync. Trying once more.", null)
                }
                if (attempt == 1 && outcome.establishedMillis == null && !run.retryBeforeFirstHandshake && !repeatTransfer) {
                    finalState = SessionState.Failed(
                        target,
                        "${outcome.reason}. The first connection attempt ended.",
                        outcome.cause,
                    )
                    break
                }
                if ((outcome.establishedMillis ?: 0) >= STABLE_SESSION_MILLIS) failures = 0
                failures++
                val policy = reconnect
                val max = policy.maxAttempts
                if (!policy.enabled) {
                    finalState = SessionState.Failed(target, "${outcome.reason} (reconnect disabled)", outcome.cause)
                    break
                }
                if (max != null && failures >= max) {
                    finalState = SessionState.Failed(target, "${outcome.reason} (gave up after $failures attempt(s))", outcome.cause)
                    break
                }
                val delay = policy.delayAfter(failures)
                setState(run, SessionState.Reconnecting(target, attempt + 1, delay, outcome.reason))
                log(Level.INFO, "Reconnecting to $target in $delay ms (attempt ${attempt + 1})", null)
                if (delay > 0 && run.stopSignal.await(delay, TimeUnit.MILLISECONDS)) break
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: RuntimeException) {
            log(Level.WARN, "Session worker crashed", e)
            finalState = SessionState.Failed(target, "internal error: $e", e)
        } finally {
            finish(run, if (run.stopped) SessionState.Idle else finalState)
        }
    }

    private fun runAttempt(run: Run, target: String, attempt: Int): Outcome {
        val session = sessionCounter.incrementAndGet()
        setState(run, SessionState.Connecting(target, attempt, SessionState.Phase.LINK, session))
        log(Level.INFO, "Connecting to $target (attempt $attempt, session s$session)", null)

        val transferAccounts = run.transferAccounts
        val attemptHandshake = if (run.startedWithTransfer) {
            handshake.copy(isMigrating = transferAccounts != null)
        } else handshake
        val config = try {
            attemptHandshake.toTransportConfig(identity(), seqIds, logger, rpcSequence).copy(transferAccounts = transferAccounts)
        } catch (e: IllegalArgumentException) {
            return Outcome.Fatal("invalid handshake/identity config: ${e.message}", e)
        }
        val pair = try {
            run.factory.open()
        } catch (e: IOException) {
            return if (run.stopped) Outcome.Stopped else Outcome.Dropped("Connect to $target failed: ${e.message}", e)
        } catch (e: SecurityException) {
            return Outcome.Fatal("permission denied: ${e.message}", e)
        } catch (e: RuntimeException) {
            return Outcome.Fatal("cannot open link: $e", e)
        }
        if (run.stopped) {
            closeQuietly(pair)
            return Outcome.Stopped
        }

        val events = LinkedBlockingQueue<Event>()
        run.events = events
        if (run.stopped) events.offer(Event.Stop)
        val stream = StreamFrameLink(pair.input, pair.output, pair.closeable, config.maxFrameSize, config.maxSkippableFrameSize)
        // The watch's account response contains names and may include account identifiers.
        val link = if (transferAccounts == null) TappedFrameLink(stream, session, ::dispatchFrame) else stream
        val conn = WearableConnection(link, config, SessionListener(listener, events))
        connection = conn
        try {
            conn.start()
            log(Level.INFO, "Link open to ${pair.label}; sent Connect as node ${config.localNodeId}", null)
            setState(run, SessionState.Connecting(target, attempt, SessionState.Phase.HANDSHAKE, session))

            // Phase 1: wait for the peer's Connect.
            val timeout = attemptHandshake.handshakeTimeoutMillis
            val deadline = timeout?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
            var remote: Connect? = null
            while (remote == null) {
                if (run.stopped) return stopGracefully(conn)
                val waitMs = if (deadline == null) POLL_MS else minOf(POLL_MS, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))
                if (deadline != null && waitMs <= 0) {
                    conn.close()
                    val reason = if (transferAccounts != null && conn.remoteConnect != null) {
                        "Phone transfer did not reach data sync within $timeout ms"
                    } else "No Connect from the peer within $timeout ms"
                    return Outcome.Dropped(reason, null)
                }
                when (val event = events.poll(waitMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)) {
                    null -> Unit
                    is Event.Handshake -> remote = event.remote
                    is Event.Disconnected -> {
                        val cause = event.cause
                        if (cause is MigrationModeMismatchException) {
                            return Outcome.Fatal(cause.message ?: "Phone transfer mode mismatch", cause)
                        }
                        return Outcome.Dropped(
                            if (cause is TransferRefusedException) cause.message ?: "Phone transfer refused" else
                                "Link closed during handshake: ${describe(cause)}",
                            cause,
                            peerConnected = conn.remoteConnect != null && cause !is TransferRefusedException,
                        )
                    }
                    Event.Stop -> return stopGracefully(conn)
                }
            }
            run.transferAccounts = null
            val establishedAt = System.nanoTime()
            setState(run, SessionState.Connected(target, session, remote.id, remote))
            log(Level.INFO, "Handshake complete with node ${remote.id} (\"${remote.name}\")", null)

            // Phase 2: established until the link drops or we are told to stop. The thread sleeps until
            // an event arrives; requestStop() puts Event.Stop in the queue (after setting `stopped`, and
            // this run set `events` before reading `stopped`), so no timed wake-up is needed.
            while (true) {
                if (run.stopped) return stopGracefully(conn)
                when (val event = events.take()) {
                    is Event.Handshake -> Unit
                    is Event.Disconnected -> return Outcome.Dropped(
                        "Link lost: ${describe(event.cause)}",
                        event.cause,
                        TimeUnit.NANOSECONDS.toMillis(event.atNanos - establishedAt),
                    )
                    Event.Stop -> return stopGracefully(conn)
                }
            }
        } finally {
            run.events = null
            connection = null
            conn.close()
        }
    }

    private fun stopGracefully(conn: TransportConnection): Outcome {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(gracefulCloseTimeoutMillis)
        val open = conn.channels.filter { it.isOpen }
        if (open.isNotEmpty()) log(Level.INFO, "Closing ${open.size} open channel(s)", null)
        val writes = open.mapNotNull { channel ->
            try {
                channel.close(errorCode = 0)
            } catch (e: RuntimeException) {
                null
            }
        }
        for (write in writes) {
            val left = deadline - System.nanoTime()
            if (left <= 0) break
            try {
                write.get(left, TimeUnit.NANOSECONDS)
            } catch (_: Exception) {
                // Already closed, link gone, or timed out: closing the socket below is all we can do.
            }
        }
        conn.close()
        conn.awaitClosed(maxOf(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        log(Level.INFO, "Session closed", null)
        return Outcome.Stopped
    }

    /** Sets [state] only while [run] is the current run (a stale worker never overwrites a newer session). */
    private fun setState(run: Run, state: SessionState) {
        synchronized(lock) {
            if (currentRun === run) _state.value = state
        }
    }

    private fun finish(run: Run, state: SessionState) {
        synchronized(lock) {
            if (currentRun === run) {
                currentRun = null
                _state.value = state
            }
        }
    }

    private fun dispatchFrame(event: FrameEvent) {
        for (l in frameListeners) {
            try {
                l.onFrame(event)
            } catch (e: RuntimeException) {
                log(Level.WARN, "Frame listener threw", e)
            }
        }
    }

    private fun log(level: Level, message: String, error: Throwable?) {
        try {
            logger.log(level, message, error)
        } catch (_: RuntimeException) {
        }
    }

    private fun describe(cause: Throwable?): String = when (cause) {
        null -> "closed locally"
        else -> cause.message?.let { "${cause.javaClass.simpleName}: $it" } ?: cause.javaClass.simpleName
    }

    private fun closeQuietly(pair: StreamPair) {
        try {
            pair.close()
        } catch (_: IOException) {
        }
    }

    /** Forwards everything to the upper layer and feeds the worker's event queue. */
    private class SessionListener(
        private val delegate: TransportListener,
        private val events: LinkedBlockingQueue<Event>,
    ) : TransportListener by delegate {
        override fun onHandshakeComplete(connection: TransportConnection, remote: Connect) {
            events.offer(Event.Handshake(remote))
            delegate.onHandshakeComplete(connection, remote)
        }

        override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
            events.offer(Event.Disconnected(cause, System.nanoTime()))
            delegate.onDisconnected(connection, cause)
        }
    }

    private companion object {
        const val STABLE_SESSION_MILLIS = 10_000L
        const val POLL_MS = 250L
    }
}
