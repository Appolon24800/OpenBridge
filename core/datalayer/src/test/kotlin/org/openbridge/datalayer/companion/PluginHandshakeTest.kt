package org.openbridge.datalayer.companion

import com.squareup.wire.ProtoReader
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.session.LoopbackFactory
import org.openbridge.datalayer.session.MemoryKeyValueStore
import org.openbridge.datalayer.session.SeqIdStore
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.StreamPair
import org.openbridge.datalayer.session.awaitState
import org.openbridge.datalayer.session.startWatch
import org.openbridge.datalayer.session.testIdentity
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableConnection
import org.openbridge.transport.proto.Connect
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The golden bytes are RPC bodies the stock Galaxy S21 put on the wire on 2026-11-27
 * (captures/2026-11-27_stock-transfer/hci.log, decoded with tools/datalayer_trace.py --json), packets
 * 1748 to 1796. They hold settings keys, offsets, dates and public firmware versions only. The bodies
 * with the phone's name are written out here with made-up values for this phone and the watch.
 */
class PluginHandshakeTest {
    private val managers = mutableListOf<SessionManager>()
    private val watches = mutableListOf<WearableConnection>()

    @After
    fun tearDown() {
        managers.forEach { it.disconnect(awaitMillis = 3_000) }
        watches.forEach { it.close() }
    }

    // ------------------------------------------------------------------ the bodies

    @Test
    fun theBurstIsTheStockSequence() {
        val burst = burst()
        assertEquals(PluginHandshake.PATHS, burst.map { it.first })
        assertEquals(12, burst.size)
    }

    @Test
    fun theConstantBodiesAreTheStockBytes() {
        val burst = burst()
        assertEquals(S21_SETTINGS, hex(burst[0].second)) // packet 1748
        assertEquals(S21_QUICKACTION, hex(burst[3].second)) // packet 1768
        assertEquals(S21_PACKAGES, hex(burst[4].second)) // packet 1769
        assertEquals(S21_ACTIVE_INFO, hex(burst[5].second)) // packet 1769
        assertEquals(S21_CONNECTION, hex(burst[7].second)) // packet 1773
        assertEquals(S21_WIDGET, hex(burst[8].second)) // packet 1790
        assertEquals(S21_NOTIFICATION_BRIDGE, hex(burst[9].second)) // packet 1792
        assertEquals(S21_NOWBAR, hex(burst[11].second)) // packet 1796
    }

    @Test
    fun theFeatureExchangeCarriesThePhoneName() {
        assertEquals(FEATURE_EXCHANGE, String(burst()[2].second, Charsets.UTF_8))
    }

    @Test
    fun theStatusExchangeCarriesThePluginVersion() {
        // The capture's phone at its clock gives packet 1772, byte for byte.
        assertEquals(S21_STATUS_EXCHANGE, hex(burst(S21, S21_STATUS_TIME, S21_WATCH)[6].second))

        val body = String(burst()[6].second, Charsets.UTF_8)
        assertTrue(body, body.contains("\"pluginVersion\":\"${PluginInfo.STOCK_PLUGIN_VERSION}\""))
        assertTrue(body, body.contains("\"SDKVersion\":\"${PHONE.sdkVersion}\""))
        assertTrue(body, body.contains("\"swVersion\":\"${PHONE.swVersion}\""))
        assertTrue(body, body.contains("\"deviceId\":\"$WATCH\""))
    }

    @Test
    fun theLocaleExtensionHasNoPrefix() {
        val posix = phone(locale = Locale.forLanguageTag("en-US-u-va-posix"))
        val body = String(burst(posix)[6].second, Charsets.UTF_8)
        assertTrue(body, body.contains("\"localeUnicodeExtension\":\"va-posix\""))
    }

    @Test
    fun theTimeZoneSettingsFollowTheStockFormula() {
        // Packet 1749: at the capture's clock the body is the stock one, byte for byte.
        assertEquals(S21_TIMEZONE, hex(burst(S21, S21_TIMEZONE_TIME, S21_WATCH)[1].second))

        // Winter in New York, with the change ten days ahead: the offset after it is the one ten days later.
        val march = 1_804_507_200_000L // 2027-03-08T12:00:00Z
        val newYork = phone(timeZone = TimeZone.getTimeZone("America/New_York"))
        assertEquals(
            listOf(
                Triple("settings.CURRENT_UTC_OFFSET", 6L, -18_000_000L),
                Triple("settings.OFFSET_AFTER_TIME_CHANGE", 6L, -14_400_000L),
                Triple("settings.OFFSET_CALC_DATE", 5L, march),
                Triple("settings.RAW_UTC_OFFSET", 6L, -18_000_000L),
                Triple("settings.TIME_CHANGE_DATE", 5L, 1_805_007_600_000L), // 2027-03-14T07:00:00Z
                Triple("settings.TIME_ZONE", 2L, "America/New_York"),
            ),
            readSettings(burst(newYork, march)[1].second),
        )

        // A zone without changes reports none.
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals(Long.MAX_VALUE, PluginHandshake.nextTransition(utc, march))
        assertEquals(0, PluginHandshake.offsetAfterTimeChange(utc, march))
    }

    @Test
    fun theCommandAndTheBatteryRefreshHaveTheStockShape() {
        assertEquals(listOf(Triple("settings.COMMAND", 6L, 0L)), readSettings(burst()[0].second))
        assertEquals(listOf(Triple("request_id", 5L, NOW)), readSettings(burst()[10].second))
    }

    // ------------------------------------------------------------------ on the wire

    @Test
    fun theWatchReceivesTheBurstAfterTheHandshakeAsThePlugin() {
        val factory = LoopbackFactory()
        val watch = RecordingWatch()
        val lines = CopyOnWriteArrayList<String>()
        val handshake = PluginHandshake({ PHONE }, clock = { NOW }, watchBluetoothAddress = { WATCH_ADDRESS }, onMessage = { lines += it })
        val manager = manager(handshake)
        assertTrue(manager.connect(factory))
        watchOn(factory, watch)
        awaitState(manager) { it is SessionState.Connected }

        val rpcs = awaitEvents(watch.rpcs, PluginHandshake.PATHS.size)
        assertEquals(PluginHandshake.PATHS, rpcs.map { it.path })
        // Our Connect, our SyncStart, then the burst.
        assertEquals(
            listOf("handshake", "sync_start") + PluginHandshake.PATHS.map { "rpc:$it" },
            awaitEvents(watch.events, 2 + PluginHandshake.PATHS.size),
        )
        for (rpc in rpcs) {
            assertEquals("com.samsung.wearable.watch6plugin", rpc.packageName)
            assertEquals("9ca5170f381919dfe0446fcdab18b19a143b3163", rpc.signatureDigest)
            assertEquals(WATCH, rpc.targetNodeId)
            assertEquals(PHONE_NODE, rpc.sourceNodeId)
        }
        assertEquals((1..PluginHandshake.PATHS.size).map(Int::toString), rpcs.map { it.requestId.toString() })
        val feature = String(rpcs[2].rawData!!.toByteArray(), Charsets.UTF_8)
        assertTrue(feature, feature.contains("\"deviceName\":\"${PHONE.deviceName}\""))
        assertTrue(feature, feature.contains("\"deviceId\":\"$WATCH\""))
        assertTrue(feature, feature.contains("\"deviceBtName\":\"$WATCH_ADDRESS\""))
        val status = String(rpcs[6].rawData!!.toByteArray(), Charsets.UTF_8)
        assertTrue(status, status.contains("\"msgId\":\"status_exchange\""))
        assertTrue(status, status.contains("\"pluginVersion\":\"${PluginInfo.STOCK_PLUGIN_VERSION}\""))
        // One log line per message.
        assertEquals(burst().map { (path, data) -> "$path (${data.size} bytes)" }, lines.toList())
    }

    @Test
    fun inTheListenerChainTheRecordsFollowTheBurst() {
        val factory = LoopbackFactory()
        val watch = RecordingWatch()
        val chain = CompanionAdvertiser(
            CompanionProfile.SAMSUNG_WATCH6_PLUGIN,
            SeqIdStore(MemoryKeyValueStore()),
            delegate = PluginHandshake({ PHONE }, clock = { NOW }),
        )
        val manager = manager(chain)
        manager.connect(factory)
        watchOn(factory, watch)
        awaitState(manager) { it is SessionState.Connected }

        // The handshake sends the burst. The advertiser publishes its records on the watch's SyncStart.
        assertEquals(
            listOf("handshake", "sync_start") + PluginHandshake.PATHS.map { "rpc:$it" } +
                listOf("data:wcs_extension%252Fwcs_extension_for_wearable", "data:w_apps_media_controller", "data:adaptive_media_bridging", "data:trusted_packages"),
            awaitEvents(watch.events, 6 + PluginHandshake.PATHS.size),
        )
    }

    @Test
    fun everyCallbackStillReachesTheRestOfTheChain() {
        val factory = LoopbackFactory()
        val rest = RecordingDelegate()
        val handshake = PluginHandshake({ PHONE }, delegate = rest, clock = { NOW })
        val manager = manager(handshake)
        manager.connect(factory)
        watchOn(factory, RecordingWatch())
        awaitState(manager) { it is SessionState.Connected }

        // What the watch sends once the session is up: its sync, a request, an item.
        val watch = watches.last()
        watch.send(RootMessage(syncStart = SyncStart(receivedSeqId = -1L, version = 2)))
        watch.send(
            RootMessage(
                rpcRequest = Request(
                    packageName = "com.samsung.android.wcs.extension",
                    targetNodeId = PHONE_NODE,
                    sourceNodeId = WATCH,
                    path = "/wcs_extension/internal/feature",
                    rawData = "{}".encodeUtf8(),
                ),
            ),
        )
        watch.send(RootMessage(setDataItem = SetDataItem(packageName = "com.samsung.android.wcs.extension", uri = "wear://$PHONE_NODE/probe")))
        // The watch's Connect, the SyncStart of its own handshake, then the three messages above. The watch
        // answers each RPC of the burst with a heartbeat, which is not part of this order.
        val expected = listOf(
            "handshake $WATCH",
            "sync_start",
            "sync_start",
            "rpc /wcs_extension/internal/feature",
            "data wear://$PHONE_NODE/probe",
        )
        val heartbeats = PluginHandshake.PATHS.size
        val seen = awaitEvents(rest.events, expected.size + heartbeats)
        assertEquals(expected, seen.filter { it != "heartbeat" })
        assertEquals(heartbeats, seen.count { it == "heartbeat" })
        // Every inbound message also passes the raw tap: the five above and the heartbeats.
        assertEquals(expected.size + heartbeats, rest.messages.get())

        watch.close()
        assertEquals("disconnected", awaitEvents(rest.events, expected.size + heartbeats + 1).last())
    }

    @Test
    fun aDisabledHandshakeSendsNothing() {
        val factory = LoopbackFactory()
        val watch = RecordingWatch()
        val rest = RecordingDelegate()
        val handshake = PluginHandshake({ PHONE }, delegate = rest, enabled = { false }, clock = { NOW })
        val manager = manager(handshake)
        manager.connect(factory)
        watchOn(factory, watch)
        awaitState(manager) { it is SessionState.Connected }
        assertEquals(listOf("handshake $WATCH", "sync_start"), awaitEvents(rest.events, 2))
        Thread.sleep(300)
        assertTrue(watch.rpcs.isEmpty())
    }

    @Test
    fun theBurstIsSentOncePerConnection() {
        val factory = LoopbackFactory()
        val lines = CopyOnWriteArrayList<String>()
        val handshake = PluginHandshake({ PHONE }, clock = { NOW }, onMessage = { lines += it })
        val manager = manager(handshake)
        manager.connect(factory)
        val first = RecordingWatch()
        watchOn(factory, first)
        val connected = awaitState(manager) { it is SessionState.Connected } as SessionState.Connected
        awaitEvents(first.rpcs, PluginHandshake.PATHS.size)
        assertEquals(PluginHandshake.PATHS.size, lines.size)

        // A second Connect of the watch completes the handshake again. The burst does not repeat.
        watches.last().send(RootMessage(connect = connected.remoteConnect))
        Thread.sleep(300)
        assertEquals(PluginHandshake.PATHS.size, first.rpcs.size)
        assertEquals(PluginHandshake.PATHS.size, lines.size)

        // The next connection gets the burst again.
        watches.last().close()
        val second = RecordingWatch()
        watchOn(factory, second)
        awaitState(manager) { it is SessionState.Connected && it.session == 2 }
        assertEquals(PluginHandshake.PATHS.size, awaitEvents(second.rpcs, PluginHandshake.PATHS.size).size)
        assertEquals(2 * PluginHandshake.PATHS.size, lines.size)
    }

    @Test
    fun aPhoneValueThatCannotBeReadDoesNotStopTheChain() {
        val factory = LoopbackFactory()
        val rest = RecordingDelegate()
        val lines = CopyOnWriteArrayList<String>()
        val handshake = PluginHandshake({ error("no phone here") }, delegate = rest, onMessage = { lines += it })
        val manager = manager(handshake)
        manager.connect(factory)
        watchOn(factory, RecordingWatch())
        awaitState(manager) { it is SessionState.Connected }

        assertEquals(listOf("handshake $WATCH", "sync_start"), awaitEvents(rest.events, 2))
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("not sent: "))
    }

    // ------------------------------------------------------------------ helpers

    private fun burst(info: PluginInfo = PHONE, now: Long = NOW, watch: String = WATCH, address: String = WATCH_ADDRESS) =
        PluginHandshake.messages(info, watch, now, address)

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun manager(listener: TransportListener) =
        SessionManager({ testIdentity() }, listener = listener, gracefulCloseTimeoutMillis = 2_000).also { managers += it }

    private fun watchOn(factory: LoopbackFactory, listener: TransportListener) {
        val end: StreamPair = factory.watchEnds.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no link was opened")
        watches += startWatch(end, listener)
    }

    /** Waits until [events] holds [count] items (five seconds at most) and returns them in order. */
    private fun <T> awaitEvents(events: LinkedBlockingQueue<T>, count: Int): List<T> {
        val deadline = System.currentTimeMillis() + 5_000
        while (events.size < count && System.currentTimeMillis() < deadline) Thread.sleep(5)
        return events.toList()
    }

    /** Reads a settings body back with Wire's reader: key, type and value (a long or a string) of each entry. */
    private fun readSettings(bytes: ByteArray): List<Triple<String, Long, Any>> {
        val reader = ProtoReader(Buffer().write(bytes))
        val entries = mutableListOf<Triple<String, Long, Any>>()
        val token = reader.beginMessage()
        while (true) {
            when (reader.nextTag()) {
                -1 -> return entries.also { reader.endMessageAndGetUnknownFields(token) }
                1 -> entries += readEntry(reader)
                else -> reader.skip()
            }
        }
    }

    private fun readEntry(reader: ProtoReader): Triple<String, Long, Any> {
        var key = ""
        var type = 0L
        var value: Any = 0L
        val token = reader.beginMessage()
        entry@ while (true) {
            when (reader.nextTag()) {
                -1 -> break@entry
                1 -> key = reader.readString()
                2 -> {
                    val typed = reader.beginMessage()
                    typed@ while (true) {
                        when (reader.nextTag()) {
                            -1 -> break@typed
                            1 -> type = reader.readVarint64()
                            2 -> value = readValue(reader)
                            else -> reader.skip()
                        }
                    }
                    reader.endMessageAndGetUnknownFields(typed)
                }
                else -> reader.skip()
            }
        }
        reader.endMessageAndGetUnknownFields(token)
        return Triple(key, type, value)
    }

    /** The value message: the value sits in the field of its type (2 for a string, 5 or 6 for a number). */
    private fun readValue(reader: ProtoReader): Any {
        val token = reader.beginMessage()
        var value: Any = 0L
        value@ while (true) {
            when (val tag = reader.nextTag()) {
                -1 -> break@value
                2 -> value = reader.readString()
                5, 6 -> value = reader.readVarint64()
                else -> throw AssertionError("unexpected value field $tag")
            }
        }
        reader.endMessageAndGetUnknownFields(token)
        return value
    }

    /** The watch end of a loopback link, recording what the phone sends, in order. */
    private class RecordingWatch : TransportListener {
        val rpcs = LinkedBlockingQueue<Request>()
        val events = LinkedBlockingQueue<String>()

        override fun onHandshakeComplete(connection: TransportConnection, remote: Connect) {
            events += "handshake"
        }

        override fun onSyncStart(connection: TransportConnection, syncStart: SyncStart) {
            events += "sync_start"
        }

        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcs += request
            events += "rpc:${request.path}"
        }

        override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
            events += "data:${item.uri?.substringAfterLast('/')}"
        }

        override fun onHeartbeat(connection: TransportConnection) {
            events += "heartbeat"
        }
    }

    /** The rest of the listener chain: records every callback it is given. */
    private class RecordingDelegate : TransportListener {
        val events = LinkedBlockingQueue<String>()
        val messages = AtomicInteger()

        override fun onMessage(connection: TransportConnection, message: RootMessage) {
            messages.incrementAndGet()
        }

        override fun onHandshakeComplete(connection: TransportConnection, remote: Connect) {
            events += "handshake ${remote.id}"
        }

        override fun onSyncStart(connection: TransportConnection, syncStart: SyncStart) {
            events += "sync_start"
        }

        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            events += "rpc ${request.path}"
        }

        override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
            events += "data ${item.uri}"
        }

        override fun onHeartbeat(connection: TransportConnection) {
            events += "heartbeat"
        }

        override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
            events += "disconnected"
        }
    }

    private companion object {
        const val PHONE_NODE = "0b1d9e00"
        const val WATCH = "77a7c400"
        const val WATCH_ADDRESS = "AA:BB:CC:DD:EE:FF"
        const val NOW = 1_795_800_000_000L
        const val S21_WATCH = "73be8fe4"

        /** The clocks of the capture: OFFSET_CALC_DATE of packet 1749 and "time" of packet 1772. */
        const val S21_TIMEZONE_TIME = 1_795_801_381_569L
        const val S21_STATUS_TIME = 1_795_801_381_809L

        /** This phone as the engine describes it, with a made-up build id. */
        val PHONE = phone()

        private fun phone(
            locale: Locale = Locale.US,
            timeZone: TimeZone = TimeZone.getTimeZone("Europe/Paris"),
        ) = PluginInfo(
            deviceName = "Pixel 10a",
            modelNumber = "Pixel 10a",
            vendor = "google",
            isTablet = false,
            locale = locale,
            timeZone = timeZone,
            devicePlatformVersion = "16",
            sdkVersion = 36,
            swVersion = "BP21.250605.031",
        )

        /** The capture's phone, as packets 1752 and 1772 describe it. */
        val S21 = PluginInfo(
            deviceName = "Galaxy S21 5G",
            modelNumber = "SM-G991U1",
            vendor = "samsung",
            isTablet = false,
            locale = Locale.US,
            timeZone = TimeZone.getTimeZone("Europe/Paris"),
            devicePlatformVersion = "15",
            sdkVersion = 35,
            swVersion = "AP3A.240905.015.A2.G991U1UESJHZB1",
            oneUiVersion = 70_000,
            simCountry = "fr",
        )

        /** The shape of packet 1752, with the values of [PHONE], the watch of this test and [NOW]. */
        const val FEATURE_EXCHANGE =
            """{"data":{"deviceBtName":"AA:BB:CC:DD:EE:FF","screenWidth":"1080","screenHeight":"2340",""" +
                """"deviceName":"Pixel 10a","modelNumber":"Pixel 10a","vender":"google","isTablet":"false","csc":"",""" +
                """"locale":"en_US","timezone":"Europe/Paris","time":"1795800000000","sepLiteDevice":"false"},""" +
                """"deviceId":"77a7c400","msgId":"feature_exchange","msgType":2,"reason":0,"result":0}"""

        // Packet 1748
        const val S21_SETTINGS = "0a1a0a1073657474696e67732e434f4d4d414e441206080612023000"

        // Packet 1749
        const val S21_TIMEZONE =
            "0a280a1b73657474696e67732e43555252454e545f5554435f4f46465345541209080612053080dddb010a2e0a217365" +
                "7474696e67732e4f46465345545f41465445525f54494d455f4348414e47451209080612053080dddb010a280a197365" +
                "7474696e67732e4f46465345545f43414c435f44415445120b0805120728c1f5e9f0a1340a240a1773657474696e6773" +
                "2e5241575f5554435f4f46465345541209080612053080dddb010a280a1973657474696e67732e54494d455f4348414e" +
                "47455f44415445120b080512072880d596cdc8340a280a1273657474696e67732e54494d455f5a4f4e4512120802120e" +
                "120c4575726f70652f5061726973"

        // Packet 1768
        const val S21_QUICKACTION = "7b226d73674964223a22717569636b5f73657474696e6773222c226d736754797065223a302c2264617461223a7b7d7d"

        // Packet 1769
        const val S21_PACKAGES = "7b2264617461223a22222c226d73674964223a2277617070736c697374222c226d736754797065223a307d"

        // Packet 1769
        const val S21_ACTIVE_INFO =
            "7b2264617461223a7b226973537570706f72744c61756e6368416464517569636b526573706f6e736573223a74727565" +
                "2c226d6178696d756d517569636b526573706f6e7365734974656d223a33307d2c226d73674964223a22616374697665" +
                "5f696e666f222c226d736754797065223a342c22726561736f6e223a302c22726573756c74223a307d"

        // Packet 1772
        const val S21_STATUS_EXCHANGE =
            "7b2264617461223a7b226c6f63616c654c616e6775616765223a22656e222c226c6f63616c65526567696f6e223a2255" +
                "53222c226c6f63616c6556617269616e74223a22222c226c6f63616c65556e69636f6465457874656e73696f6e223a22" +
                "222c226c6f63616c65536372697074223a22222c226662654d6f6465223a747275652c22706c7567696e56657273696f" +
                "6e223a22322e322e31332e3236303731303531222c226d6363223a22222c226d6e63223a22222c22646576696365506c" +
                "6174666f726d223a22616e64726f6964222c22646576696365506c6174666f726d56657273696f6e223a223135222c22" +
                "6f6e65556956657273696f6e223a37303030302c22737756657273696f6e223a22415033412e3234303930352e303135" +
                "2e41322e4739393155315545534a485a4231222c2253444b56657273696f6e223a223335222c2274696d657a6f6e6522" +
                "3a224575726f70652f5061726973222c2274696d65223a313739353830313338313830392c2273696d436f756e747279" +
                "223a226672222c22726f616d696e67537461747573223a66616c73657d2c226465766963654964223a22373362653866" +
                "6534222c226d73674964223a227374617475735f65786368616e6765222c226d736754797065223a322c22726561736f" +
                "6e223a302c22726573756c74223a307d"

        // Packet 1773
        const val S21_CONNECTION = "7b226d73674964223a227365745f6465766963655f61637469766174696f6e222c226d736754797065223a312c2264617461223a7b22656e61626c65223a747275657d7d"

        // Packet 1790
        const val S21_WIDGET = "7b226d73674964223a2261646461626c655f74696c655f696e666f222c226d736754797065223a307d"

        // Packet 1792
        const val S21_NOTIFICATION_BRIDGE =
            "7b226d73674964223a226e6f74696669636174696f6e5f666561747572655f65786368616e6765222c226d7367547970" +
                "65223a302c2264617461223a7b2276657273696f6e223a22312e302e30222c22766f6970223a747275652c226d757465" +
                "50656e64696e67223a747275652c226d756c746955736572223a747275652c2270686f6e654163746976655374617475" +
                "73223a66616c73657d7d"

        // Packet 1796
        const val S21_NOWBAR =
            "7b226d73674964223a22726571756573745f7061636b6167655f6c6973745f757064617465222c2273656e646572223a" +
                "226d6f62696c65222c226d736754797065223a302c2264617461223a7b7d7d"
    }
}
