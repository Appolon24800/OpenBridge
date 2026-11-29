// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.VectorDrawable
import java.io.ByteArrayOutputStream

/** The sizes of the stock plugin (`zzetf`): the longest side of each image on the wire, in pixels. */
public const val APP_ICON_PIXELS: Int = 56
public const val SMALL_ICON_PIXELS: Int = 40
public const val LARGE_ICON_PIXELS: Int = 48
public const val BIG_PICTURE_PIXELS: Int = 320

/**
 * [bitmap] as a PNG of at most [maxPixels] on a side. Null when the bitmap does not encode. The stock
 * plugin scales by the smaller of the two ratios too (`C0445Vd.a`) and sends lossless WebP.
 */
public fun bitmapImage(bitmap: Bitmap, maxPixels: Int): ByteArray? {
    val ratio = minOf(maxPixels.toFloat() / bitmap.width, maxPixels.toFloat() / bitmap.height)
    val scaled = if (ratio < 1f) {
        Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1), (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
    } else {
        bitmap
    }
    val out = ByteArrayOutputStream()
    return if (scaled.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else null
}

/**
 * [drawable] drawn on a bitmap of its own size, at most [maxPixels] on a side, as PNG. Null when it has
 * no size or does not draw. The stock plugin does the same and gives up on the same cases
 * (`C0445Vd.b`).
 */
public fun drawableImage(drawable: Drawable, maxPixels: Int): ByteArray? = drawableBitmap(drawable, maxPixels)?.let { bitmapImage(it, maxPixels) }

/** [drawable] on an ARGB bitmap, scaled down to [maxPixels] when it is larger. Null when it cannot be drawn. */
internal fun drawableBitmap(drawable: Drawable, maxPixels: Int): Bitmap? {
    var width = drawable.intrinsicWidth
    if (width <= 0) width = maxPixels
    var height = drawable.intrinsicHeight
    if (height <= 0) height = maxPixels
    if (width > maxPixels || height > maxPixels) {
        if (width > height) {
            height = (height * (maxPixels.toDouble() / width)).toInt()
            width = maxPixels
        } else {
            width = (width * (maxPixels.toDouble() / height)).toInt()
            height = maxPixels
        }
    }
    if (width <= 0 || height <= 0) return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, width, height)
    return try {
        drawable.draw(canvas)
        bitmap
    } catch (e: RuntimeException) {
        bitmap.recycle()
        null
    }
}

/** The color most of the opaque pixels of [bitmap] share. See [dominantColor] for the pixels. */
public fun dominantColor(bitmap: Bitmap): Int {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return dominantColor(pixels)
}

/**
 * The color most of the pixels of [pixels] (ARGB) share, with 5 bits to a channel so that shades of
 * one color count together. See-through pixels do not count. 0 when every pixel is see-through, which
 * the watch takes as "no color".
 */
public fun dominantColor(pixels: IntArray): Int {
    var best = 0
    var bestCount = 0
    val counts = HashMap<Int, Int>()
    for (pixel in pixels) {
        if (pixel ushr 24 < 128) continue
        val red = (pixel ushr 19) and 0x1f
        val green = (pixel ushr 11) and 0x1f
        val blue = (pixel ushr 3) and 0x1f
        val key = red shl 10 or (green shl 5) or blue
        val count = (counts[key] ?: 0) + 1
        counts[key] = count
        if (count > bestCount) {
            bestCount = count
            best = key
        }
    }
    if (bestCount == 0) return 0
    fun spread(five: Int): Int = (five shl 3) or (five shr 2)
    return (spread(best shr 10) shl 16) or (spread((best shr 5) and 0x1f) shl 8) or spread(best and 0x1f)
}

/** Whether [drawable] is a vector drawable, which the watch is told for the small icon. */
public fun isVectorDrawable(drawable: Drawable): Boolean = drawable is VectorDrawable
