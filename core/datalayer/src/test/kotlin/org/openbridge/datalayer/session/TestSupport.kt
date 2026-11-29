package org.openbridge.datalayer.session

import org.junit.Assert.fail
import org.openbridge.transport.ConnectionRole
import org.openbridge.transport.StreamFrameLink
import org.openbridge.transport.TransportConfig
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableConnection
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One-direction in-memory byte pipe. Unlike java.io.Piped*Stream it does not care which threads read and
 * write. close() makes pending and future reads return EOF (after the buffered bytes, unless [abort]).
 */
class Pipe {
    private val lock = Object()
    private val buffer = ArrayDeque<Byte>()
    private var closed = false
    private var aborted = false

    val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            synchronized(lock) {
                while (buffer.isEmpty() && !closed) lock.wait()
                if (aborted) throw IOException("pipe closed")
                if (buffer.isEmpty()) return -1
                var n = 0
                while (n < len && buffer.isNotEmpty()) b[off + n++] = buffer.removeFirst()
                return n
            }
        }

        override fun close() = abort()
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            synchronized(lock) {
                if (closed) throw IOException("pipe closed")
                for (i in off until off + len) buffer.addLast(b[i])
                lock.notifyAll()
            }
        }

        override fun close() = closeWrite()
    }

    /** Writer is done: the reader drains the buffer, then sees EOF. */
    fun closeWrite() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    /** Hard close: the reader sees an IOException immediately. */
    fun abort() = synchronized(lock) {
        closed = true
        aborted = true
        buffer.clear()
        lock.notifyAll()
    }
}

/** A full-duplex in-memory link: [phone] and [watch] ends. Closing either end closes the whole link. */
class LoopbackLink(label: String = "loopback") {
    private val toWatch = Pipe()
    private val toPhone = Pipe()
    private val closer = Closeable {
        toWatch.closeWrite()
        toPhone.closeWrite()
        // Let readers drain what was written (e.g. CLOSE frames), as a TCP FIN would.
    }
    val phone = StreamPair(toPhone.input, toWatch.output, closer, label)
    val watch = StreamPair(toWatch.input, toPhone.output, closer, "$label-watch")
}

/** A factory handing out loopback links; each link's watch end is offered to [watchEnds]. */
class LoopbackFactory(override val description: String = "LOOPBACK") : StreamPairFactory {
    val watchEnds = LinkedBlockingQueue<StreamPair>()
    val opens = AtomicInteger()

    @Volatile var failNext = 0

    @Volatile var gate: java.util.concurrent.CountDownLatch? = null

    override fun open(): StreamPair {
        gate?.let { if (!it.await(10, TimeUnit.SECONDS)) throw IOException("gate timeout") }
        opens.incrementAndGet()
        if (failNext > 0) {
            failNext--
            throw IOException("simulated connect failure")
        }
        val link = LoopbackLink("loopback#${opens.get()}")
        watchEnds.put(link.watch)
        return link.phone
    }
}

/** Starts a watch-role core/transport connection on [end] (the fake watch for unit tests). */
fun startWatch(
    end: StreamPair,
    listener: TransportListener = object : TransportListener {},
    nodeId: String = "77a7c400",
    configure: (TransportConfig) -> TransportConfig = { it },
): WearableConnection {
    val config = configure(
        TransportConfig(
            role = ConnectionRole.WATCH,
            localConnect = TransportConfig.microgConnect(nodeId = nodeId, name = "FakeWatch"),
        ),
    )
    return WearableConnection(StreamFrameLink(end.input, end.output, end.closeable), config, listener).also { it.start() }
}

fun awaitState(manager: SessionManager, timeoutMs: Long = 5_000, what: String = "state", predicate: (SessionState) -> Boolean): SessionState {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        val s = manager.state.value
        if (predicate(s)) return s
        Thread.sleep(5)
    }
    fail("Timed out waiting for $what; last state = ${manager.state.value}")
    error("unreachable")
}

fun testIdentity(): NodeIdentity = NodeIdentity(nodeId = "0b1d9e00", name = "OpenBridgeTest")
