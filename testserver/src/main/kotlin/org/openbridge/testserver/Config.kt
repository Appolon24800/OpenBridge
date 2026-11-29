package org.openbridge.testserver

import org.openbridge.testserver.wire.Hex
import java.io.File
import org.openbridge.testserver.ProtocolConstants as C

class UsageException(message: String) : Exception(message)

/** Command-line configuration. Defaults come from [ProtocolConstants]. */
data class Config(
    val scenario: String = "hello",
    val bind: String = C.DEFAULT_BIND,
    val port: Int = C.DEFAULT_PORT,
    val nodeId: String = C.DEFAULT_WATCH_NODE_ID,
    val watchName: String = C.DEFAULT_WATCH_NAME,
    val dumpDir: File? = File("sessions"),
    val replayDir: File? = null,
    val replayDirection: String = "TX",
    val replayIncludeHandshake: Boolean = false,
    val replayGapMs: Long = C.FIXTURE_GAP_MS,
    val heartbeatMs: Long = C.HEARTBEAT_INTERVAL_MS,
    val handshakeTimeoutMs: Long = C.HANDSHAKE_TIMEOUT_MS,
    val requirePeerSync: Boolean = true,
    val peerSilenceMs: Long = C.PEER_SILENCE_TIMEOUT_MS,
    val maxPieceBytes: Int = C.DEFAULT_MAX_PIECE_DATA_BYTES,
    val sendWindow: Int = C.CHANNEL_SEND_WINDOW,
    val connectTimeoutMs: Long = 0,
    val durationMs: Long = 0,
    val keepRunning: Boolean = false,
    val hexCap: Int = C.DEFAULT_CONSOLE_HEX_CAP,
    val echoPayload: ByteArray = C.ECHO_PAYLOAD.toByteArray(),
    val channelBytes: Int = C.DEFAULT_CHANNEL_TOTAL_BYTES,
    val chunkBytes: Int = C.CHANNEL_CHUNK_BYTES,
    val requireAcks: Boolean = true,
    val malformedCases: List<String> = emptyList(),
    val drops: Int = 1,
    val dropAfterMs: Long = C.DROP_AFTER_MS,
    val reconnectTimeoutMs: Long = C.RECONNECT_TIMEOUT_MS,
    val vendorChatter: Boolean = false,
    val list: Boolean = false,
    val help: Boolean = false,
) {
    companion object {
        val USAGE = """
            |Usage: testserver [options]
            |  --scenario NAME            hello | echo | media-fixture | notify-fixture | channels | malformed | reconnect-drop  (default hello)
            |  --replay DIR               replay *.frames.csv recorded under DIR after the handshake (overrides --scenario)
            |  --list                     list scenarios and exit
            |Network / identity
            |  --port N                   TCP port (default ${C.DEFAULT_PORT}; 0 = any free port)
            |  --bind ADDR                bind address (default ${C.DEFAULT_BIND})
            |  --node-id ID               fake watch node id (default ${C.DEFAULT_WATCH_NODE_ID})
            |  --name NAME                fake watch display name
            |Protocol timing
            |  --heartbeat-ms N           unsolicited heartbeat interval once established, 0 = off (default ${C.HEARTBEAT_INTERVAL_MS})
            |  --handshake-timeout-ms N   peer must finish Connect+SyncStart within N ms (default ${C.HANDSHAKE_TIMEOUT_MS})
            |  --no-require-peer-sync     consider the link established without a SyncStart from the phone
            |  --peer-silence-ms N        close the link if the phone sends nothing for N ms, 0 = off (default ${C.PEER_SILENCE_TIMEOUT_MS})
            |  --max-piece-bytes N        split outbound messages into MessagePieces of N data bytes, 0 = never (default ${C.DEFAULT_MAX_PIECE_DATA_BYTES})
            |  --send-window N            max unacked channel data frames in flight, 0 = unlimited (default ${C.CHANNEL_SEND_WINDOW})
            |Scenario control
            |  --connect-timeout-ms N     give up if no phone completes a handshake in N ms (default 0 = wait forever)
            |  --duration-ms N            hello/echo: stop after N ms (default 0 = until Ctrl-C)
            |  --keep-running             finite scenarios: keep serving after the result is printed
            |  --echo-payload HEX         echo: payload to send back (default ascii "${C.ECHO_PAYLOAD}")
            |  --channel-bytes N          channels: total bytes to stream (default ${C.DEFAULT_CHANNEL_TOTAL_BYTES})
            |  --chunk-bytes N            channels: chunk size (default ${C.CHANNEL_CHUNK_BYTES})
            |  --no-require-acks          channels: do not fail when the phone does not ack
            |  --case NAME[,NAME…]        malformed: run only these cases
            |  --drops N                  reconnect-drop: number of drop/reconnect rounds (default 1)
            |  --drop-after-ms N          reconnect-drop: session time before each drop (default ${C.DROP_AFTER_MS})
            |  --reconnect-timeout-ms N   reconnect-drop/malformed: wait for reconnect (default ${C.RECONNECT_TIMEOUT_MS})
            |Replay
            |  --replay-direction TX|RX   which recorded direction to re-send (default TX = frames a watch sent)
            |  --replay-include-handshake also re-send recorded Connect/SyncStart frames
            |  --replay-gap-ms N          delay between replayed frames (default ${C.FIXTURE_GAP_MS})
            |Logging
            |  --dump-dir DIR             per-session frame dumps (default ./sessions)
            |  --no-dump                  do not write dump files
            |  --hex-cap N                console hex bytes per frame, 0 = all (default ${C.DEFAULT_CONSOLE_HEX_CAP})
            |  --vendor-chatter           keep the vendored library's per-frame stdout prints
            |  --help
        """.trimMargin()

        fun parse(args: Array<String>): Config {
            var c = Config()
            var i = 0
            fun value(opt: String): String {
                if (i + 1 >= args.size) throw UsageException("$opt needs a value")
                return args[++i]
            }
            fun long(opt: String): Long = value(opt).toLongOrNull()?.takeIf { it >= 0 } ?: throw UsageException("$opt needs a non-negative integer")
            fun int(opt: String): Int = value(opt).toIntOrNull()?.takeIf { it >= 0 } ?: throw UsageException("$opt needs a non-negative integer")
            while (i < args.size) {
                when (val a = args[i]) {
                    "--scenario" -> c = c.copy(scenario = value(a))
                    "--replay" -> c = c.copy(replayDir = File(value(a)))
                    "--list" -> c = c.copy(list = true)
                    "--port" -> c = c.copy(port = int(a).also { if (it > 65535) throw UsageException("--port out of range") })
                    "--bind" -> c = c.copy(bind = value(a))
                    "--node-id" -> c = c.copy(nodeId = value(a).also { if (it.isBlank()) throw UsageException("--node-id must not be blank") })
                    "--name" -> c = c.copy(watchName = value(a))
                    "--heartbeat-ms" -> c = c.copy(heartbeatMs = long(a))
                    "--handshake-timeout-ms" -> c = c.copy(handshakeTimeoutMs = long(a).coerceAtLeast(1))
                    "--no-require-peer-sync" -> c = c.copy(requirePeerSync = false)
                    "--peer-silence-ms" -> c = c.copy(peerSilenceMs = long(a))
                    "--max-piece-bytes" -> c = c.copy(maxPieceBytes = int(a))
                    "--send-window" -> c = c.copy(sendWindow = int(a))
                    "--connect-timeout-ms" -> c = c.copy(connectTimeoutMs = long(a))
                    "--duration-ms" -> c = c.copy(durationMs = long(a))
                    "--keep-running" -> c = c.copy(keepRunning = true)
                    "--echo-payload" -> c = c.copy(echoPayload = try { Hex.decode(value(a)) } catch (e: IllegalArgumentException) { throw UsageException("--echo-payload: ${e.message}") })
                    "--channel-bytes" -> c = c.copy(channelBytes = int(a))
                    "--chunk-bytes" -> c = c.copy(chunkBytes = int(a).also { if (it == 0) throw UsageException("--chunk-bytes must be > 0") })
                    "--no-require-acks" -> c = c.copy(requireAcks = false)
                    "--case" -> c = c.copy(malformedCases = value(a).split(',').map { it.trim() }.filter { it.isNotEmpty() })
                    "--drops" -> c = c.copy(drops = int(a).coerceAtLeast(1))
                    "--drop-after-ms" -> c = c.copy(dropAfterMs = long(a))
                    "--reconnect-timeout-ms" -> c = c.copy(reconnectTimeoutMs = long(a))
                    "--replay-direction" -> c = c.copy(replayDirection = value(a).uppercase().also { if (it != "TX" && it != "RX") throw UsageException("--replay-direction must be TX or RX") })
                    "--replay-include-handshake" -> c = c.copy(replayIncludeHandshake = true)
                    "--replay-gap-ms" -> c = c.copy(replayGapMs = long(a))
                    "--dump-dir" -> c = c.copy(dumpDir = File(value(a)))
                    "--no-dump" -> c = c.copy(dumpDir = null)
                    "--hex-cap" -> c = c.copy(hexCap = int(a))
                    "--vendor-chatter" -> c = c.copy(vendorChatter = true)
                    "--help", "-h" -> c = c.copy(help = true)
                    else -> throw UsageException("unknown option $a")
                }
                i++
            }
            return c
        }
    }
}
