package com.hrbridge.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartRateParserTest {

    @Test
    fun parse8BitContactNotSupported() {
        val sample = HeartRateParser.parse(byteArrayOf(0x00, 67))
        assertEquals(67, sample?.bpm)
        assertFalse(sample!!.contactSupported)
        assertFalse(sample.contactDetected)
    }

    @Test
    fun parse8BitContactDetected() {
        val sample = HeartRateParser.parse(byteArrayOf(0x06, 142.toByte()))
        assertEquals(142, sample?.bpm)
        assertTrue(sample!!.contactSupported)
        assertTrue(sample.contactDetected)
    }

    @Test
    fun parse8BitContactSupportedNotDetected() {
        val sample = HeartRateParser.parse(byteArrayOf(0x04, 72))
        assertEquals(72, sample?.bpm)
        assertTrue(sample!!.contactSupported)
        assertFalse(sample.contactDetected)
    }

    @Test
    fun parse16BitLittleEndian() {
        // flags=0x01 (16-bit), bpm=185 (0x00B9)
        val sample = HeartRateParser.parse(byteArrayOf(0x01, 0xB9.toByte(), 0x00))
        assertEquals(185, sample?.bpm)
    }

    @Test
    fun parse16BitWithEnergyExpendedAndRrIntervals() {
        // flags=0x19 (16-bit + EE + RR), bpm=152 (0x0098), EE=0x0010, RR=0x0320
        val payload = byteArrayOf(0x19, 0x98.toByte(), 0x00, 0x10, 0x00, 0x20, 0x03)
        val sample = HeartRateParser.parse(payload)
        assertEquals(152, sample?.bpm)
    }

    @Test
    fun rejectsZeroAndOutOfRangeValues() {
        assertNull(HeartRateParser.parse(byteArrayOf(0x00, 0)))
        assertNull(HeartRateParser.parse(byteArrayOf(0x00, 25)))
        assertNull(HeartRateParser.parse(byteArrayOf(0x01, 0xFA.toByte(), 0x00))) // 250 > 230
        assertNull(HeartRateParser.parse(byteArrayOf(0x00))) // too short
        assertNull(HeartRateParser.parse(byteArrayOf(0x01, 80))) // 16-bit too short
    }

    @Test
    fun encode8BitFormatsCleanPacket() {
        assertArrayEquals(byteArrayOf(0x06, 75), HeartRateParser.encode8Bit(75, reportContactDetected = true))
        assertArrayEquals(byteArrayOf(0x00, 75), HeartRateParser.encode8Bit(75, reportContactDetected = false))
    }
}
