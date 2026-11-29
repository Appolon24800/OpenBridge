package org.openbridge.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.openbridge.transport.bt.SamsungAdvertisement

class TransferActionTest {
    @Test
    fun actionClearsWhenTheLiveAdvertisementDisappears() {
        assertEquals(TransferAction.ASK, transferActionFor(advertisement(mode = 3)))
        assertNull(transferActionFor(null))
    }

    @Test
    fun switchingModesRequirePairing() {
        assertEquals(TransferAction.PAIR, transferActionFor(advertisement(mode = 5)))
        assertEquals(TransferAction.PAIR, transferActionFor(advertisement(mode = 21)))
    }

    private fun advertisement(mode: Int): SamsungAdvertisement =
        SamsungAdvertisement(
            format = SamsungAdvertisement.Format.SS_LE,
            raw = byteArrayOf(),
            deviceCategory = SamsungAdvertisement.CATEGORY_WATCH,
            deviceModeValue = mode,
        )
}
