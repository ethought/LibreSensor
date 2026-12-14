package com.libresensor.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.libresensor.app.analytics.GlucoseAnalytics
import com.libresensor.app.analytics.GlucoseSummary
import com.libresensor.app.analytics.GlucoseUnit
import com.libresensor.app.analytics.GlucoseUnits
import com.libresensor.app.analytics.TargetRange
import com.libresensor.app.data.ReadingStore
import com.libresensor.app.data.Settings
import com.libresensor.app.databinding.ActivityMainBinding
import com.libresensor.app.nfc.NfcOnboarding
import com.libresensor.app.protocol.Reading
import com.libresensor.app.service.SensorService
import com.libresensor.app.upload.UploadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), NfcAdapter.ReaderCallback {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: Settings
    private var nfcAdapter: NfcAdapter? = null

    @Volatile
    private var lastScanCompletedAt = 0L
    private var pendingStart = false

    private var monitorWindowMs: Long = 3L * HOUR_MS
    private var insightsWindowMs: Long = 14L * DAY_MS
    private var lastLoadedDataVersion: Long = -1L

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val shortTimeFormat = SimpleDateFormat("HH:mm", Locale.US)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val required = mutableSetOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            required.add(Manifest.permission.BLUETOOTH_SCAN)
            required.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R) {
            required.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val granted = required.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        AppState.log(if (granted) "Permissions granted" else "Permissions denied")
        if (pendingStart) {
            pendingStart = false
            if (granted) {
                startMonitoringService()
            } else {
                AppState.setError("Bluetooth permission is required")
                Toast.makeText(this, "Bluetooth permission is required", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settings = Settings(this)
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)

        binding.etEndpoint.setText(settings.endpoint)
        binding.etToken.setText(settings.token)
        binding.etDeviceId.setText(settings.deviceId)

        settings.sensorConfig()?.let { config ->
            AppState.setSensor(
                serial = config.uidHex,
                address = config.address,
                model = config.modelName,
                lifetimeDays = config.lifetimeDays,
                generation = config.securityGeneration,
                hasFactoryCalibration = config.calibration != null
            )
        }
        if (settings.sensorStartEpoch > 0L) {
            AppState.setWearInfo(null, settings.sensorStartEpoch)
        }

        AppState.log("App started (action=${intent?.action ?: "none"})")

        setupNavigation()
        setupChips()
        setupButtons()

        UploadScheduler.schedulePeriodic(this)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppState.state.collect { state ->
                    render(state)
                    if (state.dataVersion != lastLoadedDataVersion) {
                        lastLoadedDataVersion = state.dataVersion
                        refreshAnalyticsFromDb()
                    }
                }
            }
        }

        // Keep "updated X ago" freshness label ticking smoothly every 15s while visible.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    updateReadingAgeLabel(AppState.state.value)
                    delay(15_000L)
                }
            }
        }

        hydrateFromDatabase()
        handleIntent(intent)
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.scrollMonitor.visibility = if (item.itemId == R.id.nav_monitor) View.VISIBLE else View.GONE
            binding.scrollInsights.visibility = if (item.itemId == R.id.nav_insights) View.VISIBLE else View.GONE
            binding.scrollSensor.visibility = if (item.itemId == R.id.nav_sensor) View.VISIBLE else View.GONE
            true
        }
    }

    private fun setupChips() {
        binding.chipGroupMonitorRange.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            monitorWindowMs = when (id) {
                R.id.chip3h -> 3L * HOUR_MS
                R.id.chip6h -> 6L * HOUR_MS
                R.id.chip12h -> 12L * HOUR_MS
                R.id.chip24h -> 24L * HOUR_MS
                R.id.chip7d -> 7L * DAY_MS
                else -> 3L * HOUR_MS
            }
            refreshAnalyticsFromDb()
        }

        binding.chipGroupInsightsRange.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            insightsWindowMs = when (id) {
                R.id.chipIns24h -> 24L * HOUR_MS
                R.id.chipIns7d -> 7L * DAY_MS
                R.id.chipIns14d -> 14L * DAY_MS
                R.id.chipIns30d -> 30L * DAY_MS
                R.id.chipIns90d -> 90L * DAY_MS
                else -> 14L * DAY_MS
            }
            refreshAnalyticsFromDb()
        }

        // Initialize units & target range chips from saved settings
        if (settings.glucoseUnit == GlucoseUnit.MMOL) {
            binding.chipUnitMmol.isChecked = true
        } else {
            binding.chipUnitMgdl.isChecked = true
        }
        if (settings.targetHighMgdl <= 145) {
            binding.chipRangeTight.isChecked = true
        } else {
            binding.chipRangeStandard.isChecked = true
        }
        updateTargetRangeChipLabels()

        binding.chipGroupUnits.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            settings.glucoseUnit = if (id == R.id.chipUnitMgdl) GlucoseUnit.MGDL else GlucoseUnit.MMOL
            updateTargetRangeChipLabels()
            render(AppState.state.value)
            refreshAnalyticsFromDb()
        }

        binding.chipGroupTargets.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            if (id == R.id.chipRangeTight) {
                settings.targetLowMgdl = 70
                settings.targetHighMgdl = 140
            } else {
                settings.targetLowMgdl = 70
                settings.targetHighMgdl = 180
            }
            render(AppState.state.value)
            refreshAnalyticsFromDb()
        }
    }

    private fun updateTargetRangeChipLabels() {
        val unit = settings.glucoseUnit
        if (unit == GlucoseUnit.MMOL) {
            binding.chipRangeStandard.text = "Standard (3.9–10.0)"
            binding.chipRangeTight.text = "Tight (3.9–7.8)"
        } else {
            binding.chipRangeStandard.text = "Standard (70–180)"
            binding.chipRangeTight.text = "Tight (70–140)"
        }
    }

    private fun setupButtons() {
        binding.btnSave.setOnClickListener { saveSettings(showToast = true) }
        binding.btnScan.setOnClickListener { startNfcScan() }
        binding.btnQuickScan.setOnClickListener { startNfcScan() }
        binding.btnStart.setOnClickListener { requestPermissionsAndStart() }
        binding.btnStop.setOnClickListener { stopMonitoringService() }
        binding.btnTest.setOnClickListener { sendTestReading() }
        binding.btnClearLogs.setOnClickListener { AppState.clearLogs() }

        binding.btnMonitorToggle.setOnClickListener {
            if (AppState.state.value.monitoring) {
                stopMonitoringService()
            } else {
                requestPermissionsAndStart()
            }
        }
    }

    private fun hydrateFromDatabase() {
        lifecycleScope.launch(Dispatchers.IO) {
            val store = ReadingStore(this@MainActivity)
            val depth = store.pendingCount()
            val latest = store.latestReading(includeWarmup = true)
            val wear = store.latestWearMinutes()
            store.close()

            AppState.setQueueDepth(depth)
            if (latest != null) {
                AppState.setReading(
                    mgdl = latest.mgdl,
                    at = latest.measuredAt,
                    trendArrow = latest.trendArrow,
                    trendRate = latest.trendRate,
                    quality = latest.quality,
                    wearMinutes = wear ?: latest.wearMinutes,
                    sensorStartEpoch = latest.sensorStartEpoch.takeIf { it > 0L }
                )
            } else if (wear != null) {
                AppState.setWearInfo(wear, settings.sensorStartEpoch.takeIf { it > 0L })
            }
            AppState.bumpDataVersion()
        }
    }

    private fun refreshAnalyticsFromDb() {
        val monWindow = monitorWindowMs
        val insWindow = insightsWindowMs
        val unit = settings.glucoseUnit
        val range = settings.targetRange()

        lifecycleScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val store = ReadingStore(this@MainActivity)
            val monitorOk = store.readingsSince(now - monWindow, includeWarmup = false)
            val monitorReadings: List<Reading>
            val isWarmupPreview: Boolean
            if (monitorOk.isNotEmpty()) {
                monitorReadings = monitorOk
                isWarmupPreview = false
            } else {
                val withWarmup = store.readingsSince(now - monWindow, includeWarmup = true)
                monitorReadings = withWarmup
                isWarmupPreview = withWarmup.isNotEmpty()
            }

            val monitorSummary = GlucoseAnalytics.compute(monitorOk, monWindow, range)
            val quickA1cReadings = store.readingsSince(now - 14L * DAY_MS, includeWarmup = false)
            val quickA1cSummary = GlucoseAnalytics.compute(quickA1cReadings, 14L * DAY_MS, range)

            val insightsReadings = store.readingsSince(now - insWindow, includeWarmup = false)
            val insightsSummary = GlucoseAnalytics.compute(insightsReadings, insWindow, range)
            store.close()

            withContext(Dispatchers.Main) {
                renderMonitorAnalytics(
                    readings = monitorReadings,
                    windowMs = monWindow,
                    isWarmupPreview = isWarmupPreview,
                    windowSummary = monitorSummary,
                    quickA1cSummary = quickA1cSummary,
                    unit = unit,
                    range = range
                )
                renderInsights(insightsSummary, insWindow, unit, range)
            }
        }
    }

    private fun renderMonitorAnalytics(
        readings: List<Reading>,
        windowMs: Long,
        isWarmupPreview: Boolean,
        windowSummary: GlucoseSummary?,
        quickA1cSummary: GlucoseSummary?,
        unit: GlucoseUnit,
        range: TargetRange
    ) {
        val rangeText = "Target ${GlucoseUnits.formatValue(range.lowMgdl, unit)}–${GlucoseUnits.formatValue(range.highMgdl, unit)} ${GlucoseUnits.unitLabel(unit)}"
        binding.tvChartRangeLabel.text = rangeText
        binding.glucoseChart.setData(readings, windowMs, unit, range, isWarmupPreview)

        if (windowSummary != null) {
            binding.tvQuickTir.text = String.format(Locale.US, "%.0f%%", windowSummary.tir.inRangePct)
            binding.tvQuickAvg.text = GlucoseUnits.formatValue(windowSummary.meanMgdl, unit)
            binding.tvQuickAvgSub.text = GlucoseUnits.unitLabel(unit)
        } else {
            binding.tvQuickTir.text = "—"
            binding.tvQuickAvg.text = "—"
            binding.tvQuickAvgSub.text = GlucoseUnits.unitLabel(unit)
        }

        if (quickA1cSummary != null) {
            binding.tvQuickA1c.text = String.format(Locale.US, "%.1f%%", quickA1cSummary.gmiPct)
            binding.tvQuickA1cSub.text = String.format(Locale.US, "%.0f mmol/mol", quickA1cSummary.gmiMmolMol)
        } else {
            binding.tvQuickA1c.text = "—"
            binding.tvQuickA1cSub.text = "GMI (14d)"
        }
    }

    private fun renderInsights(
        summary: GlucoseSummary?,
        windowMs: Long,
        unit: GlucoseUnit,
        range: TargetRange
    ) {
        val uLabel = GlucoseUnits.unitLabel(unit)
        val vLow = GlucoseUnits.formatValue(range.veryLowMgdl, unit)
        val low = GlucoseUnits.formatValue(range.lowMgdl, unit)
        val high = GlucoseUnits.formatValue(range.highMgdl, unit)
        val vHigh = GlucoseUnits.formatValue(range.veryHighMgdl, unit)

        binding.tvTirVeryHighLabel.text = "Very High (>$vHigh $uLabel)"
        binding.tvTirHighLabel.text = "High ($high–$vHigh $uLabel)"
        binding.tvTirInRangeLabel.text = "In Range ($low–$high $uLabel)"
        binding.tvTirLowLabel.text = "Low ($vLow–$low $uLabel)"
        binding.tvTirVeryLowLabel.text = "Very Low (<$vLow $uLabel)"

        if (summary == null) {
            binding.tvInsightsConfidence.text = "Collecting data"
            binding.tvGmiPct.text = "—"
            binding.tvGmiMmol.text = "— mmol/mol"
            binding.tvEa1cPct.text = "—"
            binding.tvEa1cMmol.text = "— mmol/mol"
            binding.tvA1cFootnote.text =
                "GMI (Bergenstal) & eA1c (ADAG) begin after the 60-minute sensor warm-up. Best accuracy with ≥14 days of data."

            binding.tirBar.setTimeInRange(null)
            binding.tvTirVeryHighPct.text = "—"
            binding.tvTirHighPct.text = "—"
            binding.tvTirInRangePct.text = "—"
            binding.tvTirLowPct.text = "—"
            binding.tvTirVeryLowPct.text = "—"

            binding.agpChart.setData(emptyList(), unit, range)

            binding.tvStatMean.text = "—"
            binding.tvStatSd.text = "—"
            binding.tvStatCv.text = "—"
            binding.tvStatMin.text = "—"
            binding.tvStatMax.text = "—"
            binding.tvStatWear.text = "—"
            return
        }

        val spanLabel = if (summary.spanDays < 1.0) {
            val hrs = (summary.spanDays * 24.0).coerceAtLeast(0.1)
            String.format(Locale.US, "%.1fh", hrs)
        } else {
            String.format(Locale.US, "%.1fd", summary.spanDays)
        }
        val confidenceTag = if (summary.spanDays >= 14.0) "High confidence" else "Preliminary"
        binding.tvInsightsConfidence.text = "$confidenceTag • ${summary.readingCount} pts ($spanLabel)"

        binding.tvGmiPct.text = String.format(Locale.US, "%.1f%%", summary.gmiPct)
        binding.tvGmiMmol.text = String.format(Locale.US, "%.0f mmol/mol", summary.gmiMmolMol)
        binding.tvEa1cPct.text = String.format(Locale.US, "%.1f%%", summary.estimatedA1cPct)
        binding.tvEa1cMmol.text = String.format(Locale.US, "%.0f mmol/mol", summary.estimatedA1cMmolMol)

        binding.tvA1cFootnote.text = if (summary.spanDays < 14.0) {
            "Preliminary estimate over $spanLabel (mean ${GlucoseUnits.formatValue(summary.meanMgdl, unit)} $uLabel). Accuracy improves after 14+ days of continuous wear."
        } else {
            "Calculated from ${summary.readingCount} readings over $spanLabel (mean ${GlucoseUnits.formatValue(summary.meanMgdl, unit)} $uLabel)."
        }

        binding.tirBar.setTimeInRange(summary.tir)
        binding.tvTirVeryHighPct.text = String.format(Locale.US, "%.1f%%", summary.tir.veryHighPct)
        binding.tvTirHighPct.text = String.format(Locale.US, "%.1f%%", summary.tir.highPct)
        binding.tvTirInRangePct.text = String.format(Locale.US, "%.1f%%", summary.tir.inRangePct)
        binding.tvTirLowPct.text = String.format(Locale.US, "%.1f%%", summary.tir.lowPct)
        binding.tvTirVeryLowPct.text = String.format(Locale.US, "%.1f%%", summary.tir.veryLowPct)

        binding.agpChart.setData(summary.agpBuckets, unit, range)

        binding.tvStatMean.text = "${GlucoseUnits.formatValue(summary.meanMgdl, unit)} $uLabel"
        binding.tvStatSd.text = "${GlucoseUnits.formatValue(summary.sdMgdl, unit)} $uLabel"
        binding.tvStatCv.text = String.format(Locale.US, "%.1f%%", summary.cvPct)
        val cvColor = if (summary.cvPct <= 36.0) R.color.zone_in_range else R.color.zone_high
        binding.tvStatCv.setTextColor(ContextCompat.getColor(this, cvColor))
        binding.tvStatMin.text = "${GlucoseUnits.formatValue(summary.minMgdl, unit)} $uLabel"
        binding.tvStatMax.text = "${GlucoseUnits.formatValue(summary.maxMgdl, unit)} $uLabel"
        binding.tvStatWear.text = String.format(Locale.US, "%.0f%%", summary.activeWearPct)
    }

    private fun render(state: UiState) {
        val unit = settings.glucoseUnit
        val range = settings.targetRange()

        // Top header status pill
        val statusText = state.error ?: state.status
        binding.tvHeaderStatus.text = statusText
        val dotColor = when {
            state.error != null -> R.color.zone_very_low
            state.wearMinutes != null && state.wearMinutes in 1..59 -> R.color.zone_warmup
            state.monitoring -> R.color.zone_in_range
            else -> R.color.text_muted
        }
        binding.vStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))

        // Hero live glucose card
        binding.tvHeroUnit.text = GlucoseUnits.unitLabel(unit)
        val wear = state.wearMinutes
        val isWarmup = wear != null && wear in 1..59

        if (isWarmup && wear != null) {
            binding.llWarmupSection.visibility = View.VISIBLE
            binding.progressWarmup.progress = wear.coerceIn(0, 60)
            binding.tvWarmupTitle.text = "Warming up • $wear / 60 min"
            val remainingMin = (60 - wear).coerceAtLeast(1)
            val readyAtMs = System.currentTimeMillis() + remainingMin * 60_000L
            binding.tvWarmupEta.text = "Live glucose ready around ${shortTimeFormat.format(Date(readyAtMs))} ($remainingMin min left)"
        } else {
            binding.llWarmupSection.visibility = View.GONE
        }

        val mgdl = state.lastReadingMgdl
        if (mgdl != null && mgdl > 0) {
            binding.tvHeroGlucose.text = GlucoseUnits.formatValue(mgdl, unit)
            val arrow = state.lastTrendArrow ?: 3
            val rate = state.lastTrendRate ?: 0.0
            binding.tvHeroTrendArrow.text = GlucoseUnits.trendArrowSymbol(arrow)
            binding.tvHeroTrendRate.text = if (isWarmup) {
                "Warm-up preview"
            } else {
                "${GlucoseUnits.trendDescription(arrow)} • ${GlucoseUnits.formatRate(rate, unit)}"
            }

            val (zoneText, zoneColorRes) = when {
                isWarmup -> "WARMING UP (PREVIEW)" to R.color.zone_warmup
                mgdl < range.veryLowMgdl -> "VERY LOW" to R.color.zone_very_low
                mgdl < range.lowMgdl -> "LOW" to R.color.zone_low
                mgdl <= range.highMgdl -> "IN RANGE" to R.color.zone_in_range
                mgdl <= range.veryHighMgdl -> "HIGH" to R.color.zone_high
                else -> "VERY HIGH" to R.color.zone_very_high
            }
            val zoneColor = ContextCompat.getColor(this, zoneColorRes)
            binding.tvGlucoseZoneBadge.text = zoneText
            binding.tvGlucoseZoneBadge.setTextColor(zoneColor)
            binding.tvHeroTrendArrow.setTextColor(zoneColor)
            binding.tvHeroGlucose.setTextColor(
                ContextCompat.getColor(this, if (isWarmup) R.color.text_secondary else R.color.text_primary)
            )
        } else {
            binding.tvHeroGlucose.text = "—"
            binding.tvHeroTrendArrow.text = "→"
            binding.tvHeroTrendRate.text = if (state.monitoring) "Listening via BLE…" else "Start monitoring"
            binding.tvGlucoseZoneBadge.text = if (isWarmup) "WARMING UP" else "WAITING FOR SIGNAL"
            binding.tvGlucoseZoneBadge.setTextColor(ContextCompat.getColor(this, R.color.zone_warmup))
            binding.tvHeroTrendArrow.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        }

        updateReadingAgeLabel(state)

        // Sensor identity & wear countdown (14d Libre 2 or 15d Libre 2+)
        val modelTitle = state.sensorModel ?: "FreeStyle Libre 2 / 2+"
        binding.tvSensorModel.text = modelTitle
        if (state.sensorSerial != null) {
            val calNote = if (state.sensorGeneration == 1) {
                if (state.hasFactoryCalibration) "\nCal: FRAM factory calibration" else "\nCal: fallback raw scaling"
            } else {
                ""
            }
            binding.tvSensor.text = "UID: ${state.sensorSerial}\nBLE: ${state.sensorAddress ?: "—"}$calNote"
        } else {
            binding.tvSensor.text = "No sensor onboarded"
        }

        val lifetimeDays = state.sensorLifetimeDays.coerceIn(1, 30)
        val totalLifetimeMin = lifetimeDays * 24 * 60
        binding.progressSensorLife.max = totalLifetimeMin
        if (wear != null && wear > 0) {
            val clamped = wear.coerceIn(0, totalLifetimeMin)
            val remMin = (totalLifetimeMin - clamped).coerceAtLeast(0)
            val remDays = remMin / (24 * 60)
            val remHours = (remMin % (24 * 60)) / 60
            val dayNum = (clamped / (24 * 60)) + 1
            val shortModel = modelTitle.removePrefix("FreeStyle ")
            val summary = "$shortModel • Day $dayNum of $lifetimeDays • ${remDays}d ${remHours}h remaining"
            binding.tvSensorLifeSummary.text = summary
            binding.tvSensorAgeDetail.text = summary
            binding.progressSensorLife.progress = clamped
        } else if (state.sensorSerial != null) {
            val summary = "${modelTitle.removePrefix("FreeStyle ")} (${state.sensorSerial}) onboarded"
            binding.tvSensorLifeSummary.text = summary
            binding.tvSensorAgeDetail.text = "Waiting for first BLE frame for wear time"
            binding.progressSensorLife.progress = 0
        } else {
            binding.tvSensorLifeSummary.text = "Tap Scan NFC to activate & link your Libre 2 / 2+ sensor"
            binding.tvSensorAgeDetail.text = "Sensor lifetime: —"
            binding.progressSensorLife.progress = 0
        }

        // Monitoring buttons
        binding.btnStart.isEnabled = !state.monitoring
        binding.btnStop.isEnabled = state.monitoring
        binding.btnMonitorToggle.text = if (state.monitoring) getString(R.string.stop) else getString(R.string.start)

        // Upload metadata & logs
        val lastUp = state.lastUploadAt?.let { timeFormat.format(Date(it)) } ?: "—"
        binding.tvUploadMeta.text = "${state.queueDepth} queued locally • Last upload: $lastUp"
        binding.tvLogs.text = if (state.logs.isEmpty()) {
            "No log entries yet."
        } else {
            state.logs.asReversed().joinToString("\n")
        }
    }

    private fun updateReadingAgeLabel(state: UiState) {
        val at = state.lastReadingAt
        if (at == null) {
            binding.tvReadingAge.text = "—"
            return
        }
        val diffSec = ((System.currentTimeMillis() - at) / 1000L).coerceAtLeast(0L)
        binding.tvReadingAge.text = when {
            diffSec < 45 -> "Just now"
            diffSec < 3600 -> "${diffSec / 60}m ago"
            else -> shortTimeFormat.format(Date(at))
        }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == NfcAdapter.ACTION_TECH_DISCOVERED ||
            intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED
        ) {
            val tag = IntentCompat.getParcelableExtra(intent, NfcAdapter.EXTRA_TAG, Tag::class.java)
            if (tag != null) {
                handleTag(tag)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AppState.log("New intent: ${intent.action ?: "none"}")
        handleIntent(intent)
    }

    private fun saveSettings(showToast: Boolean): Boolean {
        val endpoint = binding.etEndpoint.text.toString().trim()
        if (endpoint.isNotBlank() &&
            !endpoint.startsWith("http://") &&
            !endpoint.startsWith("https://")
        ) {
            AppState.log("Endpoint must start with http:// or https://")
            if (showToast) {
                Toast.makeText(this, "Endpoint must start with http:// or https://", Toast.LENGTH_SHORT).show()
            }
            return false
        }

        settings.saveSettings(
            endpoint,
            binding.etToken.text.toString(),
            binding.etDeviceId.text.toString()
        )
        binding.etDeviceId.setText(settings.deviceId)
        if (endpoint.isBlank()) {
            AppState.log("No endpoint configured; readings stay stored locally")
            if (showToast) {
                Toast.makeText(this, "Saved — readings stored locally", Toast.LENGTH_SHORT).show()
            }
        } else {
            AppState.log("API settings saved")
            if (showToast) Toast.makeText(this, "API settings saved", Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun startNfcScan() {
        val adapter = nfcAdapter
        if (adapter == null) {
            Toast.makeText(this, "NFC is not available on this device", Toast.LENGTH_SHORT).show()
            return
        }
        if (!adapter.isEnabled) {
            Toast.makeText(this, "Enable NFC in Android settings", Toast.LENGTH_SHORT).show()
            try {
                startActivity(Intent(AndroidSettings.ACTION_NFC_SETTINGS))
            } catch (_: Exception) {
            }
            return
        }
        lastScanCompletedAt = 0L
        AppState.setStatus("Ready for NFC scan")
        AppState.log(getString(R.string.nfc_prompt))
        Toast.makeText(this, getString(R.string.nfc_prompt), Toast.LENGTH_SHORT).show()
        enableReaderMode()
    }

    private fun enableReaderMode() {
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) return
        val flags = NfcAdapter.FLAG_READER_NFC_V or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
        try {
            adapter.enableReaderMode(this, this, flags, null)
        } catch (e: Exception) {
            AppState.log("NFC reader mode error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun disableReaderMode() {
        try {
            nfcAdapter?.disableReaderMode(this)
        } catch (_: Exception) {
        }
    }

    override fun onTagDiscovered(tag: Tag) {
        val now = System.currentTimeMillis()
        if (now - lastScanCompletedAt < 3_000L) return
        runOnUiThread { handleTag(tag) }
    }

    private fun handleTag(tag: Tag) {
        NfcOnboarding.start(this, tag) { result ->
            lastScanCompletedAt = System.currentTimeMillis()
            if (!isFinishing && !isDestroyed) {
                val toastText = if (result == null) {
                    "NFC onboarding failed"
                } else if (result.activated) {
                    "Sensor activated and ready"
                } else {
                    "Sensor ready"
                }
                Toast.makeText(
                    applicationContext,
                    toastText,
                    if (result == null) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun requestPermissionsAndStart() {
        if (!saveSettings(showToast = false)) {
            Toast.makeText(this, "Fix API endpoint URL first", Toast.LENGTH_SHORT).show()
            return
        }
        if (settings.sensorConfig() == null) {
            Toast.makeText(this, "Scan the sensor with NFC first", Toast.LENGTH_SHORT).show()
            return
        }

        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            pendingStart = true
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            startMonitoringService()
        }
    }

    private fun startMonitoringService() {
        if (settings.sensorConfig() == null) {
            Toast.makeText(this, "Scan the sensor with NFC first", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val powerManager = getSystemService(PowerManager::class.java)
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(
                        AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        } catch (_: Exception) {
        }

        ContextCompat.startForegroundService(
            this,
            Intent(this, SensorService::class.java).setAction(SensorService.ACTION_START)
        )
    }

    private fun stopMonitoringService() {
        stopService(Intent(this, SensorService::class.java))
        AppState.setMonitoring(false, "Stopped")
    }

    private fun sendTestReading() {
        if (!saveSettings(showToast = false)) {
            Toast.makeText(this, "Fix API endpoint URL first", Toast.LENGTH_SHORT).show()
            return
        }
        val now = System.currentTimeMillis()
        val serial = settings.sensorConfig()?.uidHex ?: "test"
        val reading = Reading(
            sensorSerial = serial,
            recordId = (now / 1000L).toInt(),
            measuredAt = now,
            mgdl = 100,
            trendRate = 0.0,
            trendArrow = 3,
            quality = "test",
            isHistory = false,
            wearMinutes = 0,
            sensorStartEpoch = now,
            raw = ""
        )

        lifecycleScope.launch(Dispatchers.IO) {
            val store = ReadingStore(this@MainActivity)
            val inserted = store.insert(reading)
            val depth = store.pendingCount()
            store.close()
            withContext(Dispatchers.Main) {
                AppState.setQueueDepth(depth)
                AppState.log(if (inserted) "Test reading queued" else "Test reading already queued")
                if (settings.endpoint.isNotBlank()) {
                    UploadScheduler.enqueue(this@MainActivity)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        enableReaderMode()
        refreshAnalyticsFromDb()
    }

    override fun onPause() {
        super.onPause()
        disableReaderMode()
    }

    companion object {
        private const val HOUR_MS = 3_600_000L
        private const val DAY_MS = 24L * HOUR_MS
    }
}
