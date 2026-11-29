package org.openbridge.testserver.scenario

import org.openbridge.testserver.Config
import org.openbridge.testserver.log.Log
import org.openbridge.testserver.server.FakeWatchServer
import org.openbridge.testserver.session.SessionHooks
import org.openbridge.testserver.session.WatchSession
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class ScenarioResult(val passed: Boolean, val summary: String, val details: List<String> = emptyList()) {
    /** Exit code convention: 0 pass, 1 fail. (2 = nothing to do, used by replay.) */
    val exitCode: Int get() = if (passed) 0 else 1
}

/**
 * A scenario = reactive hooks (run on session reader threads for every session) + a script [run] on the
 * main thread. Serve-style scenarios ([finite] = false) idle after setup until stopped.
 */
interface Scenario : SessionHooks {
    val name: String
    val summary: String
    val finite: Boolean
    fun run(ctx: ScenarioContext): ScenarioResult
}

class ScenarioContext(val server: FakeWatchServer, val config: Config) {
    private val stop = CountDownLatch(1)

    fun requestStop() = stop.countDown()

    /** Waits for the next established session, honouring --connect-timeout-ms (0 = forever). */
    fun awaitSession(timeoutMs: Long = config.connectTimeoutMs): WatchSession? {
        if (timeoutMs <= 0) Log.info("waiting for the phone to connect to port ${server.boundPort} …")
        val s = server.awaitEstablished(timeoutMs)
        if (s == null) Log.warn("no established session within $timeoutMs ms")
        return s
    }

    /** Blocks until Ctrl-C / [requestStop] or --duration-ms elapses (0 = forever). */
    fun idle() {
        if (config.durationMs > 0) stop.await(config.durationMs, TimeUnit.MILLISECONDS) else stop.await()
    }

    fun pause(ms: Long) {
        if (ms > 0) stop.await(ms, TimeUnit.MILLISECONDS)
    }

    val stopRequested: Boolean get() = stop.count == 0L
}

object Scenarios {
    fun all(config: Config): List<Scenario> = listOf(
        HelloScenario(),
        EchoScenario(config.echoPayload),
        FixtureScenario.media(),
        FixtureScenario.notify(),
        ChannelsScenario(config.channelBytes, config.chunkBytes, config.requireAcks),
        MalformedScenario(config.malformedCases),
        ReconnectDropScenario(config.drops, config.dropAfterMs, config.reconnectTimeoutMs),
    )

    fun byName(name: String, config: Config): Scenario? = all(config).firstOrNull { it.name == name }
}
