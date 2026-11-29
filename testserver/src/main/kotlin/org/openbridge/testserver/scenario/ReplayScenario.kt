package org.openbridge.testserver.scenario

import org.openbridge.testserver.log.Log
import org.openbridge.testserver.wire.FrameCodec
import org.openbridge.testserver.wire.Hex
import org.openbridge.testserver.ProtocolConstants as C
import java.io.File

/**
 * Replays frames recorded in our dump format (`*.frames.csv`: `seq,dir,len,hex`) after a live handshake.
 *
 * Captures from real hardware will land in captures/ later (captures/README.md); their on-disk format is not
 * defined yet, so only our dump format is read. Frames with [direction] (default TX = what a watch sent) are
 * re-sent; `<dir>_RAW` lines are written byte-for-byte. Recorded Connect/SyncStart frames are skipped unless
 * [includeHandshake], since the live handshake already produced them.
 */
class ReplayScenario(
    private val dir: File,
    private val direction: String = "TX",
    private val includeHandshake: Boolean = false,
    private val gapMs: Long = C.FIXTURE_GAP_MS,
) : Scenario {
    override val name = "replay"
    override val summary = "re-send frames recorded in a dump/capture directory"
    override val finite = true

    data class Frame(val file: String, val seq: Int, val dir: String, val bytes: ByteArray)

    sealed interface Load {
        data class Ok(val frames: List<Frame>, val files: List<File>) : Load
        data class Nothing(val reason: String) : Load
    }

    fun load(): Load {
        if (!dir.exists()) return Load.Nothing("replay directory $dir does not exist (captures are recorded later; see captures/README.md)")
        if (!dir.isDirectory) return Load.Nothing("$dir is not a directory")
        val files = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".frames.csv") }.sortedBy { it.path }.toList()
        if (files.isEmpty()) return Load.Nothing("no *.frames.csv files under $dir (nothing recorded yet)")
        val frames = mutableListOf<Frame>()
        for (f in files) {
            f.readLines().forEachIndexed { i, line ->
                val t = line.trim()
                if (t.isEmpty() || t.startsWith("#") || t.startsWith("seq,")) return@forEachIndexed
                val parts = t.split(',')
                if (parts.size != 4) {
                    Log.warn("replay: ${f.name}:${i + 1}: expected 4 columns, skipped")
                    return@forEachIndexed
                }
                val bytes = try {
                    Hex.decode(parts[3])
                } catch (e: IllegalArgumentException) {
                    Log.warn("replay: ${f.name}:${i + 1}: ${e.message}, skipped")
                    return@forEachIndexed
                }
                if (parts[2].toIntOrNull() != bytes.size) Log.warn("replay: ${f.name}:${i + 1}: len column ${parts[2]} != ${bytes.size} hex bytes")
                frames += Frame(f.name, parts[0].toIntOrNull() ?: -1, parts[1], bytes)
            }
        }
        val wanted = frames.filter { it.dir == direction || it.dir == "${direction}_RAW" }
        if (wanted.isEmpty()) return Load.Nothing("no $direction frames in ${files.size} file(s) under $dir")
        return Load.Ok(wanted, files)
    }

    private fun isHandshake(f: Frame): Boolean = !f.dir.endsWith("_RAW") && try {
        val piece = FrameCodec.parsePiece(f.bytes)
        val root = piece.data?.let { FrameCodec.parseRoot(it.toByteArray()) }
        root != null && (root.connect != null || root.syncStart != null)
    } catch (_: Exception) {
        false
    }

    override fun run(ctx: ScenarioContext): ScenarioResult {
        val frames = when (val l = load()) {
            is Load.Nothing -> return ScenarioResult(false, l.reason)
            is Load.Ok -> l.frames
        }
        val s = ctx.awaitSession() ?: return ScenarioResult(false, "no phone completed the handshake")
        var sent = 0
        var skipped = 0
        for (f in frames) {
            if (!includeHandshake && isHandshake(f)) {
                skipped++
                continue
            }
            if (!s.isOpen) return ScenarioResult(false, "session closed after $sent replayed frames", listOf("closed: ${s.closed.getNow("?")}"))
            val note = "replay ${f.file}#${f.seq}"
            if (f.dir.endsWith("_RAW")) s.sendRaw(f.bytes, note) else s.sendPayload(f.bytes, note)
            sent++
            ctx.pause(gapMs)
        }
        return ScenarioResult(s.isOpen, "replayed $sent frames ($skipped handshake frames skipped)")
    }
}
