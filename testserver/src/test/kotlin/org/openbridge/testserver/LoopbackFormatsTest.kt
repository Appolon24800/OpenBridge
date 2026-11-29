package org.openbridge.testserver

import org.openbridge.testserver.l4.LoopbackFixtures
import org.openbridge.testserver.l4.LoopbackFormats
import org.openbridge.testserver.wire.Hex
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Checks our loopback encoder against the worked hex examples in docs/protocol/message-catalog.md §10. */
class LoopbackFormatsTest {
    private fun hex(s: String) = Hex.encode(Hex.decode(s))

    @Test
    fun `notification posted matches catalog example`() {
        val expected = hex(
            "01 00000007 0006636f6d2e6578 0015307c636f6d2e65787c337c6e756c6c7c3130313233 00024869 0002596f " +
                "0000019a9cd81c00 00000001 00055265706c79",
        )
        val bytes = LoopbackFixtures.NOTIFY_POSTED_CATALOG.encode()
        assertEquals(63, bytes.size)
        assertEquals(expected, Hex.encode(bytes))
        assertEquals(LoopbackFixtures.NOTIFY_POSTED_CATALOG, LoopbackFormats.decodeNotification(bytes))
    }

    @Test
    fun `notification removed matches catalog example`() {
        val bytes = LoopbackFixtures.NOTIFY_REMOVED_CATALOG.encode()
        assertEquals(28, bytes.size)
        assertEquals(hex("02 00000007 0015307c636f6d2e65787c337c6e756c6c7c3130313233"), Hex.encode(bytes))
    }

    @Test
    fun `media playing matches catalog hex (catalog says 35 bytes, the hex is 33)`() {
        val bytes = LoopbackFixtures.MEDIA_PLAYING_CATALOG.encode()
        assertEquals(hex("01 0004536f6e67 000442616e64 00024c50 000000000000ee48 0000000000030d40"), Hex.encode(bytes))
        assertEquals(33, bytes.size)
    }

    @Test
    fun `media session destroyed matches catalog hex (catalog says 25 bytes, the hex is 23)`() {
        val bytes = LoopbackFixtures.MEDIA_DESTROYED_CATALOG.encode()
        assertEquals(hex("00 0000 0000 0000 ffffffffffffffff ffffffffffffffff"), Hex.encode(bytes))
        assertEquals(23, bytes.size)
    }

    @Test
    fun `every fixture decodes or is an intentional bad command`() {
        for (f in LoopbackFixtures.media() + LoopbackFixtures.notifications()) {
            val d = LoopbackFormats.describe(f.path, f.bytes)!!
            assertTrue("undecodable" !in d, "${f.name}: $d")
        }
        assertTrue("UNKNOWN" in LoopbackFormats.describe(LoopbackFormats.PATH_MEDIA_COMMAND, byteArrayOf(0x7f))!!)
        assertEquals(null, LoopbackFormats.describe("/other", byteArrayOf()))
    }
}
