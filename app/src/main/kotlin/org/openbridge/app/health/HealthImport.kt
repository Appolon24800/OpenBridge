package org.openbridge.app.health

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.openbridge.datalayer.health.HealthBodies
import org.openbridge.datalayer.health.HealthEnvelope
import org.openbridge.datalayer.health.HealthRows
import org.openbridge.datalayer.health.SamsungHealth
import org.openbridge.transport.TransportConnection
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Takes what the watch's Samsung Health sent and puts it into Health Connect.
 *
 * A chunk is saved in the inbox before the watch gets its answer. The watch then commits the chunk
 * on its side, and this phone holds the only copy: the inbox is drained as soon as the write can
 * run, which is not before the user allowed the permissions in Health Connect. A chunk whose write
 * fails in Health Connect stays in the inbox for the next attempt.
 *
 * The time of the last chunk of a run is kept once that chunk is written ([lastSyncTime]). It is
 * what the next run asks from, so the watch sends only what changed. While chunks wait in the inbox
 * it stays where it was: the next run asks from there and sends everything again, and rows already
 * written are recognised (HealthConnectWriter).
 *
 * With the write switch off, or without Health Connect on the phone, chunks stay in the inbox. This
 * lets a later retry write them without asking the watch to resend data it already committed.
 */
class HealthImport(
    context: Context,
    private val writeEnabled: () -> Boolean,
    private val appLog: (String) -> Unit,
    private val syncEnabled: () -> Boolean = { true },
) {
    /** The state for the Health screen. */
    data class Status(
        /** [HealthConnectClient.SDK_AVAILABLE], [HealthConnectClient.SDK_UNAVAILABLE] or ..._PROVIDER_UPDATE_REQUIRED. */
        val sdk: Int = HealthConnectClient.SDK_UNAVAILABLE,
        /** The Health Connect of this phone takes skin temperature. */
        val skinTemperature: Boolean = false,
        val writeEnabled: Boolean = true,
        /** Permissions granted, and needed to write. */
        val granted: Int = 0,
        val needed: Int = 0,
        /** A write is running. */
        val busy: Boolean = false,
        /** Chunks received and not written yet. */
        val pending: Int = 0,
        /** Rows received since the process started, of the types OpenBridge writes. */
        val receivedRows: Int = 0,
        val writtenRows: Int = 0,
        val records: Int = 0,
        val duplicates: Int = 0,
        val replaced: Int = 0,
        val removed: Int = 0,
        /** Records Health Connect refused, since the process started. */
        val refused: Int = 0,
        /** Records not offered because this phone's Health Connect has no such type. */
        val unsupported: Int = 0,
        /** The last error, as long as nothing was written since. */
        val lastError: String? = null,
        /** The `last_sync_time` of the last chunk written, in ms. 0 when none was. */
        val lastSyncTime: Long = 0L,
        val lastChunkAt: Long = 0L,
        /** Records OpenBridge has in Health Connect, by record type (kept in the store). */
        val counts: Map<String, Int> = emptyMap(),
        /** The rows of these records, and their number. */
        val storedRows: Int = 0,
        val storedRecords: Int = 0,
    ) {
        val allGranted: Boolean get() = granted >= needed && needed > 0
    }

    /** What a saved chunk holds, once parsed. */
    private class Chunk(val body: JsonElement, val lastSyncTime: Long)

    private val appContext = context.applicationContext
    private val store = HealthStore(appContext)
    private val inbox = File(appContext.filesDir, INBOX_DIR)
    val writer = HealthConnectWriter(appContext)

    /** The connection to the watch, when there is one. */
    var connection: () -> TransportConnection? = { null }

    /** Asks the watch for a chunk with its data since a time; 0 for its whole window. */
    var requester: (TransportConnection, Long) -> Unit = { _, _ -> }

    /**
     * False when the last chunk could not be saved: the watch then gets no answer and keeps its rows
     * for the next run (SamsungHealthSync asks before it answers).
     */
    @Volatile
    var acknowledge: Boolean = true
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val draining = AtomicBoolean(false)
    private val inboxLock = Any()

    /** When the first chunk of the run being received arrived. 0 when no run is being received. */
    private var runStartMillis = 0L

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    /** The permissions OpenBridge needs to write, as Health Connect names them. */
    val permissions: Set<String> get() = writer.permissions

    /** A line for the app log, and for logcat under [TAG], where a session can be followed from a computer. */
    private fun log(text: String) {
        appLog(text)
        Log.i(TAG, text)
    }

    init {
        refresh()
    }

    /** The `last_sync_time` of the last chunk written: what the next run asks from. 0 asks for everything. */
    fun lastSyncTime(): Long = store.get(LAST_SYNC)?.toLongOrNull() ?: 0L

    /** The watch named itself in its capability: its model goes into the device of the records. */
    fun describeWatch(model: String?) {
        if (!model.isNullOrBlank()) writer.watchModel = model
    }

    /**
     * A message of the watch, on the connection's reader thread. A chunk (`SYNC_DATA`) is saved in
     * the inbox, and written from there. A run the phone asked for sends one chunk per request: when
     * the chunk is not the last, the next one is asked for once this was answered.
     */
    fun onMessage(envelope: HealthEnvelope) {
        acknowledge = true
        if (envelope.message != "REQUEST" || HealthBodies.action(envelope) != SamsungHealth.ACTION_SYNC_DATA) return
        val body = envelope.body
        if (body.isEmpty()) return
        // The watch writes `"is_last_chunk":true` without a space. The name spares parsing the chunk
        // to know whether it ends its run.
        val last = body.contains("\"is_last_chunk\":true")
        val now = System.currentTimeMillis()
        val saved = save(body, envelope.sequence, last, now)
        acknowledge = saved != null
        if (saved == null) {
            log("Health sync: the chunk ${envelope.sequence} of the watch could not be saved")
            _status.update { it.copy(lastError = "The chunk of the watch could not be saved") }
            return
        }
        _status.update { it.copy(lastChunkAt = now, pending = it.pending + 1) }
        log("Health sync: chunk ${envelope.sequence} saved (${body.length} characters${if (last) ", last of its run" else ""})")
        if (last) {
            // The runs before this chunk are obsolete. When no run was being received (the process
            // restarted since, or this chunk is the whole run), everything before it is another run.
            forgetEarlierRuns(keep = saved, before = if (runStartMillis == 0L) now else runStartMillis)
            runStartMillis = 0L
        } else if (runStartMillis == 0L) {
            runStartMillis = now
        }
        if (!last) scope.launch { askForNext(saved) }
        drain()
    }

    /** Reads the permissions again and drains the inbox. After the permission dialog, or a change of the switch. */
    fun refresh() = drain()

    /**
     * Asks the watch for a run: its data since [lastSyncTime], or with [fromStart] its whole window.
     * Returns false when the watch is not connected.
     */
    fun requestRun(fromStart: Boolean): Boolean {
        if (!syncEnabled()) {
            log("Health sync is off, so no run was requested")
            return false
        }
        val connection = connection()
        if (connection == null || !connection.isOpen) {
            log("Health sync: connect the watch first, then sync")
            return false
        }
        val since = if (fromStart) 0L else lastSyncTime()
        requester(connection, since)
        log(if (fromStart) "Health sync: asked the watch for all its data" else "Health sync: asked the watch for its data since ${Instant.ofEpochMilli(since)}")
        return true
    }

    /** Removes every record of OpenBridge from Health Connect and forgets the store. */
    fun removeAll() {
        scope.launch {
            val failure = writer.removeAll(store)
            log(if (failure == null) "Health Connect: every record of OpenBridge removed" else "Health Connect: removal failed: $failure")
            publish()
        }
    }

    // ------------------------------------------------------------------ inbox

    /** Saves a chunk in the inbox. Null when it could not be written. */
    private fun save(body: String, sequence: Int, last: Boolean, now: Long): File? = synchronized(inboxLock) {
        var tmp: File? = null
        runCatching {
            if (!inbox.isDirectory && !inbox.mkdirs()) return null
            val file = File(inbox, String.format(Locale.ROOT, "%013d-%d%s%s", now, sequence, if (last) LAST_MARK else "", SUFFIX))
            val temporary = File(inbox, file.name + ".tmp").also { it.writeText(body) }
            tmp = temporary
            check(temporary.renameTo(file))
            pruneInbox()
            if (!file.exists()) return null
            file
        }.onFailure { tmp?.delete() }.getOrNull()
    }

    /** Keeps a disabled or unavailable importer from filling the app's private storage forever. */
    private fun pruneInbox() {
        var total = pending().sumOf { it.length() }
        for (file in pending()) {
            if (total <= MAX_INBOX_BYTES) break
            val size = file.length()
            if (file.delete()) {
                total -= size
                log("Health sync: dropped old inbox chunk ${file.name} at the ${MAX_INBOX_BYTES / (1024 * 1024)} MiB limit")
            }
        }
    }

    /**
     * The chunk that ends a run makes the runs before it obsolete: they were asked from the same last
     * sync time or an earlier one, so this one holds their rows too. Their chunks that were not
     * written are dropped, and the inbox never holds more than one run. [keep] stays, and so does
     * what arrived with it in its run.
     */
    private fun forgetEarlierRuns(keep: File, before: Long) = synchronized(inboxLock) {
        inbox.listFiles { file -> isChunk(file) && file != keep && arrivalOf(file) < before }?.forEach { it.delete() }
    }

    private fun pending(): List<File> = inbox.listFiles(::isChunk)?.sortedBy { it.name } ?: emptyList()

    private fun isChunk(file: File): Boolean = file.isFile && file.name.endsWith(SUFFIX)

    private fun arrivalOf(file: File): Long = file.name.take(13).toLongOrNull() ?: 0L

    /** The saved chunk, parsed. Null when it cannot be read, which also removes the file. */
    private fun read(file: File): Chunk? = runCatching {
        val element = JsonParser.parseString(file.readText())
        check(element.isJsonArray)
        Chunk(element, HealthBodies.lastSyncTime(element) ?: 0L)
    }.getOrNull()

    /** Asks for the chunk after [file] once [file] was answered, when [file] does not end its run. */
    private suspend fun askForNext(file: File) {
        val chunk = read(file) ?: return
        if (file.name.contains(LAST_MARK)) return
        delay(ASK_AGAIN_MILLIS)
        val connection = connection()
        if (connection != null && connection.isOpen) {
            requester(connection, chunk.lastSyncTime)
            log("Health sync: asked the watch for the chunk after ${file.name}")
        }
    }

    // ------------------------------------------------------------------ the write

    private fun drain() {
        if (!draining.compareAndSet(false, true)) return
        scope.launch {
            _status.update { it.copy(busy = true) }
            try {
                // Once more when chunks arrived while this ran: the run ended for a reason that no longer holds.
                while (drainOnce()) {}
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unexpected: Exception) {
                // A bug in the write must not take the process down: the chunk stays in the inbox.
                log("Health Connect: the write failed: $unexpected")
                _status.update { it.copy(lastError = "Health Connect: $unexpected") }
            } finally {
                draining.set(false)
                publish()
                _status.update { it.copy(busy = false) }
            }
        }
    }

    /** Writes what the inbox holds. Returns true when chunks are left that arrived while this ran. */
    private suspend fun drainOnce(): Boolean {
        val sdk = writer.sdkStatus()
        if (!syncEnabled() || !writeEnabled() || sdk != HealthConnectClient.SDK_AVAILABLE) {
            if (!syncEnabled()) {
                log("Health sync is off, ${pending().size} chunk(s) wait")
            } else if (!writeEnabled()) {
                log("Health Connect: writing is off, ${pending().size} chunk(s) wait")
            } else {
                log("Health Connect: SDK is unavailable, ${pending().size} chunk(s) wait")
            }
            return false
        }
        val granted = writer.granted()
        _status.update { it.copy(granted = granted.size, needed = writer.permissions.size) }
        if (!granted.containsAll(writer.permissions)) {
            log("Health Connect: ${writer.permissions.size - granted.size} permission(s) missing, ${pending().size} chunk(s) wait")
            return false
        }
        for (file in pending()) {
            val chunk = read(file)
            if (chunk == null) {
                file.delete()
                continue
            }
            val entries = HealthRows.entries(chunk.body)
            _status.update { it.copy(receivedRows = it.receivedRows + entries.size) }
            var outcome = writer.write(store, entries)
            if (outcome.failure == null) outcome = outcome.plus(writer.delete(store, HealthRows.deletions(chunk.body)))
            if (outcome.failure != null) {
                log("Health Connect: the write of ${file.name} failed: ${outcome.failure}")
                _status.update { it.copy(lastError = "Health Connect: ${outcome.failure}") }
                return false
            }
            if (file.name.contains(LAST_MARK)) setLastSync(chunk.lastSyncTime)
            if (!file.delete()) {
                // Written, but it will be read again at every sync: stop here rather than turn.
                log("Health Connect: ${file.name} could not be removed from the inbox")
                return false
            }
            _status.update {
                it.copy(
                    writtenRows = it.writtenRows + outcome.rows,
                    records = it.records + outcome.records,
                    duplicates = it.duplicates + outcome.duplicates,
                    replaced = it.replaced + outcome.replaced,
                    removed = it.removed + outcome.removed,
                    refused = it.refused + outcome.refused,
                    unsupported = it.unsupported + outcome.unsupported,
                    lastError = null,
                    pending = (it.pending - 1).coerceAtLeast(0),
                )
            }
            log(
                "Health Connect: ${outcome.rows} rows written as ${outcome.records} records" +
                    (if (outcome.duplicates > 0) ", ${outcome.duplicates} already there" else "") +
                    (if (outcome.replaced > 0) ", ${outcome.replaced} replaced" else "") +
                    (if (outcome.removed > 0) ", ${outcome.removed} removed" else "") +
                    (if (outcome.refused > 0) ", ${outcome.refused} refused" else "") +
                    (if (outcome.unsupported > 0) ", ${outcome.unsupported} not supported here" else ""),
            )
        }
        return pending().isNotEmpty()
    }

    private fun setLastSync(time: Long) {
        if (time > lastSyncTime()) store.put(LAST_SYNC, time.toString())
    }

    private suspend fun publish() {
        val sdk = writer.sdkStatus()
        val available = sdk == HealthConnectClient.SDK_AVAILABLE
        val granted = if (available) runCatching { writer.granted() }.getOrDefault(emptySet()) else emptySet()
        val needed = if (available) writer.permissions.size else 0
        val counts = store.counters()
        _status.update {
            it.copy(
                sdk = sdk,
                skinTemperature = available && writer.skinTemperature,
                writeEnabled = writeEnabled(),
                granted = granted.size,
                needed = needed,
                pending = pending().size,
                lastSyncTime = lastSyncTime(),
                counts = counts,
                storedRows = store.writtenCount(),
                storedRecords = counts.values.sum(),
            )
        }
    }

    companion object {
        /** The key of the last sync time in the store. */
        const val LAST_SYNC = "last_sync_time"

        /** The folder of the chunks not written yet, under the app's files. */
        const val INBOX_DIR = "health_inbox"
        const val SUFFIX = ".json"
        const val LAST_MARK = "-last"

        /** The tag of the lines in logcat. */
        const val TAG = "OpenBridgeHealth"

        /** Between the answer of a chunk and the request of the next. */
        const val ASK_AGAIN_MILLIS = 2_000L

        /** The inbox is bounded while the user has writing disabled or Health Connect is offline. */
        const val MAX_INBOX_BYTES = 64L * 1024L * 1024L
    }
}
