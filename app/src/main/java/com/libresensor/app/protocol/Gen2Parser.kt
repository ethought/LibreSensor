package com.libresensor.app.protocol

import com.libresensor.app.util.toHex
import kotlin.math.abs

/**
 * Parses the decrypted 46-byte Gen2 BLE frame.
 *
 * The frame contains seven near-real-time trend values and three stored
 * 15-minute history values, plus the sensor's wear time. Raw glucose is in
 * tenths of mg/dL. See the Libre 2/2+ BLE format notes in DiaBLE and Juggluco.
 */
object Gen2Parser {

    private val trendOffsets = intArrayOf(0, 2, 4, 6, 7, 12, 15)

    private data class TrendValue(val id: Int, val mgdl: Int, val measuredAt: Long)

    fun parse(
        frame: ByteArray,
        now: Long,
        sensorSerial: String,
        calibration: CalibrationInfo? = null
    ): List<Reading> {
        if (frame.size < 42) return emptyList()

        val wearMinutes = (frame[40].toInt() and 0xFF) or
                ((frame[41].toInt() and 0xFF) shl 8)
        if (wearMinutes <= 0) return emptyList()

        val rawHex = frame.toHex()
        val sensorStart = now - wearMinutes * 60_000L
        val result = ArrayList<Reading>(10)

        val trendValues = ArrayList<TrendValue>(7)

        for (i in 0 until 10) {
            val rawValue = readBits(frame, i * 4, 0, 0xE)
            val rawTemperature = readBits(frame, i * 4, 0xE, 0xC) shl 2
            var temperatureAdjustment = readBits(frame, i * 4, 0x1A, 0x5) shl 2
            val negativeAdjustment = readBits(frame, i * 4, 0x1F, 0x1)
            if (negativeAdjustment != 0) {
                temperatureAdjustment = -temperatureAdjustment
            }

            val id = if (i < 7) {
                wearMinutes - trendOffsets[i]
            } else {
                ((wearMinutes - 2) / 15) * 15 - 15 * (i - 7)
            }
            if (id < 0) continue

            val ageMinutes = (wearMinutes - id).coerceAtLeast(0)
            val measuredAt = now - ageMinutes * 60_000L
            val mgdl = if (rawValue > 0 && calibration != null && calibration.isValid) {
                CalibrationInfo.factoryGlucoseMgdl(
                    rawValue = rawValue,
                    rawTemperature = rawTemperature,
                    temperatureAdjustment = temperatureAdjustment,
                    cal = calibration
                ) ?: (rawValue / 10)
            } else {
                rawValue / 10
            }
            val quality = when {
                rawValue == 0 -> "error"
                id < 60 -> "warmup"
                else -> "ok"
            }

            if (i < 7 && rawValue > 0) {
                trendValues.add(TrendValue(id, mgdl, measuredAt))
            }

            result.add(
                Reading(
                    sensorSerial = sensorSerial,
                    recordId = id,
                    measuredAt = measuredAt,
                    mgdl = mgdl,
                    trendRate = 0.0,
                    trendArrow = 3,
                    quality = quality,
                    isHistory = i >= 7,
                    wearMinutes = wearMinutes,
                    sensorStartEpoch = sensorStart,
                    raw = rawHex
                )
            )
        }

        if (trendValues.isEmpty()) return result

        val latest = trendValues.first()
        val previous = trendValues
            .drop(1)
            .firstOrNull { abs(latest.id - it.id) >= 5 && it.mgdl > 0 }

        val rate = if (previous != null && latest.id != previous.id) {
            (latest.mgdl - previous.mgdl).toDouble() / (latest.id - previous.id)
        } else {
            0.0
        }
        val arrow = trendArrow(rate)

        return result.map { reading ->
            if (reading.isHistory) reading
            else reading.copy(trendRate = rate, trendArrow = arrow)
        }
    }

    private fun trendArrow(rate: Double): Int = when {
        rate >= 3.0 -> 5
        rate >= 1.5 -> 4
        rate > -1.5 -> 3
        rate > -3.0 -> 2
        else -> 1
    }

    private fun readBits(buffer: ByteArray, byteOffset: Int, bitOffset: Int, bitCount: Int): Int {
        if (bitCount == 0) return 0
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
