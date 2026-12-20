package org.openbridge.datalayer.health

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class HealthMessagesTest {
    @Test
    fun readsTheEnvelopeOfTheWatch() {
        // The fields `gmf` writes (WearableMessageData), with a plain body.
        val text = "{\"message\":\"REQUEST\",\"sender\":\"wearable\",\"receiver\":\"shealth\",\"version\":5.03,\"sequence_num\":7," +
            "\"type\":\"com.samsung.shealth.sleep\",\"source_node\":\"73be8fe4\",\"destination_node\":\"shealth.phone\"," +
            "\"body\":\"{\\\"a\\\":1}\",\"extra\":\"kept\"}"
        val envelope = HealthEnvelope.decode(text)!!

        assertEquals("REQUEST", envelope.message)
        assertEquals("wearable", envelope.sender)
        assertEquals("shealth", envelope.receiver)
        assertEquals("com.samsung.shealth.sleep", envelope.type)
        assertEquals(7, envelope.sequence)
        assertEquals("73be8fe4", envelope.sourceNode)
        assertEquals("shealth.phone", envelope.destinationNode)
        assertEquals("{\"a\":1}", envelope.body)
        assertEquals("{\"a\":1}", envelope.bodyJson.toString())
        assertEquals("kept", envelope.fields.get("extra").asString)
        assertFalse(envelope.bodyWasCompressed)
    }

    @Test
    fun aBodyThatIsNotJsonStaysText() {
        val envelope = HealthEnvelope.decode("{\"message\":\"ERROR\",\"body\":\"not json\"}")!!
        assertEquals("not json", envelope.body)
        assertNull(envelope.bodyJson)
        // A message without a sequence has none.
        assertEquals(-1, envelope.sequence)
        // An object whose body is not a string is still an object of the protocol: its body is empty.
        val odd = HealthEnvelope.decode("{\"body\":5}")!!
        assertEquals("", odd.body)
        assertNull(odd.message)
    }

    @Test
    fun somethingElseThanAJsonObjectIsNotAnEnvelope() {
        assertNull(HealthEnvelope.decode("[1,2]"))
        assertNull(HealthEnvelope.decode("plain text"))
    }

    @Test
    fun aCompressedBodyIsInflated() {
        // What `nwf.k` writes: gzip of the UTF-8 body, Base64 without line breaks.
        val body = "{\"list\":[{\"heart_rate\":72,\"start_time\":1795000000000}]}"
        val compressed = HealthBodies.deflate(body)
        assertTrue(HealthBodies.isCompressed(compressed))
        assertFalse(HealthBodies.isCompressed(body))

        val envelope = HealthEnvelope.decode("{\"message\":\"NOTIFY\",\"sequence_num\":2,\"body\":\"$compressed\"}")!!
        assertEquals(body, envelope.body)
        assertTrue(envelope.bodyWasCompressed)
        assertEquals(72, (envelope.bodyJson as com.google.gson.JsonObject).getAsJsonArray("list")[0].asJsonObject.get("heart_rate").asInt)
    }

    @Test
    fun deflateWritesWhatTheWatchReads() {
        // `nwf.l`: Base64 decode, then gunzip.
        val body = "x".repeat(5_000) + "{\"type\":\"éà\"}"
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val watchStyle = Base64.getMimeDecoder().decode(HealthBodies.deflate(body))

        assertEquals(out.toByteArray().toList(), watchStyle.toList())
        assertEquals(body, HealthBodies.inflate(HealthBodies.deflate(body)))
    }

    @Test
    fun base64ThatIsNotGzipIsNotInflated() {
        val notGzip = Base64.getEncoder().encodeToString("hello".toByteArray())
        assertNull(HealthBodies.inflate(notGzip))
        // On the wire it stays what it was.
        assertEquals(notGzip, HealthEnvelope.decode("{\"body\":\"$notGzip\"}")!!.body)
        assertNull(HealthBodies.inflate(""))
        // The gzip of an empty text is a compressed empty body.
        assertEquals("", HealthBodies.inflate(HealthBodies.deflate("")))
    }

    @Test
    fun anInflatedBodyOverTheLimitIsRejected() {
        val oversized = HealthBodies.deflate("x".repeat(HealthBodies.MAX_INFLATED_BYTES + 1))

        assertNull(HealthBodies.inflate(oversized))
        assertNull(HealthEnvelope.decode("{\"body\":\"$oversized\"}"))
    }

    @Test
    fun theCheckStatusMessageOfTheProtocolDocument() {
        // docs/health/samsung-health-sync.md section 3: the body, the whole message, its node names.
        val body = "[{\"device_info\":[{\"device\":\"Pixel 10a\",\"device_type\":0,\"version\":4.51,\"last_sync_time\":0}]}," +
            "{\"message_info\":[{\"action\":\"CHECK_STATUS\"}]}]"
        val documented = "{\"message\":\"REQUEST\",\"sender\":\"org.openbridge.shealth.sync\"," +
            "\"receiver\":\"com.samsung.android.wear.shealth.wearable.syncmanager\",\"version\":5.03,\"sequence_num\":1,\"type\":\"DATA\"," +
            "\"source_node\":\"PHONE\",\"destination_node\":\"WATCH\",\"body\":\"" +
            "H4sIAAAAAAAC/4uuVkpJLctMTo3PzEvLV7KKhvGVrJQCMitScxQMDRKVdGCKSioLgDIGOkplqUXFmfl5SlYmeqaGOko5icUl8cWVecnxJZm5IBW1sbU61Uq5qcXFielIZicml4B1KTl7uDp7xweHOIaEBisBFccCADSklliJAAAA" +
            "\"}"

        // The document's own text decodes to that body and those fields.
        val decoded = HealthEnvelope.decode(documented)!!
        assertEquals(body, decoded.body)
        assertEquals(SamsungHealth.ACTION_CHECK_STATUS, HealthBodies.action(decoded))
        assertEquals(0L, HealthBodies.lastSyncTime(decoded.bodyJson))
        assertEquals("PHONE", decoded.sourceNode)
        assertEquals("WATCH", decoded.destinationNode)
        assertEquals("org.openbridge.shealth.sync", decoded.sender)
        assertTrue(decoded.bodyWasCompressed)

        // This phone builds the same message, field for field, with its own gzip.
        assertEquals(body, HealthBodies.request(SamsungHealth.ACTION_CHECK_STATUS, "Pixel 10a", 0L))
        val built = HealthEnvelope.build(
            message = "REQUEST",
            sender = SamsungHealth.SYNC_ADDRESS,
            receiver = SamsungHealth.WATCH_SYNC_ADDRESS,
            sequence = 1,
            sourceNode = "PHONE",
            destinationNode = "WATCH",
            body = body,
        )
        val text = JsonParser.parseString(built.text()).asJsonObject
        val expected = JsonParser.parseString(documented).asJsonObject
        for (key in expected.keySet()) {
            if (key == "body") continue
            assertEquals("$key", expected.get(key), text.get(key))
        }
        assertEquals(listOf("message", "sender", "receiver", "version", "sequence_num", "type", "source_node", "destination_node", "body"), text.keySet().toList())
        val gzip = Base64.getMimeDecoder().decode(text.get("body").asString)
        assertEquals(body, GZIPInputStream(gzip.inputStream()).use { it.readBytes().toString(Charsets.UTF_8) })
        assertEquals(built.text(), HealthEnvelope.decode(built.text())!!.text())
    }

    @Test
    fun theAnswerOfTheProtocolDocument() {
        // Section 3: the acknowledgment of a SYNC_DATA chunk.
        val documentedBody = "[{\"device_info\":[{\"device\":\"Pixel 10a\",\"device_type\":0,\"version\":4.51,\"last_sync_time\":1796000000000}]}," +
            "{\"message_info\":[{\"action\":\"SYNC_DATA\",\"result\":\"SUCCESS\"}]}]"
        assertEquals(documentedBody, HealthBodies.answer(SamsungHealth.ACTION_SYNC_DATA, SamsungHealth.RESULT_SUCCESS, "Pixel 10a", 1_796_000_000_000L))

        val parsed = JsonParser.parseString(documentedBody)
        assertEquals(SamsungHealth.ACTION_SYNC_DATA, HealthBodies.action(parsed))
        assertEquals("SUCCESS", HealthBodies.result(parsed))
        assertEquals(1_796_000_000_000L, HealthBodies.lastSyncTime(parsed))
        assertFalse(HealthBodies.isLastChunk(parsed))
        // The action is the first key: the watch's parser reads that key only.
        assertEquals("action", HealthBodies.info(parsed)!!.keySet().first())
        assertTrue(HealthBodies.tables(parsed).isEmpty())
    }

    @Test
    fun theTablesOfAChunk() {
        // The order the watch writes (`j49.java:1375-1385`): message_info, device_info, then one element per data type.
        val body = "[{\"message_info\":[{\"action\":\"SYNC_DATA\"}]}," +
            "{\"device_info\":[{\"device\":\"SM-R960\",\"device_type\":10059,\"version\":4.51,\"last_sync_time\":100,\"start_time\":0,\"end_time\":200,\"is_last_chunk\":true}]}," +
            "{\"com.samsung.shealth.tracker.heart_rate\":[{\"datauuid\":\"a\",\"heart_rate\":72,\"start_time\":10},{\"datauuid\":\"b\",\"heart_rate\":75,\"start_time\":20}]}," +
            "{\"com.samsung.shealth.stress\":[{\"datauuid\":\"c\",\"score\":41}]}]"
        val parsed = JsonParser.parseString(body)

        val tables = HealthBodies.tables(parsed)
        assertEquals(listOf("com.samsung.shealth.tracker.heart_rate", "com.samsung.shealth.stress"), tables.map { it.first })
        assertEquals(listOf("a", "b"), tables[0].second.map { it.get("datauuid").asString })
        assertEquals(41, tables[1].second.single().get("score").asInt)
        assertEquals("SM-R960", HealthBodies.device(parsed)!!.get("device").asString)
        assertTrue(HealthBodies.isLastChunk(parsed))
        assertEquals(100L, HealthBodies.lastSyncTime(parsed))
        assertNull("a body without tables has none", HealthBodies.tables(JsonParser.parseString("[{\"message_info\":[{\"action\":\"LOG_DATA\"}]}]")).firstOrNull())
        assertTrue(HealthBodies.tables(null).isEmpty())
    }

    @Test
    fun thePhoneCapabilityNamesTheNodeAndTheSyncAddress() {
        val phone = HealthCapability.phone(nodeId = "23e5c93d", modelName = "Pixel 10a")

        assertEquals(SamsungHealth.RESPONSE_CAPABILITY, phone.capabilityType)
        assertEquals("shealth", phone.fields.string("sender"))
        assertEquals("wearable", phone.fields.string("receiver"))
        assertEquals("Pixel 10a", phone.modelName)
        assertEquals("23e5c93d", phone.deviceId)
        assertEquals("23e5c93d", phone.connectionId)
        assertEquals(HealthCapability.PROTOCOL_VERSION, phone.protocolVersion!!, 0.0)
        // The key the watch needs: the address it sends its sync messages to.
        assertEquals(SamsungHealth.SYNC_ADDRESS, phone.fields.objectOf("sync_address")!!.string("common_sync"))
        assertEquals(
            "{\"message_support\":true,\"message_version\":5.03,\"message_compression\":true,\"message_compression_format\":\"gzip\",\"message_size\":6144}",
            phone.fields.get("wearable_message").toString(),
        )
        assertEquals("{\"sync_duration\":30,\"wm_body_key\":false,\"blob_compression\":true}", phone.fields.get("protocol_feature").toString())
        assertNull("no temporary id: with one the watch would take the connection id for the node", phone.fields.string("temp_device_id"))

        // A device id of its own, and a version, when the app has them.
        val named = HealthCapability.phone("n", "m", deviceId = "pixel-10a", syncAddress = "x.y", healthVersion = "1.2")
        assertEquals("pixel-10a", named.deviceId)
        assertEquals("n", named.connectionId)
        assertEquals("x.y", named.fields.objectOf("sync_address")!!.string("common_sync"))
        assertEquals("1.2", named.healthVersion)
        assertEquals("m", named.modelNumber)
    }

    @Test
    fun theWatchCapabilityIsReadByItsTwoVersionKeys() {
        val watch = HealthCapability.decode(
            "{\"capability_type\":\"com.samsung.shealth.REQUEST_CAPABILITY\",\"sender\":\"wearable\",\"model_number\":\"SM-R960\"," +
                "\"model_name\":\"Galaxy Watch6 Classic\",\"wearable_health_version\":\"7.1.4.001\",\"protocol_version\":4.51," +
                "\"sync_address\":{\"common_sync\":\"com.samsung.android.wear.shealth.wearable.syncmanager\"},\"tracker_feature\":{\"sleep\":{}}," +
                "\"connection_id\":\"73be8fe4\",\"temp_device_id\":\"abc\"}",
        )!!
        assertEquals(SamsungHealth.REQUEST_CAPABILITY, watch.capabilityType)
        assertEquals("7.1.4.001", watch.healthVersion)
        assertEquals("Galaxy Watch6 Classic", watch.modelName)
        assertEquals("73be8fe4", watch.connectionId)
        assertEquals("abc", watch.fields.string("temp_device_id"))
        assertEquals(SamsungHealth.WATCH_SYNC_ADDRESS, watch.fields.objectOf("sync_address")!!.string("common_sync"))
        assertNotNull(watch.trackerFeature)

        assertNull(HealthCapability.decode("[]"))
        assertNull(HealthCapability.phone("n", "m").healthVersion)
        assertNull(HealthCapability.phone("n", "m").trackerFeature)
    }

    @Test
    fun thePathsAndTheirUris() {
        // Everything under the prefix is the sync's; the listener of the watch accepts it too.
        assertTrue(SamsungHealth.isPath(SamsungHealth.PATH_CAPABILITY))
        assertTrue(SamsungHealth.isPath(SamsungHealth.PATH_CAPABILITY_ITEM))
        assertTrue(SamsungHealth.isPath("/samsung_health/wearable_message/10001"))
        assertTrue(SamsungHealth.isPath(SamsungHealth.PATH_EXPORT))
        assertTrue(SamsungHealth.isPath(SamsungHealth.PATH_RESTRICTED_MESSAGE))
        assertFalse(SamsungHealth.isPath("/bridger/rpc"))
        assertFalse(SamsungHealth.isPath(null))
        assertTrue(SamsungHealth.isMessagePath("/samsung_health/wearable_message/10001"))
        assertTrue(SamsungHealth.isMessagePath("/samsung_health/wearable_message"))
        assertFalse(SamsungHealth.isMessagePath("/samsung_health/capability"))
        assertTrue(SamsungHealth.isCapabilityPath("/samsung_health/capability"))
        assertTrue(SamsungHealth.isCapabilityPath("/samsung_health/capability/mobile_to_wearable"))
        assertFalse(SamsungHealth.isCapabilityPath("/samsung_health/restricted_capability"))

        assertEquals("/samsung_health/wearable_message", SamsungHealth.pathOfUri("wear://73be8fe4/samsung_health/wearable_message"))
        assertEquals("/samsung_health/capability/mobile_to_wearable", SamsungHealth.pathOfUri("wear://23e5c93d/samsung_health/capability/mobile_to_wearable"))
        assertEquals("73be8fe4", SamsungHealth.nodeOfUri("wear://73be8fe4/samsung_health/wearable_message"))
        assertNull(SamsungHealth.pathOfUri("wear://73be8fe4/capabilities/com.sec.android.app.shealth/x/samsung_health_wearable_interaction_protocol"))
        assertNull(SamsungHealth.pathOfUri("/samsung_health/wearable_message"))
        // The bare prefix is kept, so that it is logged; no handler takes it.
        assertEquals("/samsung_health/", SamsungHealth.pathOfUri("wear://73be8fe4/samsung_health/"))
        assertNull(SamsungHealth.pathOfUri(null))

        assertEquals("/samsung_health/wearable_message/10001", SamsungHealth.messagePath(10001))
        assertEquals(10001, SamsungHealth.sequenceOfPath("/samsung_health/wearable_message/10001"))
        assertEquals(-1, SamsungHealth.sequenceOfPath("/samsung_health/wearable_message"))
    }
}
