// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.session

import org.openbridge.transport.RpcSequence
import java.util.concurrent.atomic.AtomicInteger

/**
 * [RpcSequence] the way stock Play services keeps it (`dfqz.h` of GMS 26.45): [generation] is the stored
 * value plus one, written back at once, and the ids count from 1 in memory for the life of this object.
 *
 * Create one per process and share it between every connection, as [SeqIdStore] is shared. A process that
 * starts again gets a new generation, which makes the peer forget the ids it waited for. Key `rpc_generation`
 * in [store]. The app backs the store with SharedPreferences and writes it synchronously.
 */
public class PersistedRpcSequence(private val store: KeyValueStore, private val key: String = KEY) : RpcSequence {
    /** One above the stored generation. The first is 2, as on a stock node (`SharedPreferences.getInt(key, 1) + 1`). */
    override val generation: Int = nextGeneration()

    private val ids = AtomicInteger(0)

    override fun nextRequestId(): Int = ids.incrementAndGet()

    private fun nextGeneration(): Int {
        val stored = store.getString(key)?.toLongOrNull()?.takeIf { it in 1L..Int.MAX_VALUE.toLong() } ?: 1L
        val value = (stored + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        check(value > stored) { "RPC generations are exhausted at $key" }
        store.putString(key, value.toString())
        return value
    }

    private companion object {
        const val KEY = "rpc_generation"
    }
}
