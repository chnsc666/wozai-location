package com.wozai.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.location.GnssStatus
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 卫星天空图：圆心 = 头顶（仰角 90°），最外圈 = 地平线（仰角 0°）。
 * 方位角 0° 为正北，顺时针排列。
 *
 * 只画系统真实上报的方位角/仰角；上报无效（负值）的卫星直接跳过，
 * 不补 0、不编造位置。参考 SignalScope 三态画法：实心=参与定位，
 * 空心=已跟踪但未参与定位，淡色=未跟踪；每颗星标 PRN 编号。
 *
 * v0.6.90：支持按手机罗盘朝向旋转整个盘（北始终指向真实北方），
 * 东南西北四个标签位置随盘转、文字保持正立；无方向传感器时 heading=0 即固定北朝上。
 */
class SatelliteSkyView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class SkySat(
        val prn: Int,
        val constellation: Int,
        val elevation: Float,
        val azimuth: Float,
        val used: Boolean,
        val tracked: Boolean
    )

    private var satellites: List<SkySat> = emptyList()
    /** 手机顶部偏离真北的角度（度，顺时针）；由外部传感器驱动，0 = 北朝上 */
    private var headingDeg: Float = 0f
    /** 是否画东南西北四个方位字：没有可靠朝向数据（等待期/方向不可用）时不画 */
    private var showAzimuthLabels: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFAFBFC.toInt()
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF8A949E.toInt()
        strokeWidth = 3f
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFB8C2CC.toInt()
        strokeWidth = 2f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 空心环：已跟踪但未参与定位的卫星 */
    private val ringSatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    /** 卫星 PRN 编号 */
    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 20f
        textAlign = Paint.Align.LEFT
        typeface = Typeface.DEFAULT_BOLD
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD73C2F.toInt()
        textSize = 54f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    fun setSatellites(list: List<SkySat>) {
        satellites = list
        invalidate()
    }

    /** 设置设备朝向（度，顺时针，0=北）；角度平滑由外部负责 */
    fun setHeading(deg: Float) {
        headingDeg = deg
        invalidate()
    }

    /** 是否显示东南西北四个方位字；无可靠朝向时隐藏，避免"方向不可用"还标方位 */
    fun setAzimuthLabelsVisible(visible: Boolean) {
        if (showAzimuthLabels == visible) return
        showAzimuthLabels = visible
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        // 给加大加粗后的方位字留足边距，转到边角也不被裁切
        val radius = min(width, height) / 2f - 76f
        if (radius <= 0f) return

        // 底盘 + 仰角参考圈（同心圆不受旋转影响）
        canvas.drawCircle(cx, cy, radius, bgPaint)
        canvas.drawCircle(cx, cy, radius, outlinePaint)
        canvas.drawCircle(cx, cy, radius * 2f / 3f, ringPaint)
        canvas.drawCircle(cx, cy, radius / 3f, ringPaint)

        // 十字线随设备朝向旋转，让盘的转动可见
        canvas.save()
        canvas.rotate(-headingDeg, cx, cy)
        canvas.drawLine(cx - radius, cy, cx + radius, cy, ringPaint)
        canvas.drawLine(cx, cy - radius, cx, cy + radius, ringPaint)
        canvas.restore()

        // 方位标注：位置随盘转，文字保持正立（不随画布旋转）
        // 没有可靠朝向数据时不画，避免"方向不可用"却还标着东南西北
        if (showAzimuthLabels) {
            val labelR = radius + 40f
            drawLabel(canvas, "北", 0f, cx, cy, labelR)
            drawLabel(canvas, "东", 90f, cx, cy, labelR)
            drawLabel(canvas, "南", 180f, cx, cy, labelR)
            drawLabel(canvas, "西", 270f, cx, cy, labelR)
        }

        for (sat in satellites) {
            // 系统没给有效仰角就不画，绝不编造位置
            if (sat.elevation < 0f || sat.elevation > 90f) continue
            val r = radius * (90f - sat.elevation) / 90f
            // 卫星相对真北的方位角，减去手机朝向得到屏幕上的角度；-90° 让 0°(北)朝屏幕上方
            val angle = Math.toRadians((sat.azimuth - headingDeg - 90.0))
            val x = cx + r * cos(angle).toFloat()
            val y = cy + r * sin(angle).toFloat()
            val color = constellationColor(sat.constellation)
            // 参考 SignalScope 三态：实心=参与定位，空心=已跟踪未参与，淡色=未跟踪
            when {
                sat.used -> {
                    // 参与定位：实心圆
                    dotPaint.style = Paint.Style.FILL
                    dotPaint.alpha = 255
                    dotPaint.color = color
                    canvas.drawCircle(x, y, 11f, dotPaint)
                }
                sat.tracked -> {
                    // 已跟踪但未参与定位：空心圆环
                    ringSatPaint.color = color
                    ringSatPaint.alpha = 255
                    canvas.drawCircle(x, y, 10f, ringSatPaint)
                }
                else -> {
                    // 未跟踪（只见星历）：淡色实心小点
                    dotPaint.style = Paint.Style.FILL
                    dotPaint.color = color
                    dotPaint.alpha = 90
                    canvas.drawCircle(x, y, 8f, dotPaint)
                }
            }
            // PRN 编号：随点轻轻偏右上，颜色同星座；未跟踪的淡显
            numberPaint.color = color
            numberPaint.alpha = if (sat.tracked) 255 else 110
            canvas.drawText(sat.prn.toString(), x + 13f, y - 9f, numberPaint)
        }
    }

    /** 在方位 bearing（0=北，顺时针）处画标签，位置随 heading 转，但文字本身保持正立 */
    private fun drawLabel(
        canvas: Canvas, text: String, bearing: Float,
        cx: Float, cy: Float, r: Float
    ) {
        val a = Math.toRadians((bearing - headingDeg - 90.0).toDouble())
        val x = cx + r * cos(a).toFloat()
        val y = cy + r * sin(a).toFloat()
        val fm = labelPaint.fontMetrics
        val baseline = y - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, x, baseline, labelPaint)
    }

    /** 各星座固定配色，与下方卫星列表的分组标题一致 */
    companion object {
        fun constellationColor(type: Int): Int = when (type) {
            GnssStatus.CONSTELLATION_BEIDOU -> 0xFFD73C2F.toInt()   // 北斗：红
            GnssStatus.CONSTELLATION_GPS -> 0xFF1565C0.toInt()      // GPS：蓝
            GnssStatus.CONSTELLATION_GLONASS -> 0xFF2E7D32.toInt()  // GLONASS：绿
            GnssStatus.CONSTELLATION_GALILEO -> 0xFFEF6C00.toInt()  // Galileo：橙
            GnssStatus.CONSTELLATION_QZSS -> 0xFF6A1B9A.toInt()     // QZSS：紫
            else -> 0xFF757575.toInt()                              // 其它：灰
        }

        fun constellationName(type: Int): String = when (type) {
            GnssStatus.CONSTELLATION_BEIDOU -> "北斗"
            GnssStatus.CONSTELLATION_GPS -> "GPS"
            GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
            GnssStatus.CONSTELLATION_GALILEO -> "Galileo"
            GnssStatus.CONSTELLATION_QZSS -> "QZSS"
            GnssStatus.CONSTELLATION_SBAS -> "SBAS"
            GnssStatus.CONSTELLATION_IRNSS -> "IRNSS"
            else -> "其它"
        }
    }
}
