package com.libresensor.app.data

import com.libresensor.app.protocol.CalibrationInfo
import com.libresensor.app.util.hexToBytes

data class SensorConfig(
    val uidHex: String,
    val address: String,
    val provisioningHex: String,
    val rootSlot: Int,
    val onboardedAt: Long,
    val securityGeneration: Int = 2,
    val modelName: String = "FreeStyle Libre 2+ (Gen2)",
    val lifetimeDays: Int = 15,
    val patchInfoHex: String = "",
    val unlockCode: Long = 42L,
    val unlockCount: Int = 0,
    val calibrationSerialized: String = ""
) {
    val uid: ByteArray get() = uidHex.hexToBytes()
    val provisioning: ByteArray
        get() = if (provisioningHex.isBlank()) ByteArray(0) else provisioningHex.hexToBytes()
    val patchInfo: ByteArray
        get() = if (patchInfoHex.isBlank()) ByteArray(0) else patchInfoHex.hexToBytes()
    val calibration: CalibrationInfo?
        get() = CalibrationInfo.deserialize(calibrationSerialized)
    val isGen1: Boolean get() = securityGeneration == 1
}
