package com.libresensor.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.libresensor.app.AppState
import com.libresensor.app.MainActivity
import com.libresensor.app.R
import com.libresensor.app.ble.LibreBleClient
import com.libresensor.app.data.ReadingStore
import com.libresensor.app.data.SensorConfig
import com.libresensor.app.data.Settings
import com.libresensor.app.protocol.Reading
import com.libresensor.app.upload.UploadScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class SensorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var settings: Settings
    private lateinit var store: ReadingStore
    private var client: LibreBleClient? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0
    private var monitoring = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        store = ReadingStore(this)
        createNotificationChannel()
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "LibreSensor:SensorService"
        ).apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMonitoring()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START, null -> {
                startForegroundWithNotification()
                startMonitoring()
                return START_STICKY
            }
        }
        return START_STICKY
    }

    private fun startMonitoring() {
        monitoring = true
        reconnectAttempts = 0
        reconnectJob?.cancel()
        client?.close()
        client = null

        val config = settings.sensorConfig()
        if (config == null) {
            AppState.setError("No sensor onboarded. Scan the sensor with NFC first.")
            monitoring = false
            stopSelf()
            return
        }

        AppState.setMonitoring(true, "Connecting…")
        AppState.setSensor(
            serial = config.uidHex,
            address = config.address,
            model = config.modelName,
            lifetimeDays = config.lifetimeDays,
            generation = config.securityGeneration,
            hasFactoryCalibration = config.calibration != null
        )
        AppState.setQueueDepth(store.pendingCount())
        acquireWakeLock()

        val bleClient = LibreBleClient(
            context = this,
            config = config,
            callback = object : LibreBleClient.Callback {
                override fun onStatus(message: String) {
                    AppState.log(message)
                    AppState.setStatus(message)
                    if (message.startsWith("Connected")) {
                        reconnectAttempts = 0
                    }
                    updateNotification(message)
                }

                override fun onReadings(readings: List<Reading>) {
                    handleReadings(readings)
                }

                override fun onDisconnected(reason: String) {
                    AppState.log("Disconnected: $reason")
                    if (monitoring) {
                        scheduleReconnect()
                    }
                }
            },
            nextUnlockCount = { settings.incrementUnlockCount() }
        )
        client = bleClient
        bleClient.connect()
    }

    private fun handleReadings(readings: List<Reading>) {
        var inserted = 0
        var latestLive: Reading? = null
        var latestAny: Reading? = null

        for (reading in readings) {
            if (store.insert(reading)) {
                inserted++
            }
            if (!reading.isHistory && reading.mgdl > 0 && reading.quality in listOf("ok", "warmup")) {
                if (latestAny == null || reading.measuredAt > latestAny.measuredAt) {
                    latestAny = reading
                }
                if (reading.quality == "ok") {
                    if (latestLive == null || reading.measuredAt > latestLive.measuredAt) {
                        latestLive = reading
                    }
                }
            }
        }

        val start = readings.firstOrNull { it.sensorStartEpoch > 0L }?.sensorStartEpoch ?: 0L
        if (settings.sensorStartEpoch <= 0L && start > 0L) {
            settings.sensorStartEpoch = start
        }

        val queue = store.pendingCount()
        AppState.setQueueDepth(queue)

        val wearMinutes = readings.firstOrNull()?.wearMinutes ?: 0
        val unit = settings.glucoseUnit
        if (latestLive != null) {
            AppState.setReading(
                mgdl = latestLive.mgdl,
                at = latestLive.measuredAt,
                trendArrow = latestLive.trendArrow,
                trendRate = latestLive.trendRate,
                quality = latestLive.quality,
                wearMinutes = wearMinutes,
                sensorStartEpoch = start.takeIf { it > 0L }
            )
            val formatted = "${com.libresensor.app.analytics.GlucoseUnits.formatValue(latestLive.mgdl, unit)} " +
                    "${com.libresensor.app.analytics.GlucoseUnits.unitLabel(unit)} " +
                    com.libresensor.app.analytics.GlucoseUnits.trendArrowSymbol(latestLive.trendArrow)
            AppState.setStatus("Streaming • $formatted")
            AppState.log("Glucose $formatted (${com.libresensor.app.analytics.GlucoseUnits.formatRate(latestLive.trendRate, unit)})")
            updateNotification("Glucose $formatted")
        } else if (wearMinutes in 1..59) {
            if (latestAny != null) {
                AppState.setReading(
                    mgdl = latestAny.mgdl,
                    at = latestAny.measuredAt,
                    trendArrow = latestAny.trendArrow,
                    trendRate = latestAny.trendRate,
                    quality = latestAny.quality,
                    wearMinutes = wearMinutes,
                    sensorStartEpoch = start.takeIf { it > 0L }
                )
            } else {
                AppState.setWearInfo(wearMinutes, start.takeIf { it > 0L })
            }
            val status = "Warming up ($wearMinutes/60 min)"
            AppState.setStatus(status)
            AppState.log("$status — ${readings.size} values, $inserted new")
            updateNotification(status)
        } else {
            AppState.setWearInfo(wearMinutes.takeIf { it > 0 }, start.takeIf { it > 0L })
            AppState.log("Frame received: ${readings.size} values, $inserted new")
        }

        if (inserted > 0) {
            AppState.bumpDataVersion()
        }

        reconnectAttempts = 0
        acquireWakeLock()

        if (inserted > 0 && settings.endpoint.isNotBlank()) {
            UploadScheduler.enqueue(this)
        }
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        val delaySeconds = (5L * (1L shl reconnectAttempts.coerceAtMost(4))).coerceAtMost(60L)
        reconnectAttempts++
        AppState.log("Reconnecting in ${delaySeconds}s")
        reconnectJob = scope.launch {
            delay(TimeUnit.SECONDS.toMillis(delaySeconds))
            if (monitoring) {
                client?.connect()
            }
        }
    }

    private fun stopMonitoring() {
        monitoring = false
        reconnectJob?.cancel()
        reconnectJob = null
        client?.close()
        client = null
        AppState.setMonitoring(false, "Stopped")
        releaseWakeLock()
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification("Waiting for sensor data")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        if (!monitoring) return
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: SecurityException) {
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = Intent(this, SensorService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val serial = settings.sensorConfig()?.uidHex ?: "unknown"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.monitoring_notification_title))
            .setContentText(text)
            .setSubText("Sensor $serial")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.stop_action),
                stopPending
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notifications_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notifications_channel_description)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: return
        if (!lock.isHeld) {
            lock.acquire(TimeUnit.MINUTES.toMillis(10))
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        if (lock.isHeld) {
            lock.release()
        }
    }

    override fun onDestroy() {
        stopMonitoring()
        scope.cancel()
        store.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.libresensor.app.action.START"
        const val ACTION_STOP = "com.libresensor.app.action.STOP"
        private const val CHANNEL_ID = "sensor_monitor"
        private const val NOTIFICATION_ID = 1001
    }
}
