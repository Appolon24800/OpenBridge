// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.companion

/**
 * A Wear OS app as the data layer names it: the package name and the SHA-1 of its signing certificate
 * (40 lowercase hex characters). Records on the wire carry both, and a peer grants access by matching
 * them, so an app that publishes on behalf of another must reproduce the pair exactly.
 */
public class AppIdentity(public val packageName: String, public val signatureDigest: String) {
    init {
        require(packageName.isNotEmpty()) { "packageName must not be empty" }
        require(signatureDigest.matches(DIGEST)) { "signatureDigest must be 40 lowercase hex characters, was \"$signatureDigest\"" }
    }

    /** The digest as the 20 raw bytes a `trusted_packages` payload carries. */
    internal val digestBytes: ByteArray = ByteArray(SHA1_BYTES) { i ->
        signatureDigest.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    override fun equals(other: Any?): Boolean = other is AppIdentity &&
        other.packageName == packageName && other.signatureDigest == signatureDigest

    override fun hashCode(): Int = 31 * packageName.hashCode() + signatureDigest.hashCode()

    override fun toString(): String = "$packageName/$signatureDigest"

    public companion object {
        private const val SHA1_BYTES = 20
        private val DIGEST = Regex("[0-9a-f]{40}")

        /**
         * Google Play services. A stock phone publishes capability and trusted-peer records through it,
         * so those records name it as owner.
         */
        public val GMS: AppIdentity = AppIdentity("com.google.android.gms", "38918a453d07199354f8b19af05ec6562ced5788")
    }
}
