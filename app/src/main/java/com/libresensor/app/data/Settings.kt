package com.libresensor.app.data

import android.content.Context
import android.content.SharedPreferences
import com.libresensor.app.analytics.GlucoseUnit
import com.libresensor.app.analytics.GlucoseUnits
import com.libresensor.app.analytics.TargetRange
import java.util.UUID

class Settings(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var endpoint: String
        get() = prefs.getString(KEY_ENDPOINT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ENDPOINT, value).apply()

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TOKEN, value).apply()

    var deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, "") ?: ""
            if (existing.isNotBlank()) return existing
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
            return generated
        }
        set(value) = prefs.edit().putString(KEY_DEVICE_ID, value).apply()

    var sensorStartEpoch: Long
        get() = prefs.getLong(KEY_SENSOR_START, 0L)
        set(value) = prefs.edit().putLong(KEY_SENSOR_START, value).apply()

    var glucoseUnit: GlucoseUnit
        get() {
            val saved = prefs.getString(KEY_UNIT, null) ?: return GlucoseUnits.defaultForLocale()
            return if (saved == "mgdl") GlucoseUnit.MGDL else GlucoseUnit.MMOL
        }
        set(value) {
            prefs.edit().putString(KEY_UNIT, if (value == GlucoseUnit.MGDL) "mgdl" else "mmol").apply()
        }

    var targetLowMgdl: Int
        get() = prefs.getInt(KEY_TARGET_LOW, 70).coerceIn(55, 110)
        set(value) = prefs.edit().putInt(KEY_TARGET_LOW, value.coerceIn(55, 110)).apply()

    var targetHighMgdl: Int
        get() = prefs.getInt(KEY_TARGET_HIGH, 180).coerceIn(120, 260)
        set(value) = prefs.edit().putInt(KEY_TARGET_HIGH, value.coerceIn(120, 260)).apply()

    fun targetRange(): TargetRange = TargetRange(
        lowMgdl = targetLowMgdl,
        highMgdl = targetHighMgdl
    )

    fun saveSettings(endpoint: String, token: String, deviceId: String) {
        prefs.edit()
            .putString(KEY_ENDPOINT, endpoint.trim())
            .putString(KEY_TOKEN, token.trim())
            .putString(KEY_DEVICE_ID, deviceId.trim().ifBlank { UUID.randomUUID().toString() })
            .apply()
    }

    fun saveSensor(config: SensorConfig) {
        prefs.edit()
            .putString(KEY_SENSOR_UID, config.uidHex)
            .putString(KEY_SENSOR_ADDRESS, config.address)
            .putString(KEY_SENSOR_PROVISIONING, config.provisioningHex)
            .putInt(KEY_SENSOR_ROOT, config.rootSlot)
            .putLong(KEY_SENSOR_ONBOARDED, config.onboardedAt)
            .putInt(KEY_SENSOR_GEN, config.securityGeneration)
            .putString(KEY_SENSOR_MODEL, config.modelName)
            .putInt(KEY_SENSOR_LIFETIME_DAYS, config.lifetimeDays)
            .putString(KEY_SENSOR_PATCH_INFO, config.patchInfoHex)
            .putLong(KEY_SENSOR_UNLOCK_CODE, config.unlockCode)
            .putInt(KEY_SENSOR_UNLOCK_COUNT, config.unlockCount)
            .putString(KEY_SENSOR_CALIBRATION, config.calibrationSerialized)
            .apply()
    }

    fun incrementUnlockCount(): Int {
        val next = (prefs.getInt(KEY_SENSOR_UNLOCK_COUNT, 0) + 1) and 0xFFFF
        prefs.edit().putInt(KEY_SENSOR_UNLOCK_COUNT, next).apply()
        return next
    }

    fun sensorConfig(): SensorConfig? {
        val uid = prefs.getString(KEY_SENSOR_UID, null) ?: return null
        val address = prefs.getString(KEY_SENSOR_ADDRESS, null) ?: return null
        val provisioning = prefs.getString(KEY_SENSOR_PROVISIONING, "") ?: ""
        val root = prefs.getInt(KEY_SENSOR_ROOT, 1)
        val onboarded = prefs.getLong(KEY_SENSOR_ONBOARDED, 0L)
        val gen = prefs.getInt(KEY_SENSOR_GEN, 2)
        if (gen == 2 && provisioning.isBlank()) return null
        val model = prefs.getString(KEY_SENSOR_MODEL, null)
            ?: if (gen == 1) "FreeStyle Libre 2 (Gen1)" else "FreeStyle Libre 2+ (Gen2)"
        val lifetimeDays = prefs.getInt(KEY_SENSOR_LIFETIME_DAYS, if (gen == 1) 14 else 15)
        val patchInfo = prefs.getString(KEY_SENSOR_PATCH_INFO, "") ?: ""
        val unlockCode = prefs.getLong(KEY_SENSOR_UNLOCK_CODE, 42L)
        val unlockCount = prefs.getInt(KEY_SENSOR_UNLOCK_COUNT, 0)
        val calibration = prefs.getString(KEY_SENSOR_CALIBRATION, "") ?: ""
        return SensorConfig(
            uidHex = uid,
            address = address,
            provisioningHex = provisioning,
            rootSlot = root,
            onboardedAt = onboarded,
            securityGeneration = gen,
            modelName = model,
            lifetimeDays = lifetimeDays,
            patchInfoHex = patchInfo,
            unlockCode = unlockCode,
            unlockCount = unlockCount,
            calibrationSerialized = calibration
        )
    }

    fun clearSensor() {
        prefs.edit()
            .remove(KEY_SENSOR_UID)
            .remove(KEY_SENSOR_ADDRESS)
            .remove(KEY_SENSOR_PROVISIONING)
            .remove(KEY_SENSOR_ROOT)
            .remove(KEY_SENSOR_ONBOARDED)
            .remove(KEY_SENSOR_START)
            .remove(KEY_SENSOR_GEN)
            .remove(KEY_SENSOR_MODEL)
            .remove(KEY_SENSOR_LIFETIME_DAYS)
            .remove(KEY_SENSOR_PATCH_INFO)
            .remove(KEY_SENSOR_UNLOCK_CODE)
            .remove(KEY_SENSOR_UNLOCK_COUNT)
            .remove(KEY_SENSOR_CALIBRATION)
            .apply()
    }

    companion object {
        private const val PREFS = "libresensor"
        private const val KEY_ENDPOINT = "endpoint"
        private const val KEY_TOKEN = "token"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_SENSOR_UID = "sensor_uid"
        private const val KEY_SENSOR_ADDRESS = "sensor_address"
        private const val KEY_SENSOR_PROVISIONING = "sensor_provisioning"
        private const val KEY_SENSOR_ROOT = "sensor_root"
        private const val KEY_SENSOR_ONBOARDED = "sensor_onboarded"
        private const val KEY_SENSOR_START = "sensor_start"
        private const val KEY_SENSOR_GEN = "sensor_gen"
        private const val KEY_SENSOR_MODEL = "sensor_model"
        private const val KEY_SENSOR_LIFETIME_DAYS = "sensor_lifetime_days"
        private const val KEY_SENSOR_PATCH_INFO = "sensor_patch_info"
        private const val KEY_SENSOR_UNLOCK_CODE = "sensor_unlock_code"
        private const val KEY_SENSOR_UNLOCK_COUNT = "sensor_unlock_count"
        private const val KEY_SENSOR_CALIBRATION = "sensor_calibration"
        private const val KEY_UNIT = "glucose_unit"
        private const val KEY_TARGET_LOW = "target_low_mgdl"
        private const val KEY_TARGET_HIGH = "target_high_mgdl"
    }
}
