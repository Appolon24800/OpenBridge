package org.openbridge.app.engine

import org.openbridge.transport.bt.SamsungAdvertisement

/**
 * Host-adoption rule SR-1 (docs/samsung/host-adoption.md): the Samsung transfer channel is opened only
 * while a live advert shows DeviceMode 3 or 4 (AC_SUPPORT_PHONE_SWITCHING, AC_AUTO_SWITCHING) or the
 * matching legacy purpose. Any other or unknown mode fails closed.
 */
internal fun transferCapable(advertisement: SamsungAdvertisement?): Boolean {
    val mode = advertisement?.mode
    val legacyPurpose = advertisement?.legacyPurpose
    return mode == SamsungAdvertisement.DeviceMode.AC_SUPPORT_PHONE_SWITCHING ||
        mode == SamsungAdvertisement.DeviceMode.AC_AUTO_SWITCHING ||
        legacyPurpose == 3 ||
        legacyPurpose == 4
}
