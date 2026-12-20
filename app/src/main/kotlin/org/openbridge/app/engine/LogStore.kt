package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

enum class LogKind { IN, OUT, INFO, ERROR }

data class LogEntry(val id: Long, val timeMillis: Long, val kind: LogKind, val text: String)

/**
 * The app log of this process: session events, proxy events, frames, errors. It keeps the newest
 * [maxEntries] lines in memory for the Developer screen. Nothing is written to disk here.
 */
class LogStore(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val ids = AtomicLong()
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())

    /** The newest line is last. */
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    /** The newest error line, for status areas that do not need the whole developer log. */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun log(kind: LogKind, text: String) {
        val entry = LogEntry(ids.incrementAndGet(), clock(), kind, text)
        _entries.update { (it + entry).takeLast(maxEntries) }
        if (kind == LogKind.ERROR) _lastError.value = text
    }

    fun info(text: String) = log(LogKind.INFO, text)

    fun error(text: String) = log(LogKind.ERROR, text)

    /** The same as [info], as a callback for code that takes `(String) -> Unit`. */
    fun infoLine(): (String) -> Unit = ::info

    fun clear() {
        _entries.value = emptyList()
        _lastError.value = null
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
    }
}
