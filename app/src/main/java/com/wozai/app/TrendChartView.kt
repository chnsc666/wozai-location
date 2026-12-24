package com.wozai.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 信号趋势折线：五档色带 + 刻度网 + 折线 + 最高/最低虚线 + 当前点。
 * - 横轴按真实时刻定位：最新点永远贴右边界，老点向左推；90 秒以前的不画
 * - 纵轴自适应：以最新值为中心取 ±8 dB（并覆盖窗口内极值），范围限制在指标量程内
 * - 只画真实样本，没有样本时显示「等待信号…」，不编数据
 */
class TrendChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var metric: TrendMetric = TrendMetric.RSRP
        set(value) {
            field = value
            invalidate()
        }

    private val points = ArrayList<TrendPoint>()
    private var nowMs = System.currentTimeMillis()

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    /** 颜色一律取资源：浅色 / 夜间两套值，页面重建时自动跟着换 */
    private fun c(id: Int): Int = ContextCompat.getColor(context, id)

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        color = c(R.color.m3_chart)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    /** 曲线下方的渐变填充，颜色在 drawCurve 里按绘图区高度重新设置 */
    private val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.6f * density
        color = c(R.color.m3_outline_variant)
    }
    private val maxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.7f * density
        color = c(R.color.m3_chart_max)
    }
    private val minPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.7f * density
        color = c(R.color.m3_chart_min)
    }
    private val bandPaint = Paint().apply { style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = c(R.color.m3_chart)
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * scaledDensity
        color = c(R.color.m3_on_surface_variant)
    }
    /** 纵轴数字画在绘图区内部（左边只剩 5dp），比横轴标签略深以便压在浅色带上仍清楚 */
    private val yLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * scaledDensity
        color = c(R.color.m3_on_surface_variant)
        textAlign = Paint.Align.LEFT
    }
    private val bandTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9f * scaledDensity
        textAlign = Paint.Align.RIGHT
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.8f * density
        color = c(R.color.m3_outline)
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f * scaledDensity
        color = c(R.color.m3_on_surface_variant)
        textAlign = Paint.Align.CENTER
    }

    fun submit(list: List<TrendPoint>, now: Long = System.currentTimeMillis()) {
        points.clear()
        points.addAll(list)
        nowMs = now
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 左右各留 5dp；纵轴数字因此必须画进绘图区内部，否则会被控件边缘裁掉
        val left = 5f * density
        val right = width - 5f * density
        val top = 8f * density
        val bottom = height - 20f * density
        if (right - left < 40f * density || bottom - top < 40f * density) return

        val m = metric
        val yLo = rangeLow()
        val yHi = rangeHigh()

        // 五档色带（超出当前纵轴范围的部分会被 yOf 裁掉）
        for (i in 0..4) {
            val high = m.bandHigh(i)
            val low = m.bandLow(i)
            bandPaint.color = c(BAND_COLOR_IDS[i])
            canvas.drawRect(left, yOf(high, top, bottom, yLo, yHi), right, yOf(low, top, bottom, yLo, yHi), bandPaint)
        }

        // 横向刻度与纵轴标签
        val span = yHi - yLo
        val step = when {
            span <= 12f -> 2f
            span <= 20f -> 4f
            span <= 40f -> 5f
            span <= 80f -> 10f
            else -> 20f
        }
        var v = ceil(yLo / step) * step
        while (v <= yHi + 0.01f) {
            val y = yOf(v, top, bottom, yLo, yHi)
            canvas.drawLine(left, y, right, y, gridPaint)
            canvas.drawText(numText(v), left + 2f * density, y + 3.5f * density, yLabelPaint)
            v += step
        }

        if (points.isEmpty()) {
            canvas.drawText("等待信号…", (left + right) / 2f, (top + bottom) / 2f, emptyPaint)
        } else {
            drawCurve(canvas, left, right, top, bottom, yLo, yHi)
        }

        // 横轴：90 秒窗口，只标 90 / 60 / 30 与「现在」，15 / 45 / 75 只留短刻度
        val xSpan = right - left
        val tickBottomLong = bottom + 5f * density
        val tickBottomShort = bottom + 3f * density
        for (t in intArrayOf(15, 45, 75)) {
            val x = left + xSpan * (WINDOW_SECONDS - t) / WINDOW_SECONDS
            canvas.drawLine(x, bottom, x, tickBottomShort, tickPaint)
        }
        for (t in intArrayOf(30, 60, 90)) {
            val x = left + xSpan * (WINDOW_SECONDS - t) / WINDOW_SECONDS
            canvas.drawLine(x, bottom, x, tickBottomLong, tickPaint)
        }

        val axisY = height - 5f * density
        axisPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("90秒", left, axisY, axisPaint)
        axisPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("60", left + xSpan / 3f, axisY, axisPaint)
        canvas.drawText("30", left + xSpan * 2f / 3f, axisY, axisPaint)
        axisPaint.textAlign = Paint.Align.RIGHT
        axisPaint.color = c(R.color.m3_chart)
        canvas.drawText("现在", right, axisY, axisPaint)
        axisPaint.color = c(R.color.m3_on_surface_variant)
        axisPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawCurve(
        canvas: Canvas, left: Float, right: Float, top: Float, bottom: Float,
        yLo: Float, yHi: Float
    ) {
        var mn = points[0].v
        var mx = points[0].v
        for (p in points) {
            if (p.v < mn) mn = p.v
            if (p.v > mx) mx = p.v
        }
        drawDashed(canvas, yOf(mx, top, bottom, yLo, yHi), left, right, maxPaint)
        drawDashed(canvas, yOf(mn, top, bottom, yLo, yHi), left, right, minPaint)

        // 最新点在右边界，越老越往左：x = right - 距今时间占比 × 宽度
        val width = right - left
        val path = Path()
        var started = false
        var count = 0
        var firstX = left
        var lastX = left
        var lastY = top
        var prevX = 0f
        var prevY = 0f
        for (p in points) {
            val age = (nowMs - p.t).toFloat() / WINDOW_MS
            if (age > 1.02f) continue
            val x = right - age.coerceIn(0f, 1f) * width
            val y = yOf(p.v, top, bottom, yLo, yHi)
            if (!started) {
                path.moveTo(x, y)
                firstX = x
                started = true
            } else {
                // 控制点只沿水平方向偏移 15%（与 SignalScope 的 curveSmoothness 0.15 同口径），
                // 纵坐标取端点值，所以只会把折角磨圆，不会冲高冲低
                val dx = (x - prevX) * SMOOTH
                path.cubicTo(prevX + dx, prevY, x - dx, y, x, y)
            }
            prevX = x
            prevY = y
            lastX = x
            lastY = y
            count++
        }
        if (count >= 2) {
            // 曲线下方渐变填充：上深下透明，和 SignalScope 的 belowBarData 观感一致
            val area = Path(path)
            area.lineTo(lastX, bottom)
            area.lineTo(firstX, bottom)
            area.close()
            areaPaint.shader = LinearGradient(
                0f, top, 0f, bottom,
                c(R.color.m3_chart_fill), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawPath(area, areaPaint)
            canvas.drawPath(path, linePaint)
        }
        if (started) canvas.drawCircle(lastX, lastY, 3.2f * density, dotPaint)
    }

    /** 纵轴下限：最新值 ±8 dB 与窗口极值取并集，再对齐到 4 dB，最后限制在量程内 */
    private fun rangeLow(): Float {
        val m = metric
        if (points.isEmpty()) return m.min
        val half = points.last().v - ADAPT_HALF
        var lo = half
        for (p in points) if (p.v < lo) lo = p.v
        lo = floor(lo / 4f) * 4f
        return max(lo, m.min)
    }

    private fun rangeHigh(): Float {
        val m = metric
        if (points.isEmpty()) return m.max
        val half = points.last().v + ADAPT_HALF
        var hi = half
        for (p in points) if (p.v > hi) hi = p.v
        hi = ceil(hi / 4f) * 4f
        hi = min(hi, m.max)
        val lo = rangeLow()
        return min(max(hi, lo + 8f), m.max)
    }

    private fun drawDashed(canvas: Canvas, y: Float, left: Float, right: Float, paint: Paint) {
        val dash = 4f * density
        val gap = 3f * density
        var x = left
        while (x < right) {
            canvas.drawLine(x, y, min(x + dash, right), y, paint)
            x += dash + gap
        }
    }

    private fun yOf(value: Float, top: Float, bottom: Float, lo: Float, hi: Float): Float {
        val span = (hi - lo).takeIf { it > 0.01f } ?: return bottom
        val ratio = (value - lo) / span
        return bottom - (bottom - top) * ratio.coerceIn(0f, 1f)
    }

    private fun numText(v: Float): String =
        if (v == v.toInt().toFloat()) v.toInt().toString()
        else String.format(java.util.Locale.US, "%.1f", v)

    private companion object {
        /** 五档色带：远 → 差、近 → 极好 */
        val BAND_COLOR_IDS = intArrayOf(
            R.color.m3_band_0, R.color.m3_band_1, R.color.m3_band_2,
            R.color.m3_band_3, R.color.m3_band_4
        )

        const val WINDOW_SECONDS = 90f
        const val WINDOW_MS = 90_000f
        const val ADAPT_HALF = 8f

        /** 折角平滑系数，越大越圆；0.15 与 SignalScope 一致 */
        const val SMOOTH = 0.15f
    }
}
