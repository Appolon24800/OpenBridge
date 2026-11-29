package org.openbridge.bridges

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationIconsTest {
    private fun argb(alpha: Int, red: Int, green: Int, blue: Int): Int = (alpha shl 24) or (red shl 16) or (green shl 8) or blue

    @Test
    fun theDominantColorIsTheMostFrequentOpaqueColorWithShadesTogether() {
        val red = argb(255, 255, 0, 0)
        val nearRed = argb(255, 248, 4, 8)
        val blue = argb(255, 0, 0, 255)
        val seeThrough = argb(0, 0, 0, 255)

        assertEquals("shades of a color count together, see-through pixels not at all", argb(0, 255, 0, 0), dominantColor(intArrayOf(red, nearRed, blue, seeThrough, seeThrough)))
        assertEquals(argb(0, 0, 0, 255), dominantColor(intArrayOf(blue, blue, red)))
        assertEquals("0 is no color", 0, dominantColor(intArrayOf(seeThrough, seeThrough)))
        assertEquals(0, dominantColor(IntArray(0)))
    }

    @Test
    fun theStockSizesAreTheOnesOfThePlugin() {
        assertEquals(56, APP_ICON_PIXELS)
        assertEquals(40, SMALL_ICON_PIXELS)
        assertEquals(48, LARGE_ICON_PIXELS)
        assertEquals(320, BIG_PICTURE_PIXELS)
    }
}
