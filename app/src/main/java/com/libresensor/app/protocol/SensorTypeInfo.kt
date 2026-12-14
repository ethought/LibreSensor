package com.libresensor.app.protocol

data class PatchInfoMeta(
    val modelName: String,
    val securityGeneration: Int,
    val lifetimeDays: Int,
    val isPlus: Boolean
)

/**
 * Classifies FreeStyle Libre 2 / Libre 2+ sensors from their 6-byte NFC
 * patchInfo response (command 0xA1 with no subcommand).
 */
object SensorTypeInfo {

    fun parsePatchInfo(patchInfo: ByteArray): PatchInfoMeta {
        if (patchInfo.isEmpty()) {
            return PatchInfoMeta(
                modelName = "FreeStyle Libre 2+ (Gen2)",
                securityGeneration = 2,
                lifetimeDays = 15,
                isPlus = true
            )
        }

        val b0 = patchInfo[0].toInt() and 0xFF
        val b2 = if (patchInfo.size > 2) patchInfo[2].toInt() and 0xFF else 0
        val family = (b2 ushr 4) and 0x0F
        val genNibble = b2 and 0x0F

        val isGen2 = when {
            b0 == 0x76 || b0 == 0x2B || b0 == 0x2C -> true
            b0 == 0x9D || b0 == 0xC5 || b0 == 0xC6 || b0 == 0x7F -> false
            family == 3 -> genNibble >= 9
            family == 7 -> genNibble >= 4
            else -> true
        }

        val isPlus = when {
            b0 == 0xC6 || b0 == 0x2C -> true
            b0 == 0x7F -> genNibble > 0
            b0 == 0x2B -> genNibble > 9
            else -> false
        }

        val lifetimeDays = if (isPlus) 15 else 14
        val genLabel = if (isGen2) "Gen2" else "Gen1"
        val modelName = if (isPlus) {
            "FreeStyle Libre 2+ ($genLabel)"
        } else {
            "FreeStyle Libre 2 ($genLabel)"
        }

        return PatchInfoMeta(
            modelName = modelName,
            securityGeneration = if (isGen2) 2 else 1,
            lifetimeDays = lifetimeDays,
            isPlus = isPlus
        )
    }
}
