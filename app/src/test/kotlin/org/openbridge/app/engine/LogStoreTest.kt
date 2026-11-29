package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogStoreTest {
    @Test
    fun keepsTheNewestLinesLast() {
        var now = 1_000L
        val store = LogStore(maxEntries = 3) { now }
        for (index in 1..5) {
            now += 10L
            store.log(if (index == 5) LogKind.ERROR else LogKind.INFO, "line $index")
        }

        assertEquals(listOf("line 3", "line 4", "line 5"), store.entries.value.map { it.text })
        assertEquals(listOf(LogKind.INFO, LogKind.INFO, LogKind.ERROR), store.entries.value.map { it.kind })
        assertEquals(listOf(1_030L, 1_040L, 1_050L), store.entries.value.map { it.timeMillis })
        assertTrue(store.entries.value.map { it.id }.distinct().size == 3)
    }

    @Test
    fun clearEmptiesTheLogAndIdsKeepRising() {
        val store = LogStore(maxEntries = 10) { 0L }
        store.info("one")
        store.error("two")
        val lastId = store.entries.value.last().id

        store.clear()
        assertTrue(store.entries.value.isEmpty())

        store.infoLine()("three")
        assertEquals(1, store.entries.value.size)
        assertTrue("ids are unique across a clear, so a lazy list can key on them", store.entries.value.single().id > lastId)
    }
}
