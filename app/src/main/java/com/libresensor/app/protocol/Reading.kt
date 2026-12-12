package com.libresensor.app.protocol

data class Reading(
    val sensorSerial: String,
    val recordId: Int,
    val measuredAt: Long,
    val mgdl: Int,
    val trendRate: Double,
    val trendArrow: Int,
    val quality: String,
    val isHistory: Boolean,
    val wearMinutes: Int,
    val sensorStartEpoch: Long,
    val raw: String
)
