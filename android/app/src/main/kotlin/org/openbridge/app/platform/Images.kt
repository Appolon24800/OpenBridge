package org.openbridge.app.platform

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream

/** This bitmap, scaled down so that its longest side has at most [maxPixels]. */
internal fun Bitmap.fitting(maxPixels: Int): Bitmap {
    val ratio = maxPixels.toDouble() / maxOf(width, height)
    if (ratio >= 1.0) return this
    return scale((width * ratio).toInt().coerceAtLeast(1), (height * ratio).toInt().coerceAtLeast(1))
}

/**
 * This drawable on a bitmap of its own size, scaled down to [maxPixels] on its longest side. One without
 * a size takes the whole square. Null when it does not draw.
 */
internal fun Drawable.toBitmap(maxPixels: Int): Bitmap? {
    val ownWidth = intrinsicWidth.takeIf { it > 0 } ?: maxPixels
    val ownHeight = intrinsicHeight.takeIf { it > 0 } ?: maxPixels
    val ratio = minOf(1.0, maxPixels.toDouble() / maxOf(ownWidth, ownHeight))
    return drawn((ownWidth * ratio).toInt().coerceAtLeast(1), (ownHeight * ratio).toInt().coerceAtLeast(1))
}

/** This drawable stretched over a bitmap of this size. Null when it does not draw. */
internal fun Drawable.drawn(width: Int, height: Int): Bitmap? = try {
    val bitmap = createBitmap(width, height)
    setBounds(0, 0, width, height)
    draw(Canvas(bitmap))
    bitmap
} catch (_: RuntimeException) {
    // The drawable of another app can fail in any way.
    null
}

internal fun Bitmap.png(): ByteArray? = encoded(Bitmap.CompressFormat.PNG, 100)

/** Lossless WebP. Before Android 11 the quality 100 of the one WebP format means lossless. */
internal fun Bitmap.webp(): ByteArray? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        encoded(Bitmap.CompressFormat.WEBP_LOSSLESS, 100)
    } else {
        @Suppress("DEPRECATION")
        encoded(Bitmap.CompressFormat.WEBP, 100)
    }

internal fun Bitmap.encoded(format: Bitmap.CompressFormat, quality: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    return if (compress(format, quality, out)) out.toByteArray() else null
}
