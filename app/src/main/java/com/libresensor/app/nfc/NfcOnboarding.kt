package com.libresensor.app.nfc

import android.content.Context
import android.content.Intent
import android.nfc.Tag
import androidx.core.content.ContextCompat
import com.libresensor.app.AppState
import com.libresensor.app.data.Settings
import com.libresensor.app.service.SensorService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Application-scoped NFC onboarding so that an activity recreation caused by
 * the NFC chooser does not cancel or duplicate the exchange.
 */
object NfcOnboarding {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var running = false

    fun start(
        context: Context,
        tag: Tag,
        onComplete: (Gen2Nfc.OnboardResult?) -> Unit
    ): Boolean {
        if (running) {
            AppState.log("NFC: onboarding already in progress")
            return false
        }
        val appContext = context.applicationContext
        running = true
        AppState.setStatus("Reading sensor…")
        AppState.log("NFC: onboarding start")

        scope.launch {
            val result = try {
                Gen2Nfc.onboard(tag) { message -> AppState.log(message) }
            } finally {
                running = false
            }

            if (result != null) {
                Settings(appContext).saveSensor(result.config)
                AppState.setSensor(
                    serial = result.config.uidHex,
                    address = result.config.address,
                    model = result.config.modelName,
                    lifetimeDays = result.config.lifetimeDays,
                    generation = result.config.securityGeneration,
                    hasFactoryCalibration = result.config.calibration != null
                )
                AppState.setStatus("Sensor ready")
                AppState.log(
                    "Sensor saved: ${result.config.modelName} ${result.config.uidHex} (${result.config.address})" +
                            if (result.activated) " [activated]" else " [already active / unconfirmed]"
                )
                if (AppState.state.value.monitoring) {
                    ContextCompat.startForegroundService(
                        appContext,
                        Intent(appContext, SensorService::class.java)
                            .setAction(SensorService.ACTION_START)
                    )
                }
            } else {
                AppState.setError("NFC onboarding failed")
            }

            withContext(Dispatchers.Main) {
                onComplete(result)
            }
        }
        return true
    }
}
