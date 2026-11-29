package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.openbridge.datalayer.health.HealthCapture
import org.openbridge.datalayer.health.HealthCapture.Direction
import java.io.File
import java.util.Base64

class HealthCaptureLogTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun everyExchangeIsOneLineAsItWasOnTheWire() {
        val dir = folder.newFolder("health")
        val log = HealthCaptureLog(dir)
        // Nothing is written before a session starts.
        log(exchange(Direction.IN, "a".toByteArray()))
        assertTrue(dir.listFiles()!!.isEmpty())

        val file = log.start(now = 1_795_000_000_000L)!!
        assertEquals("health-", file.name.take(7))
        assertTrue(file.name.endsWith(".jsonl"))
        assertEquals(file, log.currentFile)
        log(exchange(Direction.IN, "message {\"a\":1}".toByteArray()))
        log(exchange(Direction.OUT, ByteArray(0)))
        log.stop()
        assertNull(log.currentFile)
        // After the session, nothing more is written.
        log(exchange(Direction.IN, "late".toByteArray()))

        val lines = file.readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("{\"time\": "))
        assertTrue(lines[0].endsWith("""", "direction": "in", "carrier": "message", "node": "73be8fe4", "path": "/samsung_health/capability", "bytes": "${Base64.getEncoder().encodeToString("message {\"a\":1}".toByteArray())}"}"""))
        assertTrue(lines[1].endsWith("""", "direction": "out", "carrier": "message", "node": "0b1d9e00", "path": "/samsung_health/capability", "bytes": ""}"""))
        assertFalse(lines.any { it.contains("late") })
    }

    @Test
    fun aSecondStartWhileOneRunsKeepsTheSameFile() {
        val log = HealthCaptureLog(folder.newFolder("health"))
        val first = log.start(now = 1_000L)!!
        assertEquals(first, log.start(now = 2_000L))
        assertEquals(1, log.currentFile!!.parentFile.listFiles()!!.size)
        log.stop()
        log.stop()
    }

    @Test
    fun onlyTheNewestFilesAreKept() {
        val dir = folder.newFolder("health")
        val old = (1..25).map { File(dir, "health-202611%02d-000000.jsonl".format(it)).apply { writeText("x") } }
        val notes = File(dir, "notes.jsonl").apply { writeText("not a capture") }

        val log = HealthCaptureLog(dir, keep = 20)
        val opened = log.start(now = 1_795_000_000_000L)!!
        log.stop()

        assertTrue(old.take(5).none { it.exists() })
        assertTrue(old.drop(5).all { it.exists() })
        assertTrue(notes.exists())
        // The new file is among the 20 that stay.
        assertTrue(opened.exists())
    }

    private fun exchange(direction: Direction, bytes: ByteArray) =
        HealthCapture(direction, "message", if (direction == Direction.IN) "73be8fe4" else "0b1d9e00", "/samsung_health/capability", bytes)
}
