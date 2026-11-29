package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FrameDumpsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun onlyTheNewestDumpsAreKept() {
        val dir = folder.newFolder("sessions")
        val files = (1..35).map { index ->
            java.io.File(dir, "2026112%d-0000%02d_rfcomm_s01.frames.csv".format(index / 10, index % 10)).apply { writeText("x") }
        }
        java.io.File(dir, "notes.txt").writeText("not a dump")
        val newest = files.sortedBy { it.name }.takeLast(30)

        val stale = CompanionEngine.pruneFrameDumps(dir, keep = 30)

        assertEquals(files.sortedBy { it.name }.take(5), stale)
        assertTrue(stale.none { it.exists() })
        assertTrue(newest.all { it.exists() })
        assertTrue(java.io.File(dir, "notes.txt").exists())

        // Nothing to do when the folder is missing or below the limit.
        assertTrue(CompanionEngine.pruneFrameDumps(java.io.File(dir, "missing"), 30).isEmpty())
        assertTrue(CompanionEngine.pruneFrameDumps(dir, 30).isEmpty())
    }
}
