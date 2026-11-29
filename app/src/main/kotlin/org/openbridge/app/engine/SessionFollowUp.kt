package org.openbridge.app.engine

import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.isActive

/** What the companion service does with a new session state. */
enum class SessionAction {
    /** The session is up or being established: keep the service and update its notification. */
    UPDATE_NOTIFICATION,

    /** The session is over: stop the service. */
    STOP,
}

/**
 * Turns the session state into the service's next step, and keeps the time of the last connection.
 *
 * A session that is connecting, connected or waiting to reconnect keeps the service. One that gave up
 * switches the connection setting off and stops the service. One that is idle stops the service too,
 * with one exception: a resume that found the previous session still ending asks [connectOnceIdle], and
 * the idle state that follows connects once more. No Android classes, so the paths are tested.
 */
class SessionFollowUp(
    private val connection: ConnectionController,
    private val log: LogStore,
) {
    private var connectWhenIdle = false

    /** A resume could not start the session because the previous one is still ending. */
    fun connectOnceIdle() {
        connectWhenIdle = true
    }

    /** Forgets a pending [connectOnceIdle]: the service is stopping. */
    fun reset() {
        connectWhenIdle = false
    }

    fun onState(state: SessionState): SessionAction {
        connection.noteState(state)
        return when {
            state.isActive -> SessionAction.UPDATE_NOTIFICATION
            state is SessionState.Failed -> {
                log.error("Session failed: ${state.reason}")
                connection.sessionFailed()
                SessionAction.STOP
            }
            connectWhenIdle -> {
                connectWhenIdle = false
                if (connection.startSession()) SessionAction.UPDATE_NOTIFICATION else SessionAction.STOP
            }
            else -> SessionAction.STOP
        }
    }
}
