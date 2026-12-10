package com.hrbridge.ble

data class HeartRateSample(
    val bpm: Int,
    val contactSupported: Boolean,
    val contactDetected: Boolean,
)

object HeartRateParser {
    const val MIN_VALID_BPM = 30
    const val MAX_VALID_BPM = 230

    /**
     * Parses a standard BLE Heart Rate Measurement (0x2A37) payload.
     * Returns null if malformed or outside physiological bounds (30..230 bpm).
     */
    fun parse(payload: ByteArray): HeartRateSample? {
        if (payload.size < 2) return null

        val flags = payload[0].toInt() and 0xFF
        val is16Bit = (flags and 0x01) != 0
        val contactBits = (flags shr 1) and 0x03
        val contactSupported = (contactBits and 0x02) != 0
        val contactDetected = contactSupported && (contactBits and 0x01) != 0

        val bpm = if (is16Bit) {
            if (payload.size < 3) return null
            (payload[1].toInt() and 0xFF) or ((payload[2].toInt() and 0xFF) shl 8)
        } else {
            payload[1].toInt() and 0xFF
        }

        if (bpm < MIN_VALID_BPM || bpm > MAX_VALID_BPM) return null

        return HeartRateSample(
            bpm = bpm,
            contactSupported = contactSupported,
            contactDetected = contactDetected,
        )
    }

    /**
     * Encodes a clean 2-byte 8-bit Heart Rate Measurement (0x2A37) packet
     * without RR-intervals or Energy Expended.
     *
     * flags = 0x06 (8-bit HR, Sensor Contact Supported & Detected)
     * or 0x00 (8-bit HR, Sensor Contact Not Supported).
     */
    fun encode8Bit(bpm: Int, reportContactDetected: Boolean = true): ByteArray {
        val clamped = bpm.coerceIn(1, 255)
        val flags: Byte = if (reportContactDetected) 0x06 else 0x00
        return byteArrayOf(flags, clamped.toByte())
    }
}
