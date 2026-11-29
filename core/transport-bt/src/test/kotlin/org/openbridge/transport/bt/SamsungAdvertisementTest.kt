// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.transport.bt.SamsungAdvertisement.DeviceMode
import org.openbridge.transport.bt.SamsungAdvertisement.Format

class SamsungAdvertisementTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /**
     * Synthetic SS-LE payload (bytes after the company id). Re-headered offsets in comments:
     * b[4] ?, b[5]=09, b[6] ?, b[7]=02, b[8] features=0x16 (proximity|device|associated).
     */
    private fun ssLePayload(mode: Int = 2, flags: Int = 0x08, account: Int = 0x00, features: Int = 0x16) = bytes(
        0x42, 0x09, 0x00, 0x02, features,
        0x01, 0xC5,                         // b[9..10] proximity: type 1, tx power -59 dBm
        33, 0x05, 0x01, 0xAA, account, 0xCC, // b[11..16] device: category WATCH, icon, status, hash (+4 = account)
        0x0A,                               // b[17] assoc length
        0x01, 0xA3,                         // b[18..19] device id 0x01A3
        mode,                               // b[20] DeviceMode
        flags,                              // b[21] associate flags: bit3 -> BR address key present
        0x11, 0x22, 0x33, 0x44, 0x55, 0x66, // b[22..27] BR address key (b[22] doubles as "OS version", as in Samsung's code)
    )

    @Test
    fun parsesSsLeWatchAdvert() {
        val ad = SamsungAdvertisement.fromManufacturerPayload(ssLePayload())
        assertEquals(Format.SS_LE, ad.format)
        assertEquals(0x16, ad.features)
        assertEquals(-59, ad.txPower)
        assertEquals(33, ad.deviceCategory)
        assertEquals(5, ad.iconIndex)
        assertEquals(1, ad.deviceStatus)
        assertEquals(0x01A3, ad.deviceId)
        assertEquals("01A3", ad.deviceIdHex)
        assertEquals(DeviceMode.AC, ad.mode)
        assertEquals(0x08, ad.associateFlags)
        assertEquals(0x11, ad.osVersion)
        assertArrayEquals(bytes(0x11, 0x22, 0x33, 0x44, 0x55, 0x66), ad.bredrAddressKey)
        assertTrue(ad.isWatch)
        assertFalse(ad.isSetupMode)
        assertEquals("SS_LE cat=33(watch) id=01A3 mode=AC os=17", ad.describe())
    }

    @Test
    fun derivesBredrAddressLikeSamsungMfConverter() {
        val ad = SamsungAdvertisement.fromManufacturerPayload(ssLePayload())
        // br[i] = key[5 - i] xor le[i]
        assertEquals("66:55:44:33:22:10", ad.bredrAddress("00:00:00:00:00:01"))
        assertEquals("99:AA:BB:CC:DD:EE", ad.bredrAddress("FF:FF:FF:FF:FF:FF"))
    }

    @Test
    fun optionalAssocFieldsShiftTheAddressKey() {
        // flags 0x09: 2-byte contact CRC precedes the key.
        val shifted = ssLePayload(flags = 0x09).copyOfRange(0, 18) + bytes(0xE1, 0xE2) +
            bytes(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
        val ad = SamsungAdvertisement.fromManufacturerPayload(shifted)
        assertArrayEquals(bytes(0x11, 0x22, 0x33, 0x44, 0x55, 0x66), ad.bredrAddressKey)
        assertEquals(0xE1, ad.osVersion)
        // Truncated key -> null, not an exception.
        val truncated = SamsungAdvertisement.fromManufacturerPayload(shifted.copyOf(shifted.size - 1))
        assertNull(truncated.bredrAddressKey)
        assertNull(truncated.bredrAddress("00:00:00:00:00:00"))
    }

    @Test
    fun noKeyWithoutFlagBitOrWhenAllZero() {
        assertNull(SamsungAdvertisement.fromManufacturerPayload(ssLePayload(flags = 0x00)).bredrAddressKey)
        val zero = ssLePayload().also { it.fill(0, 18, 24) }
        assertNull(SamsungAdvertisement.fromManufacturerPayload(zero).bredrAddress("00:00:00:00:00:01"))
    }

    @Test
    fun setupModeDetection() {
        assertTrue(SamsungAdvertisement.fromManufacturerPayload(ssLePayload(mode = 1)).isSetupMode)
        assertEquals(DeviceMode.SETUP, SamsungAdvertisement.fromManufacturerPayload(ssLePayload(mode = 1)).mode)
        // Samsung's features/account pattern (features 0x14 = device|associated, account 0x08/0x09).
        val pattern = bytes(0x42, 0x09, 0x00, 0x02, 0x14, 33, 0, 0, 0, 0x09, 0, 0x04, 0x01, 0xA3, 0, 0)
        val ad = SamsungAdvertisement.fromManufacturerPayload(pattern)
        assertEquals(0x09, ad.account)
        assertEquals(DeviceMode.DEFAULT, ad.mode)
        assertTrue(ad.isSetupMode)
        assertEquals(null, DeviceMode.of(99))
    }

    @Test
    fun withoutDeviceBlockThereIsNoCategory() {
        val ad = SamsungAdvertisement.fromManufacturerPayload(bytes(0x42, 0x09, 0x00, 0x02, 0x00))
        assertEquals(Format.SS_LE, ad.format)
        assertNull(ad.deviceCategory)
        assertNull(ad.deviceId)
        assertFalse(ad.isWatch)
    }

    @Test
    fun packetNumberAndConnectivityBlocksAreSkipped() {
        val payload = bytes(0x42, 0x09, 0x00, 0x02, 0x0D, 0x07) + // features 0x0D: packet no.|device|connectivity
            bytes(33, 0, 0, 0, 0, 0) + ByteArray(18)
        val ad = SamsungAdvertisement.fromManufacturerPayload(payload)
        assertEquals(33, ad.deviceCategory)
        assertTrue(ad.isWatch)
    }

    @Test
    fun truncatedAdvertsNeverThrow() {
        val full = ssLePayload()
        for (n in 0..full.size) {
            SamsungAdvertisement.fromManufacturerPayload(full.copyOf(n)).describe()
        }
        assertEquals(Format.UNKNOWN, SamsungAdvertisement.fromManufacturerPayload(bytes(1, 2)).format)
    }

    @Test
    fun otherFormats() {
        assertEquals(Format.SS_OLD, SamsungAdvertisement.fromManufacturerPayload(bytes(1, 0, 2, 0, 0)).format)
        val bredr = ByteArray(31).also { it[1] = 0x09; it[3] = 0x00; it[6] = 33; it[11] = 7 } // b[10]=33, b[15]=7
        val ad = SamsungAdvertisement.fromManufacturerPayload(bredr)
        assertEquals(Format.SS_BREDR, ad.format)
        assertEquals(33, ad.deviceCategory)
        assertEquals(7, ad.osVersion)
        assertTrue(ad.isWatch)

        // Legacy WatchMFFormat: version 1, service 00 02, plugin 00 01, purpose SETUP, type 0xFF, id 0x0123.
        val legacy = bytes(0x01, 0x00, 0x02, 0x00, 0x01, 0x01, 0xFF, 0x00, 0x00, 0x01, 0x23, 0x21, 0x04)
        val l = SamsungAdvertisement.fromManufacturerPayload(legacy)
        assertEquals(Format.LEGACY_WATCH, l.format)
        assertEquals(0x0123, l.deviceId)
        assertEquals(4, l.osVersion)
        assertTrue(l.isWatch)
        assertTrue(l.isSetupMode)
    }

    @Test
    fun extractsAndConcatenatesSamsungPayloadsFromScanRecord() {
        val part1 = bytes(0x42, 0x09, 0x00, 0x02, 0x16, 0x01, 0xC5, 33, 0x05)
        val part2 = ssLePayload().copyOfRange(9, ssLePayload().size)
        val record = bytes(0x02, 0x01, 0x06) +                                // flags
            bytes(part1.size + 3, 0xFF, 0x75, 0x00) + part1 +             // Samsung (adv)
            bytes(0x05, 0xFF, 0x4C, 0x00, 0x01, 0x02) +                   // Apple: ignored
            bytes(0x04, 0x09, 'G'.code, 'W'.code, '6'.code) +             // local name
            bytes(part2.size + 3, 0xFF, 0x00, 0x75) + part2 +             // Samsung, swapped id (scan response)
            ByteArray(8)                                                  // zero padding
        val payload = SamsungAdvertisement.extractSamsungPayload(record)!!
        assertArrayEquals(ssLePayload(), payload)
        val ad = SamsungAdvertisement.fromScanRecord(record)!!
        assertTrue(ad.isWatch)
        assertEquals(0x01A3, ad.deviceId)
        assertArrayEquals(SamsungAdvertisement.addHeader(payload), ad.raw)
        assertEquals((payload.size + 3).toByte(), ad.raw[0])
    }

    @Test
    fun scanRecordWithoutSamsungDataOrTruncated() {
        assertNull(SamsungAdvertisement.fromScanRecord(bytes(0x02, 0x01, 0x06, 0x05, 0xFF, 0x4C, 0x00, 0x01, 0x02)))
        assertNull(SamsungAdvertisement.fromScanRecord(bytes(0x09, 0xFF, 0x75, 0x00, 0x01))) // length overruns
        assertNull(SamsungAdvertisement.fromScanRecord(ByteArray(0)))
    }
}
