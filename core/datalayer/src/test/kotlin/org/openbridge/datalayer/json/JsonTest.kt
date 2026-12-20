// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.json

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.json.Jsons.arr
import org.openbridge.datalayer.json.Jsons.bool
import org.openbridge.datalayer.json.Jsons.float
import org.openbridge.datalayer.json.Jsons.int
import org.openbridge.datalayer.json.Jsons.long
import org.openbridge.datalayer.json.Jsons.obj
import org.openbridge.datalayer.json.Jsons.str
import org.openbridge.datalayer.json.Jsons.strings

class JsonTest {
    @Test
    fun readsTheWatchSRequestAsItSentIt() {
        // Logged by the watch's RemoteMediaControlBackend on 2026-11-29 at 17:05:34.
        val root = Jsons.parse(
            """{"msgId":"request_data","msgType":"4","deviceId":"73be8fe4",""" +
                """"data":{"request":["volume","audio_output","oneui_version"],"timeOut":"60000","watchState":"on"}}""",
        )!!.obj()!!

        assertEquals("request_data", root.str("msgId"))
        assertEquals("4", root.str("msgType"))
        assertEquals("73be8fe4", root.str("deviceId"))
        assertNull(root.str("result"))
        val data = root.obj("data")!!
        assertEquals(listOf("volume", "audio_output", "oneui_version"), data.strings("request"))
        assertEquals(60000L, data.long("timeOut"))
        assertEquals("on", data.str("watchState"))
    }

    @Test
    fun roundTripsEveryKindOfValue() {
        val text = """{"a":[1,-2,3.5,4e2,"x","é \" \\ \n \t",true,false,null],"o":{"k":"v"},"n":{},"e":[]}"""
        val root = Jsons.parse(text)!!.obj()!!
        val items = root.arr("a")!!.items
        assertEquals(listOf("1", "-2", "3.5", "4e2"), items.take(4).map { (it as Json.Num).text })
        assertEquals(Json.Arr(emptyList()), root.arr("e"))

        assertEquals(text, Jsons.write(root))
    }

    @Test
    fun refusesWhatIsNotOneJsonValue() {
        for (bad in listOf("", "{", "}", "{} {}", "[1,]", "{\"a\":}", "{\"a\" 1}", "{\"a\":1,}", "tru", "\"open", "01x", "{\"a\":1}x", " ")) {
            assertNull("should refuse: '$bad'", Jsons.parse(bad))
        }
    }

    @Test
    fun refusesNonAsciiDigitsInNumbers() {
        assertNull(Jsons.parse("{\"n\":١}"))
        assertNull(Jsons.parse("{\"n\":1.٢}"))
    }

    @Test
    fun readsANumberWhereAStringWasExpected() {
        // The stock plugin's `put(key, int)` writes numbers where the watch's own requests write strings.
        val root = Jsons.parse("""{"timeOut":60000,"audioDeviceType":8,"value":"12","speed":0.0,"flag":true,"index":"3"}""")!!.obj()!!

        assertEquals(60000L, root.long("timeOut"))
        assertEquals(8, root.int("audioDeviceType"))
        assertEquals(12, root.int("value"))
        assertEquals(0f, root.float("speed"))
        assertTrue(root.bool("flag"))
        assertEquals(3, root.int("index"))
        assertNull(root.long("speed"))
        assertNull(root.obj("missing"))
        assertNull(root.int("missing"))
        assertEquals(emptyList<String>(), root.strings("missing"))
    }

    @Test
    fun writesStringsSoThatTheyComeBackTheSame() {
        val text = "quote \" slash \\ newline \n tab \t bell \u0007 é 😀 /"
        val written = Jsons.write(Jsons.obj("s" to Jsons.str(text)))

        assertTrue("control characters are escaped", written.none { it.code < 0x20 })
        assertEquals(text, Jsons.parse(written)!!.obj()!!.str("s"))
    }

    @Test
    fun anObjectDropsItsNullMembers() {
        assertEquals("""{"a":"1"}""", Jsons.write(Jsons.obj("a" to Jsons.str("1"), "b" to null)))
    }

    /** The innermost array of a text of nested empty arrays. */
    private fun innermost(text: String): Json.Arr {
        var value = Jsons.parse(text) ?: throw AssertionError("not parsed: $text")
        while (true) {
            val nested = (value as Json.Arr).items.singleOrNull() ?: return value
            value = nested
        }
    }

    @Test
    fun refusesNestingTooDeepToRead() {
        assertEquals(Json.Arr(emptyList()), innermost("[".repeat(49) + "]".repeat(49)))
        assertNull(Jsons.parse("[".repeat(100) + "]".repeat(100)))
        assertNull(Jsons.parse("[".repeat(50) + "]".repeat(50)))
    }
}
