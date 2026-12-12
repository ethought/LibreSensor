package com.libresensor.app.data

import com.libresensor.app.util.hexToBytes

data class SensorConfig(
    val uidHex: String,
    val address: String,
    val provisioningHex: String,
    val rootSlot: Int,
    val onboardedAt: Long
) {
    val uid: ByteArray get() = uidHex.hexToBytes()
    val provisioning: ByteArray get() = provisioningHex.hexToBytes()
}
