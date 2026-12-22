package org.openbridge.app.platform

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.util.Base64
import androidx.core.net.toUri
import org.openbridge.app.Platform

/** The largest side of the album art on the wire, in pixels. The watch face is 480 pixels. */
private const val MAX_SIDE = 400

/**
 * The largest album art on the wire, in bytes. The Wear message API takes 100 KB in one message, and the
 * largest message of the stock phone in the capture of 2026-11-27 is 14.5 KB, so the art stays small.
 */
private const val MAX_BYTES = 32 * 1024

/** The album art of one session as a Base64 JPEG, encoded once per track. */
internal class Artwork {
    /**
     * What stays the same while the art does. The bitmap itself does not: each read of the metadata
     * unparcels a new one.
     */
    private data class Key(val size: Pair<Int, Int>?, val uri: String?, val track: List<String?>)

    private var key: Key? = null
    private var encoded: String? = null

    @Synchronized
    fun of(metadata: MediaMetadata): String? {
        val bitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
        val uris = listOfNotNull(
            metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
            metadata.getString(MediaMetadata.METADATA_KEY_ART_URI),
        )
        val current = Key(bitmap?.let { it.width to it.height }, uris.firstOrNull(), track(metadata))
        if (current != key) {
            // The player can recycle its bitmap meanwhile: the track then has no art.
            encoded = runCatching { (bitmap ?: uris.firstNotNullOfOrNull(::load))?.let(::encode) }.getOrNull()
            key = current
        }
        return encoded
    }

    private fun track(metadata: MediaMetadata): List<String?> = listOf(
        metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
        metadata.text(MediaMetadata.METADATA_KEY_TITLE),
        metadata.text(MediaMetadata.METADATA_KEY_ARTIST),
        metadata.text(MediaMetadata.METADATA_KEY_ALBUM),
    )

    /** The address is the player's to share: opening it may be refused. */
    private fun load(uri: String): Bitmap? = runCatching {
        Platform.context.contentResolver.openInputStream(uri.toUri())?.use(BitmapFactory::decodeStream)
    }.getOrNull()

    /** The best JPEG that fits the limits, or null when none does. */
    private fun encode(bitmap: Bitmap): String? {
        var side = MAX_SIDE
        while (side >= 64) {
            val scaled = bitmap.fitting(side)
            for (quality in intArrayOf(88, 72, 56)) {
                val jpeg = scaled.encoded(Bitmap.CompressFormat.JPEG, quality)
                if (jpeg != null && jpeg.size <= MAX_BYTES) return Base64.encodeToString(jpeg, Base64.NO_WRAP)
            }
            side /= 2
        }
        return null
    }
}
