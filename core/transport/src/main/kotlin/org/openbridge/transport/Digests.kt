/*
 * SPDX-FileCopyrightText: 2015, microG Project Team
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Ported from microg/Wearable WearableConnection.java (base64encode, calculateDigest).
 * Modified by OpenBridge contributors, 2026.
 */

package org.openbridge.transport

import java.security.MessageDigest

/** Digest helpers used for `MessagePiece.digest`, asset digests and asset file names. */
public object Digests {
    private const val B64ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** URL-safe Base64 without padding, exactly as upstream's hand-written encoder. */
    @JvmStatic
    public fun base64encode(bytes: ByteArray): String {
        val paddingCount = (3 - bytes.size % 3) % 3
        val padded = bytes.copyOf(bytes.size + paddingCount)
        val sb = StringBuilder((padded.size / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val j = ((padded[i].toInt() and 0xff) shl 16) +
                ((padded[i + 1].toInt() and 0xff) shl 8) +
                (padded[i + 2].toInt() and 0xff)
            sb.append(B64ALPHABET[(j shr 18) and 0x3f])
                .append(B64ALPHABET[(j shr 12) and 0x3f])
                .append(B64ALPHABET[(j shr 6) and 0x3f])
                .append(B64ALPHABET[j and 0x3f])
            i += 3
        }
        return sb.substring(0, sb.length - paddingCount)
    }

    /** SHA-1 of [bytes], encoded with [base64encode]. */
    @JvmStatic
    public fun calculateDigest(bytes: ByteArray): String =
        base64encode(MessageDigest.getInstance("SHA-1").digest(bytes))
}
