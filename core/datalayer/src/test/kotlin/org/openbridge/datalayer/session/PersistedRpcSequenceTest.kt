package org.openbridge.datalayer.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PersistedRpcSequenceTest {
    private val backing = MemoryKeyValueStore()

    @Test
    fun firstGenerationIsTwoAsOnAStockNode() {
        val sequence = PersistedRpcSequence(backing)
        assertEquals(2, sequence.generation)
        assertEquals("2", backing.getString("rpc_generation"))
    }

    @Test
    fun aNewProcessTakesTheNextGenerationAndCountsFromOne() {
        val first = PersistedRpcSequence(backing)
        assertEquals(1, first.nextRequestId())
        assertEquals(2, first.nextRequestId())
        val second = PersistedRpcSequence(backing)
        assertEquals(3, second.generation)
        assertEquals("3", backing.getString("rpc_generation"))
        assertEquals(1, second.nextRequestId())
        assertEquals("the process that is gone keeps its own row", 3, first.nextRequestId())
    }

    @Test
    fun corruptStoredValuesReadAsOne() {
        backing.putString("rpc_generation", "not a number")
        assertEquals(2, PersistedRpcSequence(backing).generation)
        backing.putString("rpc_generation", "9")
        assertEquals(10, PersistedRpcSequence(backing).generation)
    }

    @Test
    fun refusesToWrapAround() {
        val store = MemoryKeyValueStore(mapOf("rpc_generation" to Int.MAX_VALUE.toString()))
        assertThrows(IllegalStateException::class.java) { PersistedRpcSequence(store) }
        assertEquals(Int.MAX_VALUE.toString(), store.getString("rpc_generation"))
    }
}
