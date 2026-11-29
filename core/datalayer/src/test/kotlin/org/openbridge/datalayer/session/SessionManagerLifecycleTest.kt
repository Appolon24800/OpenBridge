package org.openbridge.datalayer.session

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionManagerLifecycleTest {
    @Test
    fun timedOutDisconnectDoesNotReleaseTheSlotBeforeWorkerStops() {
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val factory = object : StreamPairFactory {
            override val description = "slow"

            override fun open(): StreamPair {
                opened.countDown()
                release.await(5, TimeUnit.SECONDS)
                throw IOException("released")
            }

            override fun cancel() = Unit
        }
        val manager = SessionManager(
            identity = { testIdentity() },
            reconnect = ReconnectPolicy(maxAttempts = 1),
        )

        try {
            assertTrue(manager.connect(factory))
            assertTrue(opened.await(2, TimeUnit.SECONDS))
            manager.disconnect(awaitMillis = 10)
            assertFalse("a stopped worker must keep the session slot", manager.connect(factory))

            release.countDown()
            val deadline = System.currentTimeMillis() + 2_000
            while (manager.state.value !is SessionState.Idle && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertTrue(manager.state.value is SessionState.Idle)
            assertTrue(manager.connect(factory))
        } finally {
            release.countDown()
            manager.disconnect(awaitMillis = 2_000)
        }
    }
}
