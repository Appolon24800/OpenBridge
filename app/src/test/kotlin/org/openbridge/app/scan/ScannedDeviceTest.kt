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
}
