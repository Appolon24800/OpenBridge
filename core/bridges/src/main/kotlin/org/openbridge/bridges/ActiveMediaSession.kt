// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The active media session of the phone, as [ActiveMediaSession] reports it. */
public data class ActiveMedia(
    /** The session that plays now, or null when there is none. */
    val port: MediaControllerPort?,
    /** Counts the reports so far. It rises on every change of playback or metadata, also when [port] stays. */
    val revision: Long,
    /** The other active sessions of the phone, in the order of Android's list. */
    val others: List<MediaControllerPort> = emptyList(),
)

/**
 * Follows the phone's active media session while started. Every report of the source is published as a
 * new [ActiveMedia]: a new session, no session, or a change of playback or metadata of the same one.
 * The media bridge reads it when the watch asks and when something changed. Pure Kotlin, so the rules
 * are tested with a fake source.
 */
public class ActiveMediaSession(private val source: MediaSessionSource) {
    private val _media = MutableStateFlow(ActiveMedia(null, 0L))
    public val media: StateFlow<ActiveMedia> = _media.asStateFlow()

    private val _running = MutableStateFlow(false)
    public val running: StateFlow<Boolean> = _running.asStateFlow()

    public fun start(): Unit {
        if (_running.value) return
        _running.value = true
        source.start { ports -> report(ports) }
    }

    public fun stop(): Unit {
        if (!_running.value) return
        _running.value = false
        source.stop()
        _media.value = ActiveMedia(null, _media.value.revision + 1, emptyList())
    }

    private fun report(ports: List<MediaControllerPort>) {
        if (!_running.value) return
        _media.value = ActiveMedia(ports.firstOrNull(), _media.value.revision + 1, ports.drop(1))
    }
}
