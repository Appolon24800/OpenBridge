// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** In-memory [PendingRfcomm]: reads block until bytes are fed or the stream is closed, like a socket. */
internal class FakeRfcomm(
    override val remoteAddress: String = "AA:BB:CC:DD:EE:FF",
    override val serviceUuid: UUID? = WearUuids.DATA_LAYER,
    private val connectBehaviour: (FakeRfcomm) -> Unit = {},
) : PendingRfcomm {
    private val queue = LinkedBlockingQueue<Int>()
    val written = ByteArrayOutputStream()

    @Volatile var closed = false
        private set

    @Volatile var connected = false
        private set

    val connectEntered = CountDownLatch(1)
    var closeCount = 0
        private set

    fun feed(bytes: ByteArray) = bytes.forEach { queue.put(it.toInt() and 0xFF) }

    override val isConnected: Boolean get() = connected && !closed

    override val inputStream: InputStream = object : InputStream() {
        override fun read(): Int {
            if (closed) throw IOException("closed")
            val v = queue.take()
            if (v == CLOSED) throw IOException("socket closed")
            return v
        }
    }

    override val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            if (closed) throw IOException("closed")
            written.write(b)
        }
    }

    override fun connect() {
        connectEntered.countDown()
        connectBehaviour(this)
        if (closed) throw IOException("closed during connect")
        connected = true
    }

    /** Blocks the calling connect() until close() is called (simulates a slow page/SDP lookup). */
    fun blockUntilClosed() {
        while (!closed) closedLatch.await(10, TimeUnit.MILLISECONDS)
    }

    private val closedLatch = CountDownLatch(1)

    override fun close() {
        closeCount++
        closed = true
        closedLatch.countDown()
        queue.put(CLOSED)
    }

    private companion object {
        const val CLOSED = -1
    }
}
