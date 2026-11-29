package org.openbridge.datalayer.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SeqIdStoreTest {
    private val backing = MemoryKeyValueStore()

    @Test
    fun startsAtZeroAndCountsUpPerNode() {
        val store = SeqIdStore(backing)
        assertEquals(0L, store.current("23e5c93d"))
        assertEquals(1L, store.next("23e5c93d"))
        assertEquals(2L, store.next("23e5c93d"))
        assertEquals(2L, store.current("23e5c93d"))
        assertEquals("A node without records stays at zero", 0L, store.current("73be8fe4"))
        assertEquals(1L, store.next("73be8fe4"))
    }

    @Test
    fun survivesRestartAndNeverReusesAnId() {
        val first = SeqIdStore(backing)
        repeat(3) { first.next("23e5c93d") }
        val second = SeqIdStore(backing)
        assertEquals(3L, second.current("23e5c93d"))
        assertEquals(4L, second.next("23e5c93d"))
    }

    @Test
    fun floorRaisesTheCounterButNeverLowersIt() {
        val store = SeqIdStore(backing)
        assertEquals(41L, store.next("23e5c93d", floor = 40))
        assertEquals(42L, store.next("23e5c93d", floor = 5))
        assertEquals(100L, store.next("23e5c93d", floor = 99))
        assertEquals(100L, store.current("23e5c93d"))
    }

    @Test
    fun corruptOrNegativeStoredValuesReadAsZero() {
        backing.putString("seq_id:a", "not a number")
        backing.putString("seq_id:b", "-7")
        backing.putString("seq_id:c", "12")
        val store = SeqIdStore(backing)
        assertEquals(0L, store.current("a"))
        assertEquals(0L, store.current("b"))
        assertEquals(12L, store.current("c"))
        assertEquals(1L, store.next("a"))
    }

    @Test
    fun refusesToWrapAround() {
        val store = SeqIdStore(MemoryKeyValueStore(mapOf("seq_id:a" to Long.MAX_VALUE.toString())))
        assertEquals(Long.MAX_VALUE, store.current("a"))
        assertThrows(IllegalStateException::class.java) { store.next("a") }
    }
}
