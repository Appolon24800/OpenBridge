package org.openbridge.app.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScannedDeviceTest {
    @Test
    fun derivedBluetoothAddressTakesPriorityOverBondAddress() {
        val device = ScannedDevice(
            address = "AA:AA:AA:AA:AA:AA",
            name = "Galaxy Watch6 Classic",
            rssi = -60,
            advertisement = null,
            bredrAddress = "11:22:33:44:55:66",
            bonded = true,
            lastSeenElapsed = 1L,
            bondedAddress = "66:55:44:33:22:11",
        )

        assertEquals("11:22:33:44:55:66", device.rfcommAddress)
        val bond = device.copy(address = "11:22:33:44:55:66", bredrAddress = null, bondedAddress = null)
        assertEquals(bond.displayKey, device.displayKey)
        assertTrue(device.matchesAddress(bond.address))
    }

    @Test
    fun bondAddressRemainsStableWhenAdvertHasNoDerivedAddress() {
        val device = ScannedDevice(
            address = "AA:AA:AA:AA:AA:AA",
            name = "Galaxy Watch6 Classic",
            rssi = -60,
            advertisement = null,
            bredrAddress = null,
            bonded = true,
            lastSeenElapsed = 1L,
            bondedAddress = "66:55:44:33:22:11",
        )

        assertEquals("66:55:44:33:22:11", device.rfcommAddress)
        assertEquals("66:55:44:33:22:11", device.displayKey)
    }

    @Test
    fun watchesWithTheSameNameHaveSeparateBluetoothIdentities() {
        val bond = ScannedDevice(
            address = "AA:AA:AA:AA:AA:AA",
            name = "Galaxy Watch6 Classic",
            rssi = null,
            advertisement = null,
            bredrAddress = null,
            bonded = true,
            lastSeenElapsed = 1L,
            bondedAddress = "AA:AA:AA:AA:AA:AA",
        )
        val otherWatch = bond.copy(address = "BB:BB:BB:BB:BB:BB", bonded = false, bondedAddress = null)

        val devices = mergeScanResult(listOf(bond), otherWatch)

        assertEquals(listOf(bond, otherWatch), devices)
        assertFalse(devices.last().bonded)
        assertEquals(otherWatch.address, devices.last().rfcommAddress)

        val identifiedWatch = otherWatch.copy(bredrAddress = bond.address)
        val merged = mergeScanResult(devices, identifiedWatch).single()

        assertEquals(otherWatch.address, merged.address)
        assertEquals(bond.address, merged.rfcommAddress)
        assertTrue(merged.bonded)
    }

    @Test
    fun aBareLeAdvertIsNotAKnownClassicAddress() {
        fun device(bredr: String?, bondedAddress: String?) = ScannedDevice(
            address = "70:9D:5E:35:54:8C",
            name = "Galaxy Watch6 Classic",
            rssi = -60,
            advertisement = null,
            bredrAddress = bredr,
            bonded = bondedAddress != null,
            lastSeenElapsed = 1L,
            bondedAddress = bondedAddress,
        )

        assertFalse("the rotating LE address is all there is (2026-11-28, 00:09)", device(null, null).hasClassicAddress)
        assertTrue("the advert names its BR/EDR address", device("11:22:33:44:55:66", null).hasClassicAddress)
        assertTrue("the bond has it", device(null, "11:22:33:44:55:66").hasClassicAddress)
    }

    @Test
    fun staleLiveRowsExpireButBondedRowsRemainWithoutTheirAdvert() {
        val live = ScannedDevice("AA", "watch", -50, null, null, false, 1L)
        val bonded = live.copy(bonded = true, bondedAddress = "BB", advertisement = null)
        assertEquals(listOf(bonded.copy(rssi = null)), expireStale(listOf(live, bonded), 31_000L, WatchScanner.ADVERT_TIMEOUT_MILLIS))
    }
}
