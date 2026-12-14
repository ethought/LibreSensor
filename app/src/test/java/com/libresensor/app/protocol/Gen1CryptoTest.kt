package com.libresensor.app.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Gen1CryptoTest {

    private val testUid = byteArrayOf(
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0xE0.toByte()
    )
    private val euLibre2PatchInfo = byteArrayOf(
        0x9D.toByte(), 0x08, 0x30, 0x01, 0x71, 0x00
    )

    @Test
    fun classifiesLibre2AndLibre2PlusPatchInfo() {
        val euGen1 = SensorTypeInfo.parsePatchInfo(euLibre2PatchInfo)
        assertEquals(1, euGen1.securityGeneration)
        assertEquals(14, euGen1.lifetimeDays)
        assertFalse(euGen1.isPlus)

        val euPlusGen1 = SensorTypeInfo.parsePatchInfo(
            byteArrayOf(0xC6.toByte(), 0x09, 0x31, 0x01, 0x71, 0x00)
        )
        assertEquals(1, euPlusGen1.securityGeneration)
        assertEquals(15, euPlusGen1.lifetimeDays)
        assertTrue(euPlusGen1.isPlus)

        val eu2025Libre2 = SensorTypeInfo.parsePatchInfo(
            byteArrayOf(0x7F, 0x0E, 0x30, 0x01, 0x71, 0x00)
        )
        assertEquals(1, eu2025Libre2.securityGeneration)
        assertEquals(14, eu2025Libre2.lifetimeDays)
        assertFalse(eu2025Libre2.isPlus)

        val eu2025Plus = SensorTypeInfo.parsePatchInfo(
            byteArrayOf(0x7F, 0x0E, 0x31, 0x01, 0x71, 0x00)
        )
        assertEquals(1, eu2025Plus.securityGeneration)
        assertEquals(15, eu2025Plus.lifetimeDays)
        assertTrue(eu2025Plus.isPlus)

        val usGen2 = SensorTypeInfo.parsePatchInfo(
            byteArrayOf(0x76, 0x0A, 0x39, 0x02, 0x00, 0x00)
        )
        assertEquals(2, usGen2.securityGeneration)
        assertEquals(14, usGen2.lifetimeDays)
        assertFalse(usGen2.isPlus)

        val usPlusGen2 = SensorTypeInfo.parsePatchInfo(
            byteArrayOf(0x2C, 0x0A, 0x3A, 0x02, 0x00, 0x00)
        )
        assertEquals(2, usPlusGen2.securityGeneration)
        assertEquals(15, usPlusGen2.lifetimeDays)
        assertTrue(usPlusGen2.isPlus)
    }

    @Test
    fun buildsGen1StreamingUnlockPayload() {
        val p1 = Gen1Crypto.streamingUnlockPayload(testUid, euLibre2PatchInfo, 42L, 1)
        val p2 = Gen1Crypto.streamingUnlockPayload(testUid, euLibre2PatchInfo, 42L, 2)
        assertNotNull(p1)
        assertNotNull(p2)
        assertEquals(12, p1!!.size)
        assertEquals(43, p1[0].toInt() and 0xFF)
        assertEquals(44, p2!![0].toInt() and 0xFF)
        assertFalse(p1.contentEquals(p2))
    }

    @Test
    fun bleDecryptRoundTripAndCrcValidation() {
        val plain44 = ByteArray(44) { i -> (i * 7 + 3).toByte() }
        val crc = Gen1Crypto.crc16(plain44.copyOfRange(0, 42))
        plain44[42] = (crc and 0xFF).toByte()
        plain44[43] = ((crc ushr 8) and 0xFF).toByte()

        val seq0: Byte = 0x12
        val seq1: Byte = 0x34
        val keystream = Gen1Crypto.bleKeystream(testUid, seq0, seq1)
        val encrypted46 = ByteArray(46)
        encrypted46[0] = seq0
        encrypted46[1] = seq1
        for (i in 0 until 44) {
            encrypted46[i + 2] = ((plain44[i].toInt() and 0xFF) xor (keystream[i].toInt() and 0xFF)).toByte()
        }

        val decrypted = Gen1Crypto.decryptBle(testUid, encrypted46)
        assertNotNull(decrypted)
        assertArrayEquals(plain44, decrypted)

        // Tamper 1 bit -> CRC must fail
        encrypted46[10] = (encrypted46[10].toInt() xor 0x01).toByte()
        assertNull(Gen1Crypto.decryptBle(testUid, encrypted46))
    }

    @Test
    fun framDecryptAndCalibrationExtractionRoundTrip() {
        val plainFram = ByteArray(344)
        // Set maxLife = 20160 (14 days) at bytes 326..327
        plainFram[326] = (20160 and 0xFF).toByte()
        plainFram[327] = ((20160 ushr 8) and 0xFF).toByte()
        // Encode valid i2 = 500 at byte 2 bit 3 (10 bits) -> (500 << 3) = 4000 = 0x0FA0
        plainFram[2] = (0xA0).toByte()
        plainFram[3] = (0x0F).toByte()
        // Encode i3 = 10 at 0x150 byte 0, i4 = 1000 at 0x150 bit 8 (14 bits)
        plainFram[0x150] = 10
        plainFram[0x151] = (1000 and 0xFF).toByte()
        plainFram[0x152] = ((1000 ushr 8) and 0x3F).toByte()
        // Encode i6 (raw 12 bits << 2) at 0x150 bit 0x34 (byte 0x156 bit 4) -> non-zero 2000 (raw 500)
        val i6Raw = 500
        plainFram[0x156] = ((i6Raw and 0x0F) shl 4).toByte()
        plainFram[0x157] = ((i6Raw ushr 4) and 0xFF).toByte()

        val headerCrc = Gen1Crypto.crc16(plainFram.copyOfRange(2, 24))
        plainFram[0] = (headerCrc and 0xFF).toByte()
        plainFram[1] = ((headerCrc ushr 8) and 0xFF).toByte()
        val footerCrc = Gen1Crypto.crc16(plainFram.copyOfRange(322, 344))
        plainFram[320] = (footerCrc and 0xFF).toByte()
        plainFram[321] = ((footerCrc ushr 8) and 0xFF).toByte()

        // Encrypt using XOR symmetry of decryptFram
        val encrypted = Gen1Crypto.decryptFram(testUid, euLibre2PatchInfo, plainFram)!!
        val recovered = Gen1Crypto.decryptFram(testUid, euLibre2PatchInfo, encrypted)!!
        assertArrayEquals(plainFram, recovered)

        assertEquals(20160, CalibrationInfo.extractMaxLifeMinutes(recovered))
        val cal = CalibrationInfo.extractFromFram(recovered)
        assertNotNull(cal)
        assertEquals(500, cal!!.i2)
        assertEquals(10, cal.i3)
        assertEquals(1000, cal.i4)
        assertEquals(2000, cal.i6)

        val roundTrip = CalibrationInfo.deserialize(cal.serialize())
        assertEquals(cal, roundTrip)
    }

    @Test
    fun factoryGlucoseProducesPhysiologicalOutput() {
        // Typical Libre 2 factory calibration coefficients
        val cal = CalibrationInfo(i1 = 3, i2 = 450, i3 = 15, i4 = 5500, i5 = 12000, i6 = 12000)
        val mgdl = CalibrationInfo.factoryGlucoseMgdl(
            rawValue = 1100,
            rawTemperature = 8000,
            temperatureAdjustment = 0,
            cal = cal
        )
        assertNotNull(mgdl)
        assertTrue("Expected reasonable mg/dL, got $mgdl", mgdl!! in 40..400)
    }
}
