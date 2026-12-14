package com.libresensor.app.protocol

import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Factory calibration parameters extracted from decrypted Libre 2 (Gen1) FRAM.
 *
 * Used to convert raw BLE sensor counts and thermistor readings into
 * temperature-compensated glucose values (mg/dL) using the open-source
 * factory calibration model (DiaBLE / xDripSwift).
 */
data class CalibrationInfo(
    val i1: Int = 0,
    val i2: Int = 0,
    val i3: Int = 0,
    val i4: Int = 0,
    val i5: Int = 0,
    val i6: Int = 0
) {
    val isValid: Boolean
        get() = i2 in 1..1023 && i4 != i3 && i6 != 0

    fun serialize(): String = "$i1,$i2,$i3,$i4,$i5,$i6"

    companion object {
        private const val CA = 0.0009180023
        private const val CB = 0.0001964561
        private const val CC = 0.0000007061775
        private const val CD = 0.00000005283566

        private val t1Table: DoubleArray
        private val t2Table: DoubleArray

        init {
            val t1 = DoubleArray(1023)
            val t2 = DoubleArray(1023)
            var idx = 0
            for (g in 0 until 124) {
                val v2 = 0.03774424 * 1.01.pow(g)
                val start: Double
                val count: Int
                when {
                    g < 64 -> {
                        start = 0.75
                        count = 8
                    }
                    g < 87 -> {
                        start = 0.75
                        count = 9
                    }
                    g < 116 -> {
                        start = 1.0
                        count = 8
                    }
                    else -> {
                        start = 1.0
                        count = 9
                    }
                }
                for (k in 0 until count) {
                    t1[idx] = start + 0.25 * k
                    t2[idx] = v2
                    idx++
                }
            }
            t1Table = t1
            t2Table = t2
        }

        fun deserialize(raw: String?): CalibrationInfo? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split(",")
            if (parts.size != 6) return null
            val nums = parts.map { it.trim().toIntOrNull() ?: return null }
            return CalibrationInfo(nums[0], nums[1], nums[2], nums[3], nums[4], nums[5])
                .takeIf { it.isValid }
        }

        fun extractFromFram(fram: ByteArray): CalibrationInfo? {
            if (fram.size < 344) return null
            val headerStored = u16le(fram, 0)
            val footerStored = u16le(fram, 320)
            val headerCalc = Gen1Crypto.crc16(fram.copyOfRange(2, 24))
            val footerCalc = Gen1Crypto.crc16(fram.copyOfRange(322, 344))
            if (headerStored != headerCalc || footerStored != footerCalc) return null

            val i1 = readBits(fram, 2, 0, 3)
            val i2 = readBits(fram, 2, 3, 0xA)
            val i3Raw = readBits(fram, 0x150, 0, 8)
            val i4 = readBits(fram, 0x150, 8, 0xE)
            val negativeI3 = readBits(fram, 0x150, 0x21, 1) != 0
            val i5 = readBits(fram, 0x150, 0x28, 0xC) shl 2
            val i6 = readBits(fram, 0x150, 0x34, 0xC) shl 2

            val cal = CalibrationInfo(
                i1 = i1,
                i2 = i2,
                i3 = if (negativeI3) -i3Raw else i3Raw,
                i4 = i4,
                i5 = i5,
                i6 = i6
            )
            return cal.takeIf { it.isValid }
        }

        fun extractMaxLifeMinutes(fram: ByteArray): Int? {
            if (fram.size < 328) return null
            val footerStored = u16le(fram, 320)
            val footerCalc = Gen1Crypto.crc16(fram.copyOfRange(322, 344))
            if (footerStored != footerCalc) return null
            val maxLife = u16le(fram, 326)
            return maxLife.takeIf { it in 1440..30000 }
        }

        fun factoryGlucoseMgdl(
            rawValue: Int,
            rawTemperature: Int,
            temperatureAdjustment: Int,
            cal: CalibrationInfo
        ): Int? {
            if (rawValue <= 0 || !cal.isValid) return null
            val denom = (temperatureAdjustment + cal.i6).toDouble()
            if (denom <= 0.0 || rawTemperature <= 0) return null
            val r = (rawTemperature.toDouble() * 72500.0) / denom - 1000.0
            if (r <= 1.0) return null

            val logR = ln(r)
            val d = logR.pow(3) * CD + logR.pow(2) * CC + logR * CB + CA
            if (d <= 0.0) return null
            val temperature = 1.0 / d - 273.15

            val g1 = 65.0 * (rawValue - cal.i3).toDouble() / (cal.i4 - cal.i3).toDouble()
            val g2 = 1.045.pow(32.5 - temperature)
            val g3 = g1 * g2

            val v1 = t1Table[cal.i2 - 1]
            val v2 = t2Table[cal.i2 - 1]
            if (v2 <= 0.0) return null

            val value = ((g3 - v1) / v2).roundToInt()
            return value.coerceIn(20, 600)
        }

        private fun u16le(data: ByteArray, offset: Int): Int =
            (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

        private fun readBits(buffer: ByteArray, byteOffset: Int, bitOffset: Int, bitCount: Int): Int {
            var result = 0
            for (i in 0 until bitCount) {
                val totalBitOffset = byteOffset * 8 + bitOffset + i
                val byteIndex = totalBitOffset / 8
                val bit = totalBitOffset % 8
                if (totalBitOffset >= 0 &&
                    byteIndex < buffer.size &&
                    ((buffer[byteIndex].toInt() ushr bit) and 1) == 1
                ) {
                    result = result or (1 shl i)
                }
            }
            return result
        }
    }
}
