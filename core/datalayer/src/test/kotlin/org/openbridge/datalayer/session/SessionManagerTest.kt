package org.openbridge.datalayer.session

import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.transport.ConnectionRole
import org.openbridge.transport.ConnectionState
import org.openbridge.transport.Frame
import org.openbridge.transport.StreamFrameLink
import org.openbridge.transport.TransportConfig
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableChannel
import org.openbridge.transport.WearableConnection
import org.openbridge.transport.proto.AccountMatch
import org.openbridge.transport.proto.Connect
import org.openbridge.transport.proto.AccountMatch.Operation
import org.openbridge.transport.proto.ControlMessage
import org.openbridge.transport.proto.MessagePiece
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SyncStart
import org.openbridge.transport.proto.WatchAccount
import java.io.EOFException
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class SessionManagerTest {
    private val managers = mutableListOf<SessionManager>()
    private val watches = mutableListOf<WearableConnection>()

    @After
    fun tearDown() {
        managers.forEach { it.disconnect(awaitMillis = 3_000) }
        watches.forEach { it.close() }
    }

    private fun manager(
        handshake: HandshakeConfig = HandshakeConfig(),
        reconnect: ReconnectPolicy = ReconnectPolicy(initialDelayMillis = 50, maxDelayMillis = 200),
        listener: TransportListener = object : TransportListener {},
    ) = SessionManager({ testIdentity() }, handshake, reconnect, listener = listener, gracefulCloseTimeoutMillis = 2_000)
        .also { managers += it }

    private fun watchOn(factory: LoopbackFactory, listener: TransportListener = object : TransportListener {}): WearableConnection {
        val end = factory.watchEnds.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no link was opened")
        return startWatch(end, listener).also { watches += it }
    }

    @Test
    fun handshakeCompletes_withConfiguredConnectFields_andStatesInOrder() {
        val factory = LoopbackFactory().apply { gate = CountDownLatch(1) }
        val hs = HandshakeConfig(unknown4 = 9, peerVersion = 7, peerMinimumVersion = 5, syncStartVersion = 3)
        val m = manager(handshake = hs)
        assertEquals(SessionState.Idle, m.state.value)
        assertTrue(m.connect(factory))
        assertFalse("second connect while running is refused", m.connect(factory))

        // Link phase: the factory is blocked.
        val link = awaitState(m) { it is SessionState.Connecting } as SessionState.Connecting
        assertEquals(SessionState.Phase.LINK, link.phase)
        assertEquals(1, link.attempt)
        factory.gate!!.countDown()

        // Handshake phase: read the phone's hello raw, before any watch replies.
        val end = factory.watchEnds.poll(5, TimeUnit.SECONDS)!!
        val raw = StreamFrameLink(end.input, end.output, end.closeable)
        val connect = decode(raw.readFrame()).connect
        assertNotNull("phone (PHONE role) sends Connect first", connect)
        assertEquals("0b1d9e00", connect!!.id)
        assertEquals("OpenBridgeTest", connect.name)
        assertEquals(9, connect.unknown4)
        assertEquals(7, connect.peerVersion)
        assertEquals(5, connect.peerMinimumVersion)
        assertEquals(0L, connect.peerAndroidId)
        assertEquals("0b1d9e00", connect.networkId)
        val hsState = awaitState(m) { it is SessionState.Connecting && it.phase == SessionState.Phase.HANDSHAKE }
        assertEquals(link.session, (hsState as SessionState.Connecting).session)

        // Now let a watch-role connection answer on the same link (it speaks first since it already "saw" our Connect).
        val watch = WearableConnection(
            raw,
            TransportConfig(
                role = ConnectionRole.WATCH,
                localConnect = TransportConfig.microgConnect("77a7c400", "FakeWatch"),
                sendConnectOnStart = true,
            ),
            object : TransportListener {},
        ).also { watches += it; it.start() }
        val connected = awaitState(m) { it is SessionState.Connected } as SessionState.Connected
        assertEquals("77a7c400", connected.peerNodeId)
        assertEquals("FakeWatch", connected.remoteConnect.name)
        assertEquals(ConnectionState.ESTABLISHED, m.connection!!.state)

        // Our SyncStart carries the configured version.
        val deadline = System.currentTimeMillis() + 5_000
        while (watch.remoteSyncStart == null && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertEquals(3, watch.remoteSyncStart?.version)

        m.disconnect()
        assertEquals(SessionState.Idle, m.state.value)
        assertNull(m.connection)
    }

    @Test
    fun reconnectsAfterDrop_withNewSession() {
        val factory = LoopbackFactory()
        val m = manager(reconnect = ReconnectPolicy(initialDelayMillis = 400, maxDelayMillis = 400))
        m.connect(factory, retryBeforeFirstHandshake = false)
        val first = watchOn(factory)
        val c1 = awaitState(m) { it is SessionState.Connected } as SessionState.Connected

        first.close() // the watch drops the link
        val re = awaitState(m, what = "Reconnecting") { it is SessionState.Reconnecting } as SessionState.Reconnecting
        assertEquals(2, re.nextAttempt)
        assertEquals(400L, re.delayMillis)
        assertTrue(re.reason, re.reason.startsWith("Link lost"))

        watchOn(factory)
        val c2 = awaitState(m) { it is SessionState.Connected } as SessionState.Connected
        assertTrue("new session id", c2.session > c1.session)
        assertEquals(2, factory.opens.get())
    }

    @Test
    fun firstHandshakeTimeout_stopsWithoutRetryWhenDisabled() {
        val factory = LoopbackFactory()
        val m = manager(handshake = HandshakeConfig(handshakeTimeoutMillis = 100))
        assertTrue(m.connect(factory, retryBeforeFirstHandshake = false))

        val failed = awaitState(m) { it is SessionState.Failed } as SessionState.Failed
        assertTrue(failed.reason, failed.reason.startsWith("No Connect from the peer"))
        assertEquals(1, factory.opens.get())
    }

    @Test
    fun immediateDropsAfterHandshake_countTowardRetryLimit() {
        val factory = LoopbackFactory()
        val m = manager(reconnect = ReconnectPolicy(maxAttempts = 2, initialDelayMillis = 10))
        m.connect(factory)

        repeat(2) {
            val watch = watchOn(factory)
            awaitState(m) { it is SessionState.Connected }
            watch.close()
        }

        val failed = awaitState(m) { it is SessionState.Failed } as SessionState.Failed
        assertTrue(failed.reason, failed.reason.contains("gave up after 2 attempt(s)"))
        assertEquals(2, factory.opens.get())
    }

    @Test
    fun phoneTransferMismatch_failsBeforeSyncWithoutRetrying() {
        val factory = LoopbackFactory()
        val m = manager()
        m.connect(factory)
        val end = factory.watchEnds.poll(5, TimeUnit.SECONDS)!!
        StreamFrameLink(end.input, end.output, end.closeable).use { link ->
            assertNotNull(decode(link.readFrame()).connect)
            val connect = TransportConfig.microgConnect("77a7c400", "FakeWatch").copy(isMigrating = true)
            val root = RootMessage(connect = connect)
            val piece = MessagePiece(data_ = root.encode().toByteString(), thisPiece = 1, totalPieces = 1)
            link.writeFrames(listOf(piece.encode()))

            val failed = awaitState(m) { it is SessionState.Failed } as SessionState.Failed
            assertTrue(failed.reason, failed.reason.contains("Peer is in phone transfer mode"))
            assertEquals(1, factory.opens.get())
            assertThrows(EOFException::class.java) { link.readFrame() }
        }
    }

    @Test(timeout = 15_000)
    fun phoneTransfer_keepsAccounts_waitsForWatchSync_andReconnectsNormally() {
        val factory = LoopbackFactory()
        val m = manager()
        val frames = Collections.synchronizedList(mutableListOf<FrameEvent>())
        m.addFrameListener { frames += it }
        val watch = TransportConfig.microgConnect("77a7c400", "FakeWatch")
        m.connect(factory, transferAccounts = setOf("watch@example.test"))
        val end = factory.watchEnds.poll(5, TimeUnit.SECONDS)!!
        StreamFrameLink(end.input, end.output, end.closeable).use { link ->
            assertEquals(true, decode(link.readFrame()).connect?.isMigrating)
            send(link, RootMessage(connect = watch.copy(isMigrating = true)))
            assertEquals(Operation.GET_ACCOUNTS, decode(link.readFrame()).controlMessage?.accountMatch?.operation)
            send(link, accountMatch(Operation.ACCOUNTS_RESPONSE, listOf(WatchAccount("watch@example.test"))))
            val removal = decode(link.readFrame()).controlMessage?.accountMatch
            assertEquals(Operation.REMOVE_ACCOUNTS, removal?.operation)
            assertEquals(emptyList<WatchAccount>(), removal?.accounts)
            send(link, accountMatch(Operation.REMOVE_ACCOUNTS_CONFIRM))
            assertTrue(m.state.value is SessionState.Connecting)
            send(link, RootMessage(syncStart = SyncStart(version = 2)))
            assertEquals(2, decode(link.readFrame()).syncStart?.version)
            awaitState(m) { it is SessionState.Connected }
            assertTrue("Transfer traffic must stay out of the frame logs", frames.isEmpty())
        }

        val next = factory.watchEnds.poll(5, TimeUnit.SECONDS)!!
        StreamFrameLink(next.input, next.output, next.closeable).use { link ->
            assertNull(decode(link.readFrame()).connect?.isMigrating)
            send(link, RootMessage(connect = watch))
            assertNotNull(decode(link.readFrame()).syncStart)
            awaitState(m) { it is SessionState.Connected }
        }
    }

    /** The watch answers the migrating hello and the phone asks for accounts; [closeLink] then ends the link. */
    private fun transferUpToAccountRequest(end: StreamPair, watch: Connect, closeLink: (StreamFrameLink) -> Unit) {
        StreamFrameLink(end.input, end.output, end.closeable).use { link ->
            assertEquals(true, decode(link.readFrame()).connect?.isMigrating)
            send(link, RootMessage(connect = watch.copy(isMigrating = true)))
            assertEquals(Operation.GET_ACCOUNTS, decode(link.readFrame()).controlMessage?.accountMatch?.operation)
            closeLink(link)
        }
    }

    @Test(timeout = 15_000)
    fun phoneTransfer_repeatsOnce_whenTheWatchClosesTheFirstLink() {
        val factory = LoopbackFactory()
        val m = manager(reconnect = ReconnectPolicy(initialDelayMillis = 50, maxDelayMillis = 200))
        val watch = TransportConfig.microgConnect("77a7c400", "FakeWatch")
        m.connect(factory, transferAccounts = setOf("watch@example.test"))
        transferUpToAccountRequest(factory.watchEnds.poll(5, TimeUnit.SECONDS)!!, watch) { it.close() }

        // Second link: the same exchange from the start, now to the end.
        val next = factory.watchEnds.poll(5, TimeUnit.SECONDS)!!
        StreamFrameLink(next.input, next.output, next.closeable).use { link ->
            assertEquals(true, decode(link.readFrame()).connect?.isMigrating)
            send(link, RootMessage(connect = watch.copy(isMigrating = true)))
            assertEquals(Operation.GET_ACCOUNTS, decode(link.readFrame()).controlMessage?.accountMatch?.operation)
            send(link, accountMatch(Operation.ACCOUNTS_RESPONSE, listOf(WatchAccount("watch@example.test"))))
            assertEquals(Operation.REMOVE_ACCOUNTS, decode(link.readFrame()).controlMessage?.accountMatch?.operation)
            send(link, accountMatch(Operation.REMOVE_ACCOUNTS_CONFIRM))
            send(link, RootMessage(syncStart = SyncStart(version = 2)))
            assertNotNull(decode(link.readFrame()).syncStart)
            awaitState(m) { it is SessionState.Connected }
        }
        assertEquals(2, factory.opens.get())
    }

    @Test(timeout = 15_000)
    fun phoneTransfer_secondClosedLink_endsTheRun() {
        val factory = LoopbackFactory()
        val m = manager(reconnect = ReconnectPolicy(initialDelayMillis = 50, maxDelayMillis = 200))
        val watch = TransportConfig.microgConnect("77a7c400", "FakeWatch")
        m.connect(factory, transferAccounts = setOf("watch@example.test"))
        transferUpToAccountRequest(factory.watchEnds.poll(5, TimeUnit.SECONDS)!!, watch) { it.close() }
        transferUpToAccountRequest(factory.watchEnds.poll(5, TimeUnit.SECONDS)!!, watch) { it.close() }

        val failed = awaitState(m) { it is SessionState.Failed } as SessionState.Failed
        assertTrue(failed.reason, failed.reason.contains("Link closed during handshake"))
        assertEquals("one repeat only", 2, factory.opens.get())
    }

    @Test(timeout = 15_000)
    fun phoneTransfer_cancelledByWatch_isNotRepeated() {
        val factory = LoopbackFactory()
        val m = manager(reconnect = ReconnectPolicy(initialDelayMillis = 50, maxDelayMillis = 200))
        val watch = TransportConfig.microgConnect("77a7c400", "FakeWatch")
        m.connect(factory, transferAccounts = setOf("watch@example.test"))
        val end = factory.watchEnds.poll(5, TimeUnit.SECONDS)!!
        StreamFrameLink(end.input, end.output, end.closeable).use { link ->
            assertEquals(true, decode(link.readFrame()).connect?.isMigrating)
            send(link, RootMessage(connect = watch.copy(isMigrating = true)))
            assertEquals(Operation.GET_ACCOUNTS, decode(link.readFrame()).controlMessage?.accountMatch?.operation)
            send(link, accountMatch(Operation.CANCEL))
        }
        val failed = awaitState(m) { it is SessionState.Failed } as SessionState.Failed
        assertTrue(failed.reason, failed.reason.contains("Watch rejected or interrupted the phone transfer"))
        assertEquals(1, factory.opens.get())
    }

    @Test(timeout = 15_000)
    fun phoneTransfer_rejectsUnmatchedAccountWithoutSendingRemoval() {
        val factory = LoopbackFactory()
        val m = manager()
        m.connect(factory, transferAccounts = setOf("watch@example.test"))
        val end = factory.watchEnds.poll(5, TimeUnit.SECONDS)!!
        StreamFrameLink(end.input, end.output, end.closeable).use { link ->
            assertEquals(true, decode(link.readFrame()).connect?.isMigrating)
            val watch = TransportConfig.microgConnect("77a7c400", "FakeWatch").copy(isMigrating = true)
            send(link, RootMessage(connect = watch))
            assertEquals(Operation.GET_ACCOUNTS, decode(link.readFrame()).controlMessage?.accountMatch?.operation)
            send(link, accountMatch(Operation.ACCOUNTS_RESPONSE, listOf(WatchAccount("other@example.test"))))
            val failed = awaitState(m) { it is SessionState.Failed } as SessionState.Failed
            assertTrue(failed.reason, failed.reason.contains("do not match all accounts on the watch"))
            assertEquals(1, factory.opens.get())
            assertThrows(EOFException::class.java) { link.readFrame() }
        }
    }

    @Test
    fun connectFailures_backOffExponentially_thenFailAtMaxAttempts() {
        val factory = LoopbackFactory().apply { failNext = 100 }
        val m = manager(reconnect = ReconnectPolicy(initialDelayMillis = 10, multiplier = 2.0, maxDelayMillis = 40, maxAttempts = 4))
        val seenDelays = Collections.synchronizedSet(LinkedHashSet<Long>())
        m.connect(factory)
        val deadline = System.currentTimeMillis() + 5_000
        while (m.state.value !is SessionState.Failed && System.currentTimeMillis() < deadline) {
            (m.state.value as? SessionState.Reconnecting)?.let { seenDelays += it.delayMillis }
            Thread.sleep(1)
        }
        val failed = m.state.value as SessionState.Failed
        assertTrue(failed.reason, failed.reason.contains("gave up after 4 attempt(s)"))
        assertTrue(failed.cause is IOException)
        assertEquals(4, factory.opens.get())
        assertEquals(listOf(10L, 20L, 40L), ReconnectPolicy(initialDelayMillis = 10, maxDelayMillis = 40).let { p -> (1..3).map(p::delayAfter) })
        assertTrue("observed backoff states: $seenDelays", seenDelays.isNotEmpty())

        // disconnect() acknowledges Failed and returns to Idle.
        m.disconnect()
        assertEquals(SessionState.Idle, m.state.value)
    }

    @Test
    fun backoffIsCancellable() {
        val factory = LoopbackFactory().apply { failNext = 1 }
        val m = manager(reconnect = ReconnectPolicy(initialDelayMillis = 60_000))
        m.connect(factory)
        awaitState(m) { it is SessionState.Reconnecting }
        val t0 = System.nanoTime()
        m.disconnect()
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertEquals(SessionState.Idle, m.state.value)
        assertTrue("disconnect took $tookMs ms", tookMs < 2_000)
        assertEquals(1, factory.opens.get())
    }

    @Test
    fun blockingOpenIsCancelled() {
        val factory = object : StreamPairFactory {
            val cancelled = CountDownLatch(1)
            override val description = "BLOCKING"
            override fun open(): StreamPair {
                cancelled.await(10, TimeUnit.SECONDS)
                throw IOException("cancelled")
            }
            override fun cancel() = cancelled.countDown()
        }
        val m = manager()
        m.connect(factory)
        awaitState(m) { it is SessionState.Connecting }
        m.disconnect()
        assertEquals(SessionState.Idle, m.state.value)
        assertEquals(0, factory.cancelled.count)
    }

    @Test
    fun handshakeTimeout_countsAsFailedAttempt() {
        val factory = LoopbackFactory()
        val m = manager(handshake = HandshakeConfig(handshakeTimeoutMillis = 200), reconnect = ReconnectPolicy(maxAttempts = 1))
        m.connect(factory)
        // A silent peer: reads nothing, says nothing.
        factory.watchEnds.poll(5, TimeUnit.SECONDS)!!
        val failed = awaitState(m) { it is SessionState.Failed } as SessionState.Failed
        assertTrue(failed.reason, failed.reason.startsWith("No Connect from the peer within 200 ms"))
    }

    @Test
    fun gracefulDisconnect_sendsChannelCloseBeforeSocketClose() {
        val factory = LoopbackFactory()
        val events = LinkedBlockingQueue<String>()
        val m = manager()
        m.connect(factory)
        val watch = watchOn(
            factory,
            object : TransportListener {
                override fun onChannelOpened(channel: WearableChannel) {
                    events += "open ${channel.path}"
                }

                override fun onChannelClosed(channel: WearableChannel, errorCode: Int?, closedByPeer: Boolean) {
                    events += "closed ${channel.channelId} code=$errorCode byPeer=$closedByPeer"
                }

                override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
                    events += "disconnected"
                }
            },
        )
        awaitState(m) { it is SessionState.Connected }
        val channel = m.connection!!.openChannel("/openbridge/test", "org.openbridge", null)
        channel.send("hi".toByteArray()).get(5, TimeUnit.SECONDS)
        assertEquals("open /openbridge/test", events.poll(5, TimeUnit.SECONDS))

        m.disconnect()
        assertEquals(SessionState.Idle, m.state.value)
        assertEquals("closed ${channel.channelId} code=0 byPeer=true", events.poll(5, TimeUnit.SECONDS))
        assertEquals("disconnected", events.poll(5, TimeUnit.SECONDS))
        assertTrue(watch.awaitClosed(5, TimeUnit.SECONDS))
        assertFalse(channel.isOpen)
        Thread.sleep(300)
        assertEquals("no reconnect after a local disconnect", 1, factory.opens.get())
    }

    @Test
    fun frameListener_seesBothDirections_inTestserverDumpFormat() {
        val factory = LoopbackFactory()
        val frames = Collections.synchronizedList(mutableListOf<FrameEvent>())
        val m = manager()
        m.addFrameListener { frames += it }
        m.connect(factory)
        watchOn(factory)
        awaitState(m) { it is SessionState.Connected }
        val deadline = System.currentTimeMillis() + 5_000
        while (frames.count { it.direction == FrameDirection.TX } < 2 && System.currentTimeMillis() < deadline) Thread.sleep(5)

        val snapshot = synchronized(frames) { frames.toList() }
        val tx = snapshot.filter { it.direction == FrameDirection.TX }
        val rx = snapshot.filter { it.direction == FrameDirection.RX }
        assertTrue(tx[0].describe(), tx[0].describe().contains("connect=Connect{id=0b1d9e00"))
        assertTrue(tx[1].describe(), tx[1].describe().contains("syncStart=SyncStart{"))
        assertTrue(rx[0].describe(), rx[0].describe().contains("connect=Connect{id=77a7c400"))
        assertTrue(tx[0].describe().startsWith("MessagePiece{piece=1/1, digest="))
        val csv = tx[0].csvLine().split(',')
        assertEquals(listOf("1", "TX", tx[0].payload.size.toString()), csv.take(3))
        assertEquals(tx[0].payload.size * 2, csv[3].length)
        assertTrue(tx[0].headerLine(), Regex("""^\d{4}-\d\d-\d\dT[\d:.]+Z \[s\d+ #0001] TX len=\d+ hex=[0-9a-f]+…?$""").matches(tx[0].headerLine()))
    }

    private fun decode(frame: Frame): RootMessage {
        val piece = MessagePiece.ADAPTER.decode((frame as Frame.Data).bytes)
        return RootMessage.ADAPTER.decode(piece.data_!!)
    }

    private fun send(link: StreamFrameLink, root: RootMessage) {
        val piece = MessagePiece(data_ = root.encode().toByteString(), thisPiece = 1, totalPieces = 1)
        link.writeFrames(listOf(piece.encode()))
    }

    private fun accountMatch(operation: Operation, accounts: List<WatchAccount> = emptyList()): RootMessage =
        RootMessage(controlMessage = ControlMessage(5, AccountMatch(operation, accounts)))
}
