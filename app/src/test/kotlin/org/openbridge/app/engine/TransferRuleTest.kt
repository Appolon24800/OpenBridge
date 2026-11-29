package org.openbridge.app.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.transport.bt.SamsungAdvertisement

class TransferRuleTest {
    @Test
    fun onlyTheSwitchingModesOpenTheTransferChannel() {
        assertTrue(transferCapable(advertisement(mode = 3)))
        assertTrue(transferCapable(advertisement(mode = 4)))
        assertFalse(transferCapable(advertisement(mode = 2)))
        assertFalse(transferCapable(advertisement(mode = 5)))
        assertFalse("no advert: fail closed", transferCapable(null))
    }

    private fun advertisement(mode: Int): SamsungAdvertisement =
        SamsungAdvertisement(
            format = SamsungAdvertisement.Format.SS_LE,
            raw = byteArrayOf(),
            deviceCategory = SamsungAdvertisement.CATEGORY_WATCH,
            deviceModeValue = mode,
        )
}
