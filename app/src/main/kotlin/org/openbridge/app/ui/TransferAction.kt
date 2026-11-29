package org.openbridge.app.ui

import org.openbridge.transport.bt.SamsungAdvertisement

internal enum class TransferAction {
    ASK,
    PAIR,
}

internal fun transferActionFor(advertisement: SamsungAdvertisement?): TransferAction? = when {
    advertisement?.mode == SamsungAdvertisement.DeviceMode.PHONE_SWITCHING ||
        advertisement?.mode == SamsungAdvertisement.DeviceMode.TRANSFERRING ||
        advertisement?.legacyPurpose == 5 -> TransferAction.PAIR
    advertisement?.mode == SamsungAdvertisement.DeviceMode.AC_SUPPORT_PHONE_SWITCHING ||
        advertisement?.mode == SamsungAdvertisement.DeviceMode.AC_AUTO_SWITCHING ||
        advertisement?.legacyPurpose == 3 ||
        advertisement?.legacyPurpose == 4 -> TransferAction.ASK
    else -> null
}
