package com.libresensor.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.libresensor.app.analytics.GlucoseUnit
import com.libresensor.app.analytics.GlucoseUnits
import com.libresensor.app.analytics.TargetRange
import com.libresensor.app.protocol.Reading
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Interactive high-DPI continuous glucose line chart with target-range band,
 * dynamic zone coloring, gap handling, and touch-scrubbing inspection tooltip.
 */
class GlucoseChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var readings: List<Reading> = emptyList()
    private var windowMillis: Long = 3L * 3600_000L
    private var unit: GlucoseUnit = GlucoseUnits.defaultForLocale()
    private var range: TargetRange = TargetRange()
    private var isWarmupPreview: Boolean = false

    private var selectedIndex: Int? = null
    private val density = resources.displayMetrics.density

    private val padLeft = 44f * density
    private val padRight = 14f * density
    private val padTop = 26f * density
    private val padBottom = 28f * density

    private val timeShortFmt = SimpleDateFormat("HH:mm", Locale.US)
    private val timeDayFmt = SimpleDateFormat("EEE HH:mm", Locale.US)
    private val dayOnlyFmt = SimpleDateFormat("EEE", Locale.US)

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1A94A3B8")
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }

    private val targetBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1810B981")
        style = Paint.Style.FILL
    }

    private val targetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6610B981")
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }

    private val lowLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#77EF4444")
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.6f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val warmupLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9938BDF8")
        strokeWidth = 2.2f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 4f * density), 0f)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 10.5f * density
        textAlign = Paint.Align.RIGHT
    }

    private val xAxisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 10.5f * density
        textAlign = Paint.Align.CENTER
    }

    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88E2E8F0")
        strokeWidth = 1.2f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
    }

    private val tooltipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EE0F172A")
        style = Paint.Style.FILL
    }

    private val tooltipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4438BDF8")
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }

    private val tooltipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * density
        isFakeBoldText = true
    }

    private val emptyTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 13f * density
        textAlign = Paint.Align.CENTER
    }

    private val previewBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC38BDF8")
        textSize = 10.5f * density
        textAlign = Paint.Align.LEFT
    }

    private var lastEndMs: Long = 0L
    private var lastStartMs: Long = 0L
    private var cachedXCoords = FloatArray(0)

    fun setData(
        readings: List<Reading>,
        windowMillis: Long,
        unit: GlucoseUnit,
        range: TargetRange,
        isWarmupPreview: Boolean = false
    ) {
        this.readings = readings.sortedBy { it.measuredAt }
        this.windowMillis = windowMillis
        this.unit = unit
        this.range = range
        this.isWarmupPreview = isWarmupPreview
        this.selectedIndex = null
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (readings.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                updateSelectedForX(event.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                selectedIndex = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateSelectedForX(touchX: Float) {
        if (cachedXCoords.size != readings.size || readings.isEmpty()) return
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (i in cachedXCoords.indices) {
            val d = abs(cachedXCoords[i] - touchX)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        if (selectedIndex != bestIdx) {
            selectedIndex = bestIdx
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= padLeft + padRight || h <= padTop + padBottom) return

        val plotLeft = padLeft
        val plotRight = w - padRight
        val plotTop = padTop
        val plotBottom = h - padBottom
        val plotW = plotRight - plotLeft
        val plotH = plotBottom - plotTop

        val now = System.currentTimeMillis()
        val endMs = max(now, readings.lastOrNull()?.measuredAt ?: now)
        val startMs = endMs - windowMillis
        lastStartMs = startMs
        lastEndMs = endMs

        // Y-axis bounds in mg/dL
        val maxDataMgdl = readings.maxOfOrNull { it.mgdl } ?: 180
        val minDataMgdl = readings.minOfOrNull { it.mgdl } ?: 70
        val minMgdl = min(40f, (minDataMgdl - 15).coerceAtLeast(30).toFloat())
        val rawMax = max(range.highMgdl + 40, maxDataMgdl + 25).toFloat()
        val maxMgdl = if (unit == GlucoseUnit.MMOL) {
            (ceil(GlucoseUnits.mgdlToMmol(rawMax.toDouble()) / 2.0) * 2.0 * GlucoseUnits.MGDL_PER_MMOL).toFloat()
                .coerceAtLeast((12.0 * GlucoseUnits.MGDL_PER_MMOL).toFloat())
        } else {
            (ceil(rawMax / 50.0) * 50.0).toFloat().coerceAtLeast(220f)
        }

        fun yFor(mgdl: Float): Float {
            val clamped = mgdl.coerceIn(minMgdl, maxMgdl)
            val ratio = (clamped - minMgdl) / (maxMgdl - minMgdl)
            return plotBottom - ratio * plotH
        }

        fun xFor(ts: Long): Float {
            val ratio = ((ts - startMs).toDouble() / windowMillis.toDouble()).toFloat().coerceIn(0f, 1f)
            return plotLeft + ratio * plotW
        }

        // Target range shaded band
        val yHigh = yFor(range.highMgdl.toFloat())
        val yLow = yFor(range.lowMgdl.toFloat())
        canvas.drawRect(plotLeft, yHigh, plotRight, yLow, targetBandPaint)

        // Horizontal Y-axis ticks & gridlines
        val yTicksMgdl = buildYTicks(minMgdl, maxMgdl)
        val fm = axisTextPaint.fontMetrics
        val textCenterOffset = -(fm.ascent + fm.descent) / 2f
        for (tick in yTicksMgdl) {
            val y = yFor(tick)
            canvas.drawLine(plotLeft, y, plotRight, y, gridPaint)
            val label = GlucoseUnits.formatValue(tick.toDouble(), unit)
            canvas.drawText(label, plotLeft - 8f * density, y + textCenterOffset, axisTextPaint)
        }

        // Target high & low threshold dashed lines
        canvas.drawLine(plotLeft, yHigh, plotRight, yHigh, targetLinePaint)
        canvas.drawLine(plotLeft, yLow, plotRight, yLow, lowLinePaint)

        // Vertical X-axis ticks
        val tickCount = 4
        for (i in 0..tickCount) {
            val frac = i.toFloat() / tickCount
            val x = plotLeft + frac * plotW
            val ts = startMs + (windowMillis * frac).toLong()
            if (i in 1 until tickCount) {
                canvas.drawLine(x, plotTop, x, plotBottom, gridPaint)
            }
            val label = when {
                i == tickCount -> "Now"
                windowMillis > 24L * 3600_000L -> dayOnlyFmt.format(Date(ts))
                else -> timeShortFmt.format(Date(ts))
            }
            canvas.drawText(label, x, plotBottom + 17f * density, xAxisTextPaint)
        }

        if (readings.isEmpty()) {
            canvas.drawText(
                "Waiting for sensor readings…",
                plotLeft + plotW / 2f,
                plotTop + plotH / 2f,
                emptyTextPaint
            )
            return
        }

        if (isWarmupPreview) {
            canvas.drawText(
                "Warm-up signal preview (not included in A1C/TIR)",
                plotLeft + 4f * density,
                plotTop - 8f * density,
                previewBadgePaint
            )
        }

        // Compute coordinates
        cachedXCoords = FloatArray(readings.size) { i -> xFor(readings[i].measuredAt) }
        val yCoords = FloatArray(readings.size) { i -> yFor(readings[i].mgdl.toFloat()) }

        // Build zone-colored vertical gradient shader for the curve
        val pVeryHigh = ((yFor(range.veryHighMgdl.toFloat()) - plotTop) / plotH).coerceIn(0f, 1f)
        val pHigh = ((yHigh - plotTop) / plotH).coerceIn(0f, 1f)
        val pLow = ((yLow - plotTop) / plotH).coerceIn(0f, 1f)

        val positions = floatArrayOf(
            0f,
            pVeryHigh.coerceAtLeast(0.01f),
            pHigh.coerceAtLeast(pVeryHigh + 0.01f).coerceAtMost(0.96f),
            pLow.coerceAtLeast(pHigh + 0.01f).coerceAtMost(0.98f),
            1f
        )
        linePaint.shader = LinearGradient(
            0f, plotTop, 0f, plotBottom,
            intArrayOf(
                Color.parseColor("#F97316"),
                Color.parseColor("#F59E0B"),
                Color.parseColor("#10B981"),
                Color.parseColor("#10B981"),
                Color.parseColor("#EF4444")
            ),
            positions,
            Shader.TileMode.CLAMP
        )

        fillPaint.shader = LinearGradient(
            0f, plotTop, 0f, plotBottom,
            intArrayOf(
                Color.parseColor(if (isWarmupPreview) "#3338BDF8" else "#3810B981"),
                Color.parseColor("#0010B981")
            ),
            null,
            Shader.TileMode.CLAMP
        )

        // Split readings into contiguous segments across data gaps
        val maxGapMs = if (windowMillis > 24L * 3600_000L) 90L * 60_000L else 20L * 60_000L
        var segStart = 0
        while (segStart < readings.size) {
            var segEnd = segStart
            while (segEnd + 1 < readings.size &&
                readings[segEnd + 1].measuredAt - readings[segEnd].measuredAt <= maxGapMs
            ) {
                segEnd++
            }
            drawSegment(canvas, segStart, segEnd, cachedXCoords, yCoords, plotBottom)
            segStart = segEnd + 1
        }

        // Latest point halo dot
        val lastIdx = readings.lastIndex
        val lastX = cachedXCoords[lastIdx]
        val lastY = yCoords[lastIdx]
        val lastColor = if (isWarmupPreview) {
            Color.parseColor("#38BDF8")
        } else {
            colorForMgdl(readings[lastIdx].mgdl)
        }
        dotHaloPaint.color = (lastColor and 0x00FFFFFF) or 0x44000000
        dotPaint.color = lastColor
        canvas.drawCircle(lastX, lastY, 8f * density, dotHaloPaint)
        canvas.drawCircle(lastX, lastY, 4f * density, dotPaint)

        // Touch scrub crosshair & tooltip
        val sel = selectedIndex
        if (sel != null && sel in readings.indices) {
            val sx = cachedXCoords[sel]
            val sy = yCoords[sel]
            val r = readings[sel]
            canvas.drawLine(sx, plotTop, sx, plotBottom, crosshairPaint)

            val selColor = if (isWarmupPreview) Color.parseColor("#38BDF8") else colorForMgdl(r.mgdl)
            dotHaloPaint.color = (selColor and 0x00FFFFFF) or 0x55000000
            dotPaint.color = selColor
            canvas.drawCircle(sx, sy, 9.5f * density, dotHaloPaint)
            canvas.drawCircle(sx, sy, 4.8f * density, dotPaint)

            val timeText = if (windowMillis > 24L * 3600_000L) {
                timeDayFmt.format(Date(r.measuredAt))
            } else {
                timeShortFmt.format(Date(r.measuredAt))
            }
            val label = "${GlucoseUnits.formatValue(r.mgdl, unit)} ${GlucoseUnits.unitLabel(unit)}  •  $timeText"
            val textW = tooltipTextPaint.measureText(label)
            val padH = 10f * density
            val boxW = textW + padH * 2f
            val boxH = 26f * density
            var boxLeft = sx - boxW / 2f
            boxLeft = boxLeft.coerceIn(plotLeft, plotRight - boxW)
            val boxTop = (plotTop - boxH + 14f * density).coerceAtLeast(2f * density)
            val rect = RectF(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
            canvas.drawRoundRect(rect, 8f * density, 8f * density, tooltipBgPaint)
            canvas.drawRoundRect(rect, 8f * density, 8f * density, tooltipBorderPaint)
            val tfm = tooltipTextPaint.fontMetrics
            val textY = rect.centerY() - (tfm.ascent + tfm.descent) / 2f
            canvas.drawText(label, rect.left + padH, textY, tooltipTextPaint)
        }
    }

    private fun drawSegment(
        canvas: Canvas,
        startIdx: Int,
        endIdx: Int,
        xs: FloatArray,
        ys: FloatArray,
        plotBottom: Float
    ) {
        if (startIdx == endIdx) {
            val c = if (isWarmupPreview) Color.parseColor("#38BDF8") else colorForMgdl(readings[startIdx].mgdl)
            dotPaint.color = c
            canvas.drawCircle(xs[startIdx], ys[startIdx], 3.2f * density, dotPaint)
            return
        }

        val strokePath = Path()
        val fillPath = Path()
        strokePath.moveTo(xs[startIdx], ys[startIdx])
        fillPath.moveTo(xs[startIdx], plotBottom)
        fillPath.lineTo(xs[startIdx], ys[startIdx])

        for (i in startIdx until endIdx) {
            val midX = (xs[i] + xs[i + 1]) / 2f
            val midY = (ys[i] + ys[i + 1]) / 2f
            if (i == startIdx) {
                strokePath.lineTo(midX, midY)
                fillPath.lineTo(midX, midY)
            } else {
                strokePath.quadTo(xs[i], ys[i], midX, midY)
                fillPath.quadTo(xs[i], ys[i], midX, midY)
            }
        }
        strokePath.lineTo(xs[endIdx], ys[endIdx])
        fillPath.lineTo(xs[endIdx], ys[endIdx])
        fillPath.lineTo(xs[endIdx], plotBottom)
        fillPath.close()

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(strokePath, if (isWarmupPreview) warmupLinePaint else linePaint)
    }

    private fun buildYTicks(minMgdl: Float, maxMgdl: Float): List<Float> {
        val ticks = ArrayList<Float>()
        if (unit == GlucoseUnit.MMOL) {
            val stepMmol = if (GlucoseUnits.mgdlToMmol(maxMgdl.toDouble()) > 16.0) 4.0 else 2.0
            var m = 4.0
            while (m * GlucoseUnits.MGDL_PER_MMOL <= maxMgdl + 1f) {
                val mg = (m * GlucoseUnits.MGDL_PER_MMOL).toFloat()
                if (mg >= minMgdl) ticks.add(mg)
                m += stepMmol
            }
        } else {
            val step = if (maxMgdl > 280f) 60 else 50
            var mg = 70
            ticks.add(mg.toFloat())
            mg = 120
            while (mg <= maxMgdl + 1f) {
                ticks.add(mg.toFloat())
                mg += step
            }
        }
        return ticks
    }

    private fun colorForMgdl(mgdl: Int): Int = when {
        mgdl < range.lowMgdl -> Color.parseColor("#EF4444")
        mgdl <= range.highMgdl -> Color.parseColor("#10B981")
        mgdl <= range.veryHighMgdl -> Color.parseColor("#F59E0B")
        else -> Color.parseColor("#F97316")
    }
}
