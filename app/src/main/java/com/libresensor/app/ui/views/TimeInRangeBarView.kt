package com.libresensor.app.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.libresensor.app.analytics.TimeInRange
import java.util.Locale

/**
 * Horizontal 5-zone Time-in-Range segmented bar matching clinical AGP reports.
 */
class TimeInRangeBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var tir: TimeInRange? = null
    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2294A3B8")
        style = Paint.Style.FILL
    }

    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val clipPath = Path()
    private val rect = RectF()

    fun setTimeInRange(tir: TimeInRange?) {
        this.tir = tir
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = h / 2f
        rect.set(0f, 0f, w, h)
        clipPath.reset()
        clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(rect, bgPaint)

        val data = tir
        if (data != null && data.count > 0) {
            val segments = listOf(
                data.veryLowPct to Color.parseColor("#DC2626"),
                data.lowPct to Color.parseColor("#F87171"),
                data.inRangePct to Color.parseColor("#10B981"),
                data.highPct to Color.parseColor("#F59E0B"),
                data.veryHighPct to Color.parseColor("#EA580C")
            )
            var left = 0f
            val fm = labelPaint.fontMetrics
            val textY = h / 2f - (fm.ascent + fm.descent) / 2f

            for ((pct, color) in segments) {
                if (pct <= 0.05) continue
                val segW = (pct / 100.0 * w).toFloat()
                segPaint.color = color
                canvas.drawRect(left, 0f, left + segW + 0.5f, h, segPaint)
                if (pct >= 13.0) {
                    val txt = String.format(Locale.US, "%.0f%%", pct)
                    canvas.drawText(txt, left + segW / 2f, textY, labelPaint)
                }
                left += segW
            }
        }
        canvas.restore()
    }
}
