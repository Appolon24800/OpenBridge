// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import kotlin.math.roundToInt

/**
 * The phone's media volume on the scale the watch's volume dial uses, for the older media control.
 *
 * The watch's dial (`VolumeControlViewModel`) has 15 positions. While the maximum it was told is 15 or
 * less, one position is one step of the phone. Above that, it makes one position worth `max / 15`
 * steps, and sends that product truncated (`A1.d`: `(int) (position * max / 15f)`). With a maximum of
 * 25 that loses a position on most steps: position 7 sends 11, 11 is position 6 again, and the dial
 * springs back after each turn. So a phone with more than 15 steps is shown with 15, which is every
 * position the dial has anyway. Samsung phones have 15 steps, where the stock plugin reports them as
 * they are.
 */
public class VolumeScale(public val phoneMax: Int) {
    /** The maximum on the wire: the phone's own when it has at most 15 steps, else 15. */
    public val wireMax: Int = if (phoneMax > STEPS) STEPS else phoneMax.coerceAtLeast(0)

    private val scaled: Boolean get() = phoneMax > STEPS

    /** A volume of the phone, from 0 to [phoneMax], on the wire. */
    public fun toWire(phone: Int): Int = if (scaled) (phone * STEPS.toFloat() / phoneMax).roundToInt() else phone.coerceIn(0, phoneMax)

    /** A volume of the wire, from 0 to [wireMax], on the phone. */
    public fun toPhone(wire: Int): Int = if (scaled) (wire * phoneMax.toFloat() / STEPS).roundToInt() else wire.coerceIn(0, phoneMax)

    private companion object {
        const val STEPS: Int = 15
    }
}
