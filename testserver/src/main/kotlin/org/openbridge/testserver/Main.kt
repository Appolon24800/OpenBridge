package org.openbridge.testserver

import org.openbridge.testserver.log.ChatterFilter
import org.openbridge.testserver.log.Log
import org.openbridge.testserver.scenario.ReplayScenario
import org.openbridge.testserver.scenario.Scenario
import org.openbridge.testserver.scenario.ScenarioContext
import org.openbridge.testserver.scenario.ScenarioResult
import org.openbridge.testserver.scenario.Scenarios
import org.openbridge.testserver.server.FakeWatchServer
import org.openbridge.testserver.session.LocalIdentity
import org.openbridge.testserver.session.NodeState
import org.openbridge.testserver.session.SessionSettings
import org.openbridge.testserver.wire.ProtoDescriber
import java.io.FileOutputStream
import java.io.FileDescriptor
import java.io.PrintStream
import java.net.BindException
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val config = try {
        Config.parse(args)
    } catch (e: UsageException) {
        System.err.println("error: ${e.message}\n\n${Config.USAGE}")
        exitProcess(64)
    }
    if (config.help) {
        println(Config.USAGE)
        return
    }
    if (config.list) {
        Scenarios.all(config).forEach { println("%-16s %s".format(it.name, it.summary)) }
        println("%-16s %s".format("--replay DIR", "re-send frames recorded in DIR (*.frames.csv)"))
        return
    }
    exitProcess(run(config))
}

/** Runs one scenario to completion; returns the process exit code (0 pass, 1 fail, 2 nothing to replay, 64 usage). */
fun run(config: Config): Int {
    val realOut = PrintStream(FileOutputStream(FileDescriptor.out), true)
    Log.out = realOut
    if (!config.vendorChatter) System.setOut(ChatterFilter(FileOutputStream(FileDescriptor.out)))
    ProtoDescriber.bytesHexCap = if (config.hexCap == 0) Int.MAX_VALUE else config.hexCap

    val scenario: Scenario = if (config.replayDir != null) {
        val replay = ReplayScenario(config.replayDir, config.replayDirection, config.replayIncludeHandshake, config.replayGapMs)
        // Fail gracefully before opening a port when there is nothing to replay.
        val loaded = replay.load()
        if (loaded is ReplayScenario.Load.Nothing) {
            Log.warn("replay: ${loaded.reason}")
            return 2
        }
        replay
    } else {
        Scenarios.byName(config.scenario, config) ?: run {
            System.err.println("error: unknown scenario '${config.scenario}'. Known: ${Scenarios.all(config).joinToString { it.name }}")
            return 64
        }
    }

    val settings = SessionSettings(
        identity = LocalIdentity(nodeId = config.nodeId, name = config.watchName),
        heartbeatIntervalMs = config.heartbeatMs,
        handshakeTimeoutMs = config.handshakeTimeoutMs,
        requirePeerSync = config.requirePeerSync,
        maxPieceDataBytes = config.maxPieceBytes,
        peerSilenceTimeoutMs = config.peerSilenceMs,
        channelSendWindow = config.sendWindow,
    )
    val server = FakeWatchServer(
        config.bind, config.port, settings, NodeState(config.nodeId), scenario,
        config.dumpDir, scenario.name, if (config.hexCap == 0) Int.MAX_VALUE else config.hexCap,
    )
    try {
        server.start()
    } catch (e: BindException) {
        Log.error("cannot bind ${config.bind}:${config.port}: ${e.message}")
        return 1
    }
    val ctx = ScenarioContext(server, config)
    val done = java.util.concurrent.CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(Thread {
        Log.info("shutting down (CLOSE for open channels, then close link)")
        ctx.requestStop()
        // Let the scenario thread print its result first, then close sockets.
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        server.close()
    })

    Log.info("scenario '${scenario.name}': ${scenario.summary}")
    if (config.dumpDir != null) Log.info("frame dumps go to ${config.dumpDir.absolutePath}")
    val result = try {
        scenario.run(ctx)
    } catch (e: Exception) {
        Log.error("scenario '${scenario.name}' crashed: $e")
        ScenarioResult(false, "scenario crashed: $e")
    }
    report(scenario.name, result)
    if (scenario.finite && config.keepRunning && !ctx.stopRequested) {
        Log.info("--keep-running: still serving (Ctrl-C to stop)")
        ctx.idle()
    }
    done.countDown()
    server.close()
    return result.exitCode
}

private fun report(name: String, result: ScenarioResult) {
    Log.raw("")
    Log.raw("=== scenario $name: ${if (result.passed) "PASS" else "FAIL"} — ${result.summary}")
    result.details.forEach { Log.raw("    $it") }
    Log.raw("")
}
