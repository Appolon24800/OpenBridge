// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import java.util.Locale

/**
 * Parser for Samsung BLE manufacturer data (company id 0x0075), the only discovery signal for a Galaxy
 * Watch on a non-Samsung phone. Behaviour follows docs/protocol/bt-surfaces.md §3.1-3.2, which cites
 * Galaxy Wearable's `ManufacturerUtil` and `SamsungMFFormat`/`WatchMFFormat`. Unlike Samsung's code, every
 * read is bounds-checked: a truncated field comes back as `null` instead of throwing.
 *
 * Offsets are into the *re-headered* buffer that Samsung parses: `[len+3, 0xFF, 0x75, 0x00, payload...]`.
 * Use [fromScanRecord] for a raw advertisement + scan response, or [fromManufacturerPayload] for the
 * payload after the company id (`ScanRecord.getManufacturerSpecificData(0x0075)`).
 */
public data class SamsungAdvertisement(
    val format: Format,
    /** The re-headered buffer that was parsed. */
    val raw: ByteArray,
    /** SS-LE feature bitmap (`b[8]`); 0 for other formats. */
    val features: Int = 0,
    /** Proximity block: tx power (signed dBm) if the 0x02 feature is present. */
    val txPower: Int? = null,
    /** Device category; [CATEGORY_WATCH] = 33. */
    val deviceCategory: Int? = null,
    val iconIndex: Int? = null,
    val deviceStatus: Int? = null,
    /** The "account" sequence byte (device block +4), used by the setup-mode test. */
    val account: Int? = null,
    /** 2-byte device (model) id, big-endian as Samsung stores it. */
    val deviceId: Int? = null,
    /** Raw `DeviceMode` byte ("bluetooth type"). See [mode]. */
    val deviceModeValue: Int? = null,
    /** Associate flags (assoc block +4). Bit 3 = a BR/EDR address key follows. */
    val associateFlags: Int? = null,
    val osVersion: Int? = null,
    /** 6-byte key from which the BR/EDR address is derived (see [bredrAddress]); null if absent. */
    val bredrAddressKey: ByteArray? = null,
    /** Legacy watch format: purpose byte (1 SETUP, 2/3 AUTOCONNECTION, 4 WEARING, 5 SWITCHING). */
    val legacyPurpose: Int? = null,
) {
    public enum class Format {
        /** `b[5]=00, b[6]=02`: Samsung "OLD" format (no watch fields parsed). */
        SS_OLD,

        /** `b[5]=09, b[7]=00`: SS BR/EDR format. */
        SS_BREDR,

        /** `b[5]=09, b[7]=02`: SS LE format, expected for a Wear OS Galaxy Watch. */
        SS_LE,

        /** Legacy `WatchMFFormat` (Tizen / early Wear OS plugin devices). */
        LEGACY_WATCH,

        /** Samsung company id, but no known layout. */
        UNKNOWN,
    }

    /** Samsung's `DeviceMode` values (bt-surfaces.md §3.2). */
    public enum class DeviceMode(public val value: Int) {
        DEFAULT(0),
        SETUP(1),
        AC(2),
        AC_SUPPORT_PHONE_SWITCHING(3),
        AC_AUTO_SWITCHING(4),
        PHONE_SWITCHING(5),
        CHARGING(6),
        REPAIRING(17),
        TRANSFERRING(21),
        ;

        public companion object {
            public fun of(value: Int?): DeviceMode? = entries.firstOrNull { it.value == value }
        }
    }

    public val mode: DeviceMode? get() = DeviceMode.of(deviceModeValue)

    /**
     * Samsung's `isWatchDevice()`: an SS format with category WATCH. For the legacy plugin format, Samsung
     * treats `type == 0xFF` (a device id is present) as a Wear OS watch (`DeviceManager.java:168-207`).
     */
    public val isWatch: Boolean
        get() = when (format) {
            Format.SS_LE, Format.SS_BREDR -> deviceCategory == CATEGORY_WATCH
            Format.LEGACY_WATCH -> deviceId != null
            else -> false
        }

    /** Samsung's setup-mode test: `DeviceMode` SETUP, or the SS-LE feature/account pattern, or legacy purpose 1. */
    public val isSetupMode: Boolean
        get() {
            if (mode == DeviceMode.SETUP) return true
            if (format == Format.LEGACY_WATCH) return legacyPurpose == 1
            if (format != Format.SS_LE) return false
            val acc = account ?: return false
            return when (features) {
                0x14 -> acc == 0x08 || acc == 0x09
                0x94 -> acc in setOf(0x88, 0x89, 0x08, 0x09)
                else -> false
            }
        }

    /** Device id as Samsung prints it, e.g. `"01A3"`. */
    public val deviceIdHex: String? get() = deviceId?.let { String.format(Locale.ROOT, "%04X", it) }

    /**
     * The watch's BR/EDR (classic) address, derived as Samsung's `SamsungMFConverter.convertLEtoBR` does:
     * `br[i] = key[5 - i] xor le[i]`. Returns null when the advert has no key. [leAddress] is the address
     * the advertisement came from.
     */
    public fun bredrAddress(leAddress: String): String? {
        val key = bredrAddressKey ?: return null
        if (key.all { it.toInt() == 0 }) return null // Samsung's isValidBRAddress()
        val le = BluetoothAddresses.toBytes(leAddress)
        return BluetoothAddresses.fromBytes(ByteArray(6) { i -> (key[5 - i].toInt() xor le[i].toInt()).toByte() })
    }

    /** One-line summary for logs and the device picker. */
    public fun describe(): String = buildString {
        append(format.name)
        deviceCategory?.let { append(" cat=").append(it).append(if (it == CATEGORY_WATCH) "(watch)" else "") }
        deviceIdHex?.let { append(" id=").append(it) }
        mode?.let { append(" mode=").append(it.name) } ?: deviceModeValue?.let { append(" mode=").append(it) }
        legacyPurpose?.let { append(" purpose=").append(it) }
        osVersion?.let { append(" os=").append(it) }
        if (isSetupMode) append(" SETUP")
    }

    override fun equals(other: Any?): Boolean = other is SamsungAdvertisement && raw.contentEquals(other.raw)

    override fun hashCode(): Int = raw.contentHashCode()

    public companion object {
        public const val COMPANY_ID: Int = 0x0075

        /** Byte-swapped company id that Samsung's scan filter also accepts (firmware endianness bugs). */
        public const val COMPANY_ID_SWAPPED: Int = 0x7500

        public const val CATEGORY_WATCH: Int = 33

        private const val AD_TYPE_MANUFACTURER = 0xFF

        // SS-LE feature bits and block sizes (SamsungMFFormat.setManufacturerType).
        private const val FEATURE_PACKET_NUMBER = 0x01
        private const val FEATURE_PROXIMITY = 0x02
        private const val FEATURE_DEVICE = 0x04
        private const val FEATURE_CONNECTIVITY = 0x08
        private const val FEATURE_ASSOCIATED = 0x10

        /**
         * Extracts and concatenates every Samsung manufacturer-data payload (company id `75 00` or `00 75`)
         * from a raw scan record (advertisement + scan response, as `ScanRecord.getBytes()` returns it),
         * like `ManufacturerUtil.getManufacturerDataFromScanResult`. Returns null if there is none.
         */
        public fun extractSamsungPayload(scanRecord: ByteArray): ByteArray? {
            val parts = mutableListOf<ByteArray>()
            var i = 0
            while (i < scanRecord.size) {
                val len = scanRecord[i].toInt() and 0xFF
                if (len == 0) break // padding: end of significant data
                val end = i + 1 + len
                if (end > scanRecord.size) break // truncated AD structure
                if (len >= 3 && (scanRecord[i + 1].toInt() and 0xFF) == AD_TYPE_MANUFACTURER) {
                    val lo = scanRecord[i + 2].toInt() and 0xFF
                    val hi = scanRecord[i + 3].toInt() and 0xFF
                    if ((lo == 0x75 && hi == 0x00) || (lo == 0x00 && hi == 0x75)) {
                        parts += scanRecord.copyOfRange(i + 4, end)
                    }
                }
                i = end
            }
            if (parts.isEmpty()) return null
            val out = ByteArray(parts.sumOf { it.size })
            var pos = 0
            for (p in parts) {
                p.copyInto(out, pos); pos += p.size
            }
            return out
        }

        /** Samsung's `addHeaderFromScanResult`: `[len+3, 0xFF, 0x75, 0x00] + payload`. */
        public fun addHeader(payload: ByteArray): ByteArray {
            val out = ByteArray(payload.size + 4)
            out[0] = (payload.size + 3).toByte()
            out[1] = 0xFF.toByte()
            out[2] = 0x75
            out[3] = 0x00
            payload.copyInto(out, 4)
            return out
        }

        /** Parses a raw scan record. Null if it carries no Samsung manufacturer data. */
        public fun fromScanRecord(scanRecord: ByteArray): SamsungAdvertisement? =
            extractSamsungPayload(scanRecord)?.let(::fromManufacturerPayload)

        /** Parses the payload that follows the company id. */
        public fun fromManufacturerPayload(payload: ByteArray): SamsungAdvertisement = parse(addHeader(payload))

        /**
         * Parses a re-headered buffer (`b[0..3]` = header) in Samsung's order (`DeviceManager.getWearableDevice`):
         * an SS-format watch wins; otherwise the legacy plugin format is tried (its service id `00 02` also
         * matches the SS "OLD" signature); otherwise the SS result or [Format.UNKNOWN] is returned.
         */
        public fun parse(b: ByteArray): SamsungAdvertisement {
            val r = Reader(b)
            val ss = parseSs(b, r)
            if (ss != null && ss.isWatch) return ss
            return parseLegacy(b, r) ?: ss ?: SamsungAdvertisement(Format.UNKNOWN, b)
        }

        private fun parseSs(b: ByteArray, r: Reader): SamsungAdvertisement? {
            if (b.size < 9) return null
            val b5 = r.u8(5)
            return when {
                b5 == 0x00 && r.u8(6) == 0x02 -> SamsungAdvertisement(Format.SS_OLD, b)
                b5 == 0x09 && r.u8(7) == 0x00 -> parseSsBredr(b, r)
                b5 == 0x09 && r.u8(7) == 0x02 -> parseSsLe(b, r)
                else -> null
            }
        }

        private fun parseSsLe(b: ByteArray, r: Reader): SamsungAdvertisement {
            val features = r.u8(8) ?: 0
            // Blocks follow b[8] in bit order (SamsungMFFormat.setManufacturerType).
            var pos = 9
            var proximity: Int? = null
            var device: Int? = null
            var assoc: Int? = null
            if (features and FEATURE_PACKET_NUMBER != 0) pos += 1
            if (features and FEATURE_PROXIMITY != 0) { proximity = pos; pos += 2 }
            if (features and FEATURE_DEVICE != 0) { device = pos; pos += 6 }
            if (features and FEATURE_CONNECTIVITY != 0) pos += 18
            if (features and FEATURE_ASSOCIATED != 0) assoc = pos

            val flags = assoc?.let { r.u8(it + 4) }
            val key = if (assoc != null && flags != null && flags and 0x08 != 0) {
                // setBTMacAddress: the key starts after the optional CRC (2), P2P MAC (6) and hash (9) fields.
                val skip = (if (flags and 0x01 != 0) 2 else 0) +
                    (if (flags and 0x02 != 0) 6 else 0) +
                    (if (flags and 0x04 != 0) 9 else 0)
                r.bytes(assoc + 5 + skip, 6)
            } else {
                null
            }
            return SamsungAdvertisement(
                format = Format.SS_LE,
                raw = b,
                features = features,
                txPower = proximity?.let { r.s8(it + 1) },
                deviceCategory = device?.let { r.u8(it) },
                iconIndex = device?.let { r.u8(it + 1) },
                deviceStatus = device?.let { r.u8(it + 2) },
                account = device?.let { r.u8(it + 4) },
                deviceId = assoc?.let { r.u16(it + 1) },
                deviceModeValue = assoc?.let { r.u8(it + 3) },
                associateFlags = flags,
                osVersion = assoc?.let { r.u8(it + 5) },
                bredrAddressKey = key,
            )
        }

        private fun parseSsBredr(b: ByteArray, r: Reader): SamsungAdvertisement {
            // SamsungMFFormat type 2: category b[10], icon b[11], OS b[15]; assoc data length at b[31].
            val assocLen = r.u8(31)
            val hasAssoc = assocLen != null && assocLen > 0 && b.size > assocLen + 31
            return SamsungAdvertisement(
                format = Format.SS_BREDR,
                raw = b,
                deviceCategory = r.u8(10),
                iconIndex = r.u8(11),
                osVersion = r.u8(15),
                deviceId = if (hasAssoc) r.u16(32) else null,
                deviceModeValue = if (hasAssoc) r.u8(34) else null,
            )
        }

        /** `WatchMFFormat`: `b[4]` version 1, service id `00 02`, plugin id `00 01`. */
        private fun parseLegacy(b: ByteArray, r: Reader): SamsungAdvertisement? {
            if (r.u8(4) != 1 || r.u16(5) != 0x0002 || r.u16(7) != 0x0001) return null
            val type = r.u8(10)
            val hasDeviceId = type == 0xFF
            return SamsungAdvertisement(
                format = Format.LEGACY_WATCH,
                raw = b,
                legacyPurpose = r.u8(9),
                deviceId = if (hasDeviceId) r.u16(13) else null,
                deviceCategory = if (hasDeviceId) r.u8(15) else null,
                osVersion = if (hasDeviceId) r.u8(16) else null,
            )
        }
    }

    /** Bounds-checked reads; out-of-range reads return null. */
    private class Reader(private val b: ByteArray) {
        fun u8(i: Int): Int? = if (i in b.indices) b[i].toInt() and 0xFF else null
        fun s8(i: Int): Int? = if (i in b.indices) b[i].toInt() else null
        fun u16(i: Int): Int? {
            val hi = u8(i) ?: return null
            val lo = u8(i + 1) ?: return null
            return (hi shl 8) or lo
        }
        fun bytes(i: Int, n: Int): ByteArray? = if (i >= 0 && i + n <= b.size) b.copyOfRange(i, i + n) else null
    }
}
