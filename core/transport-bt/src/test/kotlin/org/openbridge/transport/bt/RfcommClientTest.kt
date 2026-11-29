// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RfcommClientTest {
    private data class Open(val address: String, val uuid: UUID, val secure: Boolean)

    private val opens = mutableListOf<Open>()
    private val sleeps = mutableListOf<Long>()
    private val created = mutableListOf<FakeRfcomm>()

    /** Opener whose n-th socket (0-based) fails to connect while n < [failures]. */
    private fun opener(failures: Int, openFailures: Set<Int> = emptySet()) = RfcommOpener { address, uuid, secure ->
        val n = opens.size
        opens += Open(address, uuid, secure)
        if (n in openFailures) throw IOException("open $n failed")
        FakeRfcomm(remoteAddress = address, serviceUuid = uuid) {
            if (n < failures) throw IOException("connect $n failed")
        }.also { created += it }
    }

    @Test
    fun connectsFirstTimeWithSecureSocket() {
        var beforeConnectCalls = 0
        val client = RfcommClient(opener(0), beforeConnect = { beforeConnectCalls++ }, sleeper = { sleeps += it })
        val socket = client.connect("aa:bb:cc:dd:ee:ff")
        assertEquals(listOf(Open("AA:BB:CC:DD:EE:FF", WearUuids.DATA_LAYER, true)), opens)
        assertEquals(1, beforeConnectCalls)
        assertTrue(socket.isConnected)
        assertSame(created.single(), socket.streams)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun retriesWithExponentialBackoffAndClosesFailedSockets() {
        val policy = RfcommConnectPolicy(maxAttempts = 4, initialBackoffMillis = 100, maxBackoffMillis = 250)
        val client = RfcommClient(opener(failures = 3), policy, sleeper = { sleeps += it })
        val socket = client.connect("AA:BB:CC:DD:EE:FF")
        assertTrue(socket.isConnected)
        assertEquals(4, opens.size)
        assertEquals(listOf(100L, 200L, 250L), sleeps)
        assertTrue(created.take(3).all { it.closed })
    }

    @Test
    fun insecureFallbackIsTriedWithinARound() {
        val policy = RfcommConnectPolicy(maxAttempts = 1, insecureFallback = true)
        val client = RfcommClient(opener(failures = 1), policy, sleeper = { sleeps += it })
        client.connect("AA:BB:CC:DD:EE:FF", UUID(1, 2))
        assertEquals(listOf(true, false), opens.map { it.secure })
        assertEquals(UUID(1, 2), opens[1].uuid)
    }

    @Test
    fun exhaustedAttemptsThrowWithEveryCause() {
        val policy = RfcommConnectPolicy(maxAttempts = 2, initialBackoffMillis = 0)
        val client = RfcommClient(opener(failures = 99, openFailures = setOf(0)), policy, sleeper = { sleeps += it })
        val e = assertThrows<RfcommConnectException> { client.connect("AA:BB:CC:DD:EE:FF") }
        assertEquals(2, e.attempts)
        assertEquals(listOf("open 0 failed", "connect 1 failed"), e.suppressed.map { it.message })
        assertTrue(e.message!!.contains("connect 1 failed"))
        assertTrue(sleeps.isEmpty()) // zero backoff is not slept
    }

    @Test
    fun securityExceptionIsNotRetried() {
        val client = RfcommClient(
            opener = { a, u, _ -> FakeRfcomm(a, u) { throw SecurityException("no BLUETOOTH_CONNECT") }.also { created += it } },
            sleeper = { sleeps += it },
        )
        assertThrows<SecurityException> { client.connect("AA:BB:CC:DD:EE:FF") }
        assertEquals(1, created.size)
        assertTrue(created.single().closed)
    }

    @Test
    fun invalidAddressIsRejectedBeforeOpening() {
        val client = RfcommClient(opener(0))
        assertThrows<IllegalArgumentException> { client.connect("not-an-address") }
        assertTrue(opens.isEmpty())
    }

    @Test
    fun cancelAbortsABlockedConnect() {
        val blocking = FakeRfcomm { it.blockUntilClosed() }
        val client = RfcommClient(opener = { _, _, _ -> blocking }, sleeper = { sleeps += it })
        val result = AtomicReference<Throwable?>()
        val t = Thread {
            try {
                client.connect("AA:BB:CC:DD:EE:FF")
            } catch (e: Throwable) {
                result.set(e)
            }
        }
        t.start()
        assertTrue(blocking.connectEntered.await(2, TimeUnit.SECONDS))
        client.cancel()
        t.join(2_000)
        assertTrue(!t.isAlive)
        assertTrue(result.get() is RfcommConnectCancelledException)
        assertTrue(blocking.closed)
        assertTrue(sleeps.isEmpty()) // no retry after cancel
    }

    @Test
    fun backoffSchedule() {
        val p = RfcommConnectPolicy(initialBackoffMillis = 500, maxBackoffMillis = 4_000)
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 4000L), (1..5).map(p::backoffAfter))
        assertEquals(4_000L, p.backoffAfter(64)) // no overflow
        assertThrows<IllegalArgumentException> { RfcommConnectPolicy(maxAttempts = 0) }
    }
}
