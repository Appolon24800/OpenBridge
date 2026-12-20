// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import java.io.IOException
import java.util.UUID

/** Service UUIDs used on the RFCOMM link to the watch (docs/protocol/bt-surfaces.md §1). */
public object WearUuids {
    /**
     * Wear OS data layer: the watch holds this SDP record and the phone connects as client
     * (bt-surfaces.md §1 row 1, §6 MUST).
     */
    public val DATA_LAYER: UUID = UUID.fromString("5e8945b0-9525-11e3-a5e2-0800200c9a66")
}

/** Opens a not-yet-connected RFCOMM stream to [address] for [uuid]. */
public fun interface RfcommOpener {
    @Throws(IOException::class)
    public fun open(address: String, uuid: UUID, secure: Boolean): PendingRfcomm
}

/**
 * How [RfcommClient.connect] retries. A round tries the secure (authenticated, bonded) socket first and,
 * if [insecureFallback] is set, then the insecure one. Between rounds it sleeps
 * `initialBackoffMillis * 2^(round-1)`, capped at [maxBackoffMillis].
 */
public data class RfcommConnectPolicy(
    val maxAttempts: Int = 3,
    val initialBackoffMillis: Long = 500,
    val maxBackoffMillis: Long = 4_000,
    val insecureFallback: Boolean = false,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
        require(initialBackoffMillis >= 0 && maxBackoffMillis >= 0) { "backoff must be >= 0" }
    }

    /** The sleep after failed round [round] (1-based), before the next round. */
    public fun backoffAfter(round: Int): Long {
        require(round >= 1)
        val shift = (round - 1).coerceAtMost(30)
        val raw = initialBackoffMillis.toDouble() * (1L shl shift)
        return minOf(raw, maxBackoffMillis.toDouble()).toLong()
    }

    /** The socket modes to try in one round, in order (true = secure). */
    public fun modes(): List<Boolean> = if (insecureFallback) listOf(true, false) else listOf(true)
}

/** Every attempt of [RfcommClient.connect] failed; each failure is attached as a suppressed exception. */
public class RfcommConnectException(message: String, public val attempts: Int) : IOException(message)

/** [RfcommClient.cancel] was called while a connect was in progress. */
public class RfcommConnectCancelledException : IOException("RFCOMM connect cancelled")

/**
 * RFCOMM client: opens a socket to a remote device and service UUID (normally [WearUuids.DATA_LAYER]),
 * with retries and cancellation, and returns it as a connected [RfcommSocketAdapter].
 *
 * [beforeConnect] runs before every `connect()`. On Android it cancels device discovery, because an
 * ongoing inquiry slows down or breaks RFCOMM connects (see [AndroidRfcomm.client]).
 *
 * [connect] blocks. Call it off the main thread. [cancel] from another thread aborts it by closing the
 * pending socket, which makes `BluetoothSocket.connect()` throw.
 */
public class RfcommClient(
    private val opener: RfcommOpener,
    private val policy: RfcommConnectPolicy = RfcommConnectPolicy(),
    private val beforeConnect: () -> Unit = {},
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val stateLock = Any()
    private var pending: PendingRfcomm? = null
    private var cancelled = false

    /** Connects to [address] / [uuid]. Throws [RfcommConnectException] or [RfcommConnectCancelledException]. */
    @Throws(IOException::class)
    public fun connect(address: String, uuid: UUID = WearUuids.DATA_LAYER): RfcommSocketAdapter {
        val normalized = BluetoothAddresses.normalize(address)
        synchronized(stateLock) { cancelled = false }
        val failures = mutableListOf<Throwable>()
        var tries = 0
        for (round in 1..policy.maxAttempts) {
            for (secure in policy.modes()) {
                checkCancelled()
                tries++
                val stream = try {
                    opener.open(normalized, uuid, secure)
                } catch (e: IOException) {
                    failures += e
                    continue
                }
                synchronized(stateLock) {
                    if (pending != null) {
                        closeQuietly(stream)
                        throw IllegalStateException("RfcommClient.connect() is already running")
                    }
                    if (cancelled) {
                        closeQuietly(stream)
                        throw RfcommConnectCancelledException()
                    }
                    pending = stream
                }
                try {
                    beforeConnect()
                    checkCancelled()
                    stream.connect()
                    synchronized(stateLock) {
                        if (cancelled || pending !== stream) throw RfcommConnectCancelledException()
                        pending = null
                        return RfcommSocketAdapter(stream)
                    }
                } catch (e: IOException) {
                    closeQuietly(stream)
                    val wasCancelled = synchronized(stateLock) { cancelled }
                    if (wasCancelled) throw RfcommConnectCancelledException().apply { addSuppressed(e) }
                    failures += e
                } catch (e: RuntimeException) {
                    // e.g. SecurityException when BLUETOOTH_CONNECT is missing: retrying cannot help.
                    closeQuietly(stream)
                    throw e
                } finally {
                    synchronized(stateLock) {
                        if (pending === stream) pending = null
                    }
                }
            }
            if (round < policy.maxAttempts) {
                val delay = policy.backoffAfter(round)
                if (delay > 0) {
                    try {
                        sleeper(delay)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw RfcommConnectCancelledException().apply { addSuppressed(e) }
                    }
                }
            }
        }
        val error = RfcommConnectException(
            "RFCOMM connect to $normalized ($uuid) failed after $tries attempt(s): " +
                (failures.lastOrNull()?.message ?: "no socket could be opened"),
            tries,
        )
        failures.forEach(error::addSuppressed)
        throw error
    }

    /** Aborts a running [connect] (thread-safe; a no-op when nothing is connecting). */
    public fun cancel() {
        val stream = synchronized(stateLock) {
            cancelled = true
            pending.also { pending = null }
        }
        stream?.let(::closeQuietly)
    }

    private fun checkCancelled() {
        synchronized(stateLock) {
            if (cancelled) throw RfcommConnectCancelledException()
        }
    }

    private fun closeQuietly(stream: RfcommStreams) {
        try {
            stream.close()
        } catch (_: IOException) {
        }
    }
}
