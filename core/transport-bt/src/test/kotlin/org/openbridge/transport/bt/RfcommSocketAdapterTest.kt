// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RfcommSocketAdapterTest {
    private fun connected(): Pair<FakeRfcomm, RfcommSocketAdapter> {
        val fake = FakeRfcomm()
        fake.connect()
        return fake to RfcommSocketAdapter(fake)
    }

    @Test
    fun streamsAreDelegated() {
        val (fake, socket) = connected()
        // Length-prefixed frame the way StreamFrameLink writes it (u32 BE + body).
        DataOutputStream(socket.getOutputStream()).apply { writeInt(3); write(byteArrayOf(1, 2, 3)); flush() }
        assertArrayEquals(byteArrayOf(0, 0, 0, 3, 1, 2, 3), fake.written.toByteArray())

        fake.feed(byteArrayOf(0, 0, 0, 2, 9, 8))
        val input = DataInputStream(socket.getInputStream())
        assertEquals(2, input.readInt())
        assertEquals(9, input.read())
        assertEquals(8, input.read())
    }

    @Test
    fun stateFollowsDelegateAndClose() {
        val (fake, socket) = connected()
        assertTrue(socket.isConnected)
        assertTrue(socket.isBound)
        assertFalse(socket.isClosed)
        assertFalse(socket.isInputShutdown)

        socket.close()
        socket.close() // idempotent
        assertEquals(1, fake.closeCount)
        assertTrue(socket.isClosed)
        assertFalse(socket.isConnected)
        assertTrue(socket.isOutputShutdown)
        assertThrows<SocketException> { socket.getInputStream() }
        assertThrows<SocketException> { socket.getOutputStream() }
        assertThrows<SocketException> { socket.tcpNoDelay = true }
    }

    @Test
    fun notConnectedDelegateIsReportedAsDisconnected() {
        val socket = RfcommSocketAdapter(FakeRfcomm())
        assertFalse(socket.isConnected)
        assertFalse(socket.isClosed)
    }

    @Test
    fun closeUnblocksBlockedReader() {
        val (_, socket) = connected()
        val started = CountDownLatch(1)
        val result = AtomicReference<Throwable?>()
        val reader = Thread {
            started.countDown()
            try {
                socket.getInputStream().read()
            } catch (t: Throwable) {
                result.set(t)
            }
        }
        reader.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        Thread.sleep(50)
        socket.close()
        reader.join(2_000)
        assertFalse("reader still blocked", reader.isAlive)
        assertTrue(result.get() is IOException)
    }

    @Test
    fun tcpOnlyOperationsAreRejected() {
        val (_, socket) = connected()
        assertThrows<SocketException> { socket.connect(InetSocketAddress("127.0.0.1", 1)) }
        assertThrows<SocketException> { socket.connect(InetSocketAddress("127.0.0.1", 1), 10) }
        assertThrows<SocketException> { socket.bind(null) }
        assertThrows<SocketException> { socket.shutdownInput() }
        assertThrows<SocketException> { socket.shutdownOutput() }
        assertThrows<SocketException> { socket.sendUrgentData(1) }
        assertThrows<SocketException> { socket.soTimeout = 1000 }
        socket.soTimeout = 0
        assertEquals(0, socket.soTimeout)
    }

    @Test
    fun tcpKnobsAreRememberedWithoutEffect() {
        val (_, socket) = connected()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.sendBufferSize = 1234
        socket.receiveBufferSize = 4321
        socket.setSoLinger(true, 5)
        socket.trafficClass = 0x10
        assertTrue(socket.tcpNoDelay)
        assertTrue(socket.keepAlive)
        assertEquals(1234, socket.sendBufferSize)
        assertEquals(4321, socket.receiveBufferSize)
        assertEquals(5, socket.soLinger)
        assertEquals(0x10, socket.trafficClass)
        socket.setSoLinger(false, 0)
        assertEquals(-1, socket.soLinger)
    }

    @Test
    fun addressesAreBluetoothAddresses() {
        val fake = FakeRfcomm(remoteAddress = "aa:bb:cc:dd:ee:01")
        val socket: Socket = RfcommSocketAdapter(fake)
        val remote = socket.remoteSocketAddress as BluetoothSocketAddress
        assertEquals("AA:BB:CC:DD:EE:01", remote.address)
        assertEquals(WearUuids.DATA_LAYER, remote.serviceUuid)
        assertEquals("bt://AA:BB:CC:DD:EE:01/5e8945b0-9525-11e3-a5e2-0800200c9a66", remote.toString())
        assertNull(socket.inetAddress)
        assertNull(socket.localSocketAddress)
        assertEquals(0, socket.port)
        assertEquals(-1, socket.localPort)
    }

    @Test
    fun bluetoothAddressHelpers() {
        assertTrue(BluetoothAddresses.isValid("00:11:22:aa:BB:cc"))
        assertFalse(BluetoothAddresses.isValid("00:11:22:aa:BB"))
        assertFalse(BluetoothAddresses.isValid("00-11-22-33-44-55"))
        assertEquals("00:11:22:AA:BB:CC", BluetoothAddresses.normalize("00:11:22:aa:bb:cc"))
        val bytes = BluetoothAddresses.toBytes("01:23:45:67:89:AB")
        assertArrayEquals(byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte()), bytes)
        assertEquals("01:23:45:67:89:AB", BluetoothAddresses.fromBytes(bytes))
        assertThrows<IllegalArgumentException> { BluetoothAddresses.normalize("nope") }
    }
}

internal inline fun <reified T : Throwable> assertThrows(block: () -> Unit): T {
    try {
        block()
    } catch (t: Throwable) {
        if (t is T) return t
        throw AssertionError("expected ${T::class.java.simpleName}, got $t", t)
    }
    fail("expected ${T::class.java.simpleName}, nothing was thrown")
    throw IllegalStateException()
}
