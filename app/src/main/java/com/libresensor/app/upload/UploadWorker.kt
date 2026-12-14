package com.libresensor.app.upload

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.libresensor.app.AppState
import com.libresensor.app.data.ReadingStore
import com.libresensor.app.data.Settings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

class UploadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val settings = Settings(context)
        val endpoint = settings.endpoint.trim()

        if (endpoint.isBlank()) {
            AppState.log("Upload skipped: no endpoint configured")
            return Result.success()
        }

        val store = ReadingStore(context)
        try {
            val pending = store.pending(200)
            AppState.setQueueDepth(store.pendingCount())
            if (pending.isEmpty()) {
                return Result.success()
            }

            val sensorConfig = settings.sensorConfig()
            val first = pending.first().reading
            val sensorSerial = sensorConfig?.uidHex ?: first.sensorSerial
            val sensorStart = settings.sensorStartEpoch.takeIf { it > 0L }
                ?: first.sensorStartEpoch
            if (settings.sensorStartEpoch <= 0L && sensorStart > 0L) {
                settings.sensorStartEpoch = sensorStart
            }

            val sensorLifetimeMs = TimeUnit.DAYS.toMillis((sensorConfig?.lifetimeDays ?: 15).toLong())
            val sourceTag = when {
                sensorConfig?.isGen1 == true -> "libre2-gen1-direct"
                sensorConfig?.lifetimeDays == 14 -> "libre2-gen2-direct"
                else -> "libre2plus-direct"
            }

            val payload = JSONObject().apply {
                put("device_id", settings.deviceId)
                put(
                    "sensor",
                    JSONObject().apply {
                        put("serial", sensorSerial)
                        put("started_at", isoTime(sensorStart))
                        put("expires_at", isoTime(sensorStart + sensorLifetimeMs))
                    }
                )
                put(
                    "readings",
                    JSONArray().apply {
                        for (stored in pending) {
                            val reading = stored.reading
                            put(
                                JSONObject().apply {
                                    put("sensor_serial", reading.sensorSerial)
                                    put("record_id", reading.recordId)
                                    put("measured_at", isoTime(reading.measuredAt))
                                    put("mgdl", reading.mgdl)
                                    put("trend_mgdl_per_min", reading.trendRate)
                                    put("trend_arrow", reading.trendArrow)
                                    put("quality", reading.quality)
                                    put("is_history", reading.isHistory)
                                    put("wear_minutes", reading.wearMinutes)
                                    put("source", sourceTag)
                                }
                            )
                        }
                    }
                )
            }

            val mediaType = "application/json; charset=utf-8".toMediaType()
            val requestBuilder = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody(mediaType))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/json")
                .header("User-Agent", "LibreSensorDirect/0.1")
                .header(
                    "Idempotency-Key",
                    "${settings.deviceId}-${pending.first().dbId}-${pending.last().dbId}"
                )

            val token = settings.token.trim()
            if (token.isNotBlank()) {
                requestBuilder.header("Authorization", "Bearer $token")
            }

            val client = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()

            val dbIds = pending.map { it.dbId }
            try {
                client.newCall(requestBuilder.build()).execute().use { response ->
                    val code = response.code
                    val body = response.body?.string()?.take(500).orEmpty()
                    when {
                        response.isSuccessful || code == 409 -> {
                            store.markUploaded(dbIds)
                            AppState.setUploaded(System.currentTimeMillis())
                            AppState.log("Uploaded ${pending.size} readings (HTTP $code)")
                            AppState.setQueueDepth(store.pendingCount())
                            return Result.success()
                        }

                        code == 401 || code == 403 -> {
                            store.markFailed(dbIds, "HTTP $code: $body")
                            AppState.log("Upload auth failed (HTTP $code); will retry")
                            AppState.setQueueDepth(store.pendingCount())
                            return Result.retry()
                        }

                        code == 429 || code >= 500 -> {
                            store.markFailed(dbIds, "HTTP $code: $body")
                            AppState.log("Upload server error (HTTP $code); will retry")
                            AppState.setQueueDepth(store.pendingCount())
                            return Result.retry()
                        }

                        else -> {
                            store.quarantine(dbIds, "HTTP $code: $body")
                            AppState.log("Upload rejected (HTTP $code); quarantined ${pending.size}")
                            AppState.setQueueDepth(store.pendingCount())
                            return Result.success()
                        }
                    }
                }
            } catch (e: IOException) {
                store.markFailed(dbIds, e.message ?: e.javaClass.simpleName)
                AppState.log("Upload network error: ${e.message ?: e.javaClass.simpleName}")
                AppState.setQueueDepth(store.pendingCount())
                return Result.retry()
            } catch (e: IllegalArgumentException) {
                AppState.log("Upload endpoint is invalid: $endpoint")
                return Result.failure()
            }
        } finally {
            store.close()
        }
    }

    private fun isoTime(epochMillis: Long): String {
        return Instant.ofEpochMilli(epochMillis).toString()
    }

    companion object {
        private val SENSOR_LIFETIME_MS = TimeUnit.DAYS.toMillis(15)
    }
}
