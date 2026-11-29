package org.openbridge.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.app.scan.ScannedDevice

class SetupModelTest {
    @Test
    fun aWatchIsKnownByItsName() {
        assertTrue(isWatchLike("Galaxy Watch6 Classic"))
        assertTrue(isWatchLike("Gear S3 Frontier"))
        assertTrue(isWatchLike("Galaxy WATCH5"))
        assertFalse(isWatchLike("Galaxy Buds3 Pro"))
        assertFalse(isWatchLike("Pixel 10a"))
        assertFalse(isWatchLike(""))
        assertFalse(isWatchLike(null))
    }

    @Test
    fun bondedWatchesComeFirstAndEachGroupIsByName() {
        val devices = listOf(
            bonded("AA:AA:AA:AA:AA:AA", "Pixel Buds"),
            bonded("BB:BB:BB:BB:BB:BB", "Galaxy Watch6 Classic"),
            bonded("CC:CC:CC:CC:CC:CC", "Car"),
            bonded("DD:DD:DD:DD:DD:DD", "Gear S3"),
            bonded("EE:EE:EE:EE:EE:EE", "Galaxy S21 5G"),
        )

        val sorted = sortBonded(devices)

        assertEquals(
            listOf("Galaxy Watch6 Classic", "Gear S3", "Car", "Galaxy S21 5G", "Pixel Buds"),
            sorted.map { it.name },
        )
    }

    @Test
    fun theStepsAreInTheOrderWatchPairingNearbyNotifications() {
        val fresh = SetupState(hasWatch = false, nearbyDevices = false, notificationAccess = false)
        assertEquals(
            listOf(SetupStep.WATCH, SetupStep.PAIRING, SetupStep.NEARBY_DEVICES, SetupStep.NOTIFICATION_ACCESS),
            fresh.steps.map { it.first },
        )
        assertTrue(fresh.steps.none { it.second })
        assertEquals(SetupStep.WATCH, fresh.next)
        assertFalse(fresh.canConnect)
        assertFalse(fresh.complete)
    }

    @Test
    fun aWatchAndNearbyDevicesAreEnoughToConnect() {
        val watchOnly = SetupState(hasWatch = true, nearbyDevices = false, notificationAccess = false)
        assertEquals(SetupStep.NEARBY_DEVICES, watchOnly.next)
        assertFalse(watchOnly.canConnect)
        assertEquals("pairing is done once a watch is chosen", true, watchOnly.steps.first { it.first == SetupStep.PAIRING }.second)

        val ready = SetupState(hasWatch = true, nearbyDevices = true, notificationAccess = false)
        assertTrue(ready.canConnect)
        assertEquals("notification access can come later", SetupStep.NOTIFICATION_ACCESS, ready.next)
        assertFalse(ready.complete)

        val complete = SetupState(hasWatch = true, nearbyDevices = true, notificationAccess = true)
        assertTrue(complete.complete)
        assertNull(complete.next)
    }

    @Test
    fun setupIsAScreenAboveTheHome() {
        val router = Router(initial = Screen.Setup)
        assertEquals(Screen.Setup, router.current.value)
        assertTrue(router.back())
        assertEquals(Screen.Watch, router.current.value)
    }

    private fun bonded(address: String, name: String) = ScannedDevice(
        address = address,
        name = name,
        rssi = null,
        advertisement = null,
        bredrAddress = null,
        bonded = true,
        lastSeenElapsed = 0L,
        bondedAddress = address,
    )
}
