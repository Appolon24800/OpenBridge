package org.openbridge.datalayer.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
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
        assertEquals("{\"a\":1}", envelope.body)
        assertEquals("{\"a\":1}", envelope.bodyJson.toString())
        assertEquals("kept", envelope.fields.get("extra").asString)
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
    fun thePhoneCapabilityNamesTheNodeTwice() {
        val trackers = HealthCapability.decode("{\"tracker_feature\":{\"sleep\":{\"support\":true}},\"other\":1}")!!.trackerFeature

        val phone = HealthCapability.phone(nodeId = "23e5c93d", modelName = "Pixel 10a", trackerFeature = trackers!!)

        assertEquals(SamsungHealth.RESPONSE_CAPABILITY, phone.capabilityType)
        assertEquals("shealth", phone.fields.string("sender"))
        assertEquals("wearable", phone.fields.string("receiver"))
        assertEquals("23e5c93d", phone.deviceId)
        assertEquals("23e5c93d", phone.connectionId)
        assertEquals("Pixel 10a", phone.modelName)
        assertEquals(HealthCapability.PROTOCOL_VERSION, phone.protocolVersion!!, 0.0)
        assertEquals(
            "{\"message_support\":true,\"message_version\":5.03,\"message_compression\":true,\"message_compression_format\":\"gzip\",\"message_size\":6144}",
            phone.fields.get("wearable_message").toString(),
        )
        assertEquals("{\"sleep\":{\"support\":true}}", phone.trackerFeature.toString())
        // The text goes on the wire as the watch's org.json prints its own.
        assertTrue(
            phone.text().startsWith(
                "{\"capability_type\":\"com.samsung.shealth.RESPONSE_CAPABILITY\",\"sender\":\"shealth\",\"receiver\":\"wearable\"," +
                    "\"data_sync_support\":true,\"protocol_version\":4.51,",
            ),
        )
    }

    @Test
    fun theWatchCapabilityIsReadByItsTwoVersionKeys() {
        val watch = HealthCapability.decode(
            "{\"capability_type\":\"com.samsung.shealth.REQUEST_CAPABILITY\",\"sender\":\"wearable\",\"model_number\":\"SM-R960\"," +
                "\"model_name\":\"Galaxy Watch6 Classic\",\"wearable_health_version\":\"7.1.4.001\",\"protocol_version\":4.51," +
                "\"tracker_feature\":{\"sleep\":{}},\"connection_id\":\"73be8fe4\",\"temp_device_id\":\"abc\"}",
        )!!
        assertEquals(SamsungHealth.REQUEST_CAPABILITY, watch.capabilityType)
        assertEquals("7.1.4.001", watch.healthVersion)
        assertEquals("Galaxy Watch6 Classic", watch.modelName)
        assertEquals("73be8fe4", watch.connectionId)
        assertEquals("abc", watch.fields.string("temp_device_id"))
        assertNotNull(watch.trackerFeature)

        assertNull(HealthCapability.decode("[]"))
        val phone = HealthCapability.phone("n", "m")
        assertNull("the phone's capability names no health version until one is given", phone.healthVersion)
        assertNull(phone.trackerFeature!!.entrySet().firstOrNull())
    }

    @Test
    fun thePathsAndTheirUris() {
        assertTrue(SamsungHealth.isPath(SamsungHealth.PATH_CAPABILITY))
        assertTrue(SamsungHealth.isPath(SamsungHealth.PATH_MESSAGE))
        assertFalse(SamsungHealth.isPath("/bridger/rpc"))
        assertFalse(SamsungHealth.isPath(null))

        assertEquals("/samsung_health/wearable_message", SamsungHealth.pathOfUri("wear://73be8fe4/samsung_health/wearable_message"))
        assertEquals("73be8fe4", SamsungHealth.nodeOfUri("wear://73be8fe4/samsung_health/wearable_message"))
        assertNull(SamsungHealth.pathOfUri("wear://73be8fe4/capabilities/com.sec.android.app.shealth/x/samsung_health_wearable_interaction_protocol"))
        assertNull(SamsungHealth.pathOfUri("/samsung_health/wearable_message"))
        assertNull(SamsungHealth.pathOfUri(null))
    }
}
