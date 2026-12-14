package com.libresensor.app

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class UiState(
    val monitoring: Boolean = false,
    val status: String = "Idle",
    val sensorSerial: String? = null,
    val sensorAddress: String? = null,
    val sensorModel: String? = null,
    val sensorLifetimeDays: Int = 15,
    val sensorGeneration: Int = 2,
    val hasFactoryCalibration: Boolean = false,
    val lastReadingMgdl: Int? = null,
    val lastReadingAt: Long? = null,
    val lastTrendArrow: Int? = null,
    val lastTrendRate: Double? = null,
    val lastReadingQuality: String? = null,
    val wearMinutes: Int? = null,
    val sensorStartEpoch: Long? = null,
    val lastUploadAt: Long? = null,
    val queueDepth: Int = 0,
    val dataVersion: Long = 0L,
    val logs: List<String> = emptyList(),
    val error: String? = null
)

object AppState {

    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun setMonitoring(monitoring: Boolean, status: String = if (monitoring) "Starting…" else "Stopped") {
        _state.update { it.copy(monitoring = monitoring, status = status, error = null) }
    }

    fun setStatus(status: String) {
        _state.update { it.copy(status = status, error = null) }
    }

    fun setError(error: String?) {
        _state.update { it.copy(error = error, status = error ?: it.status) }
    }

    fun setSensor(
        serial: String?,
        address: String?,
        model: String? = null,
        lifetimeDays: Int? = null,
        generation: Int? = null,
        hasFactoryCalibration: Boolean? = null
    ) {
        _state.update {
            it.copy(
                sensorSerial = serial,
                sensorAddress = address,
                sensorModel = model ?: it.sensorModel,
                sensorLifetimeDays = lifetimeDays ?: it.sensorLifetimeDays,
                sensorGeneration = generation ?: it.sensorGeneration,
                hasFactoryCalibration = hasFactoryCalibration ?: it.hasFactoryCalibration
            )
        }
    }

    fun setReading(
        mgdl: Int?,
        at: Long?,
        trendArrow: Int? = null,
        trendRate: Double? = null,
        quality: String? = null,
        wearMinutes: Int? = null,
        sensorStartEpoch: Long? = null
    ) {
        _state.update {
            it.copy(
                lastReadingMgdl = mgdl,
                lastReadingAt = at,
                lastTrendArrow = trendArrow ?: it.lastTrendArrow,
                lastTrendRate = trendRate ?: it.lastTrendRate,
                lastReadingQuality = quality ?: it.lastReadingQuality,
                wearMinutes = wearMinutes ?: it.wearMinutes,
                sensorStartEpoch = sensorStartEpoch ?: it.sensorStartEpoch
            )
        }
    }

    fun setWearInfo(wearMinutes: Int?, sensorStartEpoch: Long?) {
        _state.update {
            it.copy(
                wearMinutes = wearMinutes ?: it.wearMinutes,
                sensorStartEpoch = sensorStartEpoch ?: it.sensorStartEpoch
            )
        }
    }

    fun bumpDataVersion() {
        _state.update { it.copy(dataVersion = it.dataVersion + 1L) }
    }

    fun setUploaded(at: Long?) {
        _state.update { it.copy(lastUploadAt = at) }
    }

    fun setQueueDepth(depth: Int) {
        _state.update { it.copy(queueDepth = depth) }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun log(message: String) {
        try {
            Log.d("LibreSensor", message)
        } catch (_: Throwable) {
        }
        val line = "${LocalTime.now().format(timeFormat)}  $message"
        _state.update {
            val logs = (it.logs + line).takeLast(80)
            it.copy(logs = logs)
        }
    }
}
