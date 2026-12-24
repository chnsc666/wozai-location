package com.wozai.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.CellInfo
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.SignalStrength
import android.telephony.TelephonyManager
import kotlin.math.abs

/**
 * 趋势页支持的指标：纵轴范围与五档阈值都写在这里，4G / 5G 共用一套绘制。
 * 阈值按行业常用口径，RSRP / SS-RSRP 与搜星面板的等级小字完全一致。
 */
enum class TrendMetric(
    val key: String,      // 传给 TrendActivity 的标识
    val label: String,    // 页面右上角显示的指标名
    val unit: String,     // dBm / dB
    val min: Float,       // 纵轴下限
    val max: Float,       // 纵轴上限
    private val boundaries: FloatArray  // 4 条分界线：很差|较差|一般|良好|极好
) {
    RSRP("RSRP", "RSRP", "dBm", -140f, -40f, floatArrayOf(-110f, -100f, -90f, -80f)),
    RSSI("RSSI", "RSSI", "dBm", -113f, -51f, floatArrayOf(-95f, -85f, -75f, -65f)),
    RSRQ("RSRQ", "RSRQ", "dB", -20f, -3f, floatArrayOf(-18f, -15f, -12f, -8f)),
    SINR("SINR", "SINR", "dB", -20f, 30f, floatArrayOf(0f, 5f, 10f, 20f)),
    SS_RSRP("SS_RSRP", "SS-RSRP", "dBm", -140f, -40f, floatArrayOf(-110f, -100f, -90f, -80f)),
    SS_RSRQ("SS_RSRQ", "SS-RSRQ", "dB", -20f, -3f, floatArrayOf(-18f, -15f, -12f, -8f)),
    SS_SINR("SS_SINR", "SS-SINR", "dB", -23f, 40f, floatArrayOf(0f, 5f, 10f, 20f));

    val isNr: Boolean
        get() = this == SS_RSRP || this == SS_RSRQ || this == SS_SINR

    /** 0 很差 / 1 较差 / 2 一般 / 3 良好 / 4 极好；临界值按 ≥ 归入高一档 */
    fun grade(v: Float): Int {
        if (v < boundaries[0]) return 0
        if (v < boundaries[1]) return 1
        if (v < boundaries[2]) return 2
        if (v < boundaries[3]) return 3
        return 4
    }

    fun bandLow(i: Int): Float = if (i == 0) min else boundaries[i - 1]

    fun bandHigh(i: Int): Float = if (i == 4) max else boundaries[i]

    companion object {
        fun ofKey(key: String?): TrendMetric = values().firstOrNull { it.key == key } ?: RSRP

        val GRADE_LABELS = arrayOf("很差", "较差", "一般", "良好", "极好")

        /** 等级文字的加深色，浅底上可读；与面板 RSRP 小字同源 */
        val GRADE_COLORS = intArrayOf(
            0xFFA32D2D.toInt(), 0xFF993C1D.toInt(), 0xFF854F0B.toInt(),
            0xFF3B6D11.toInt(), 0xFF0B7A5C.toInt()
        )

        /** 色带底色：从很差到极好，按 0..4 取 */
        val BAND_FILLS = intArrayOf(
            0xFFFCEBEB.toInt(), 0xFFFAECE7.toInt(), 0xFFFAEEDA.toInt(),
            0xFFEAF3DE.toInt(), 0xFFE1F5EE.toInt()
        )
    }
}

/** 面板里长按哪个格子、打开哪个指标、属于哪张卡 */
data class TrendTarget(
    val metric: TrendMetric,
    val slotLabel: String,
    val cellTag: String? = null,   // 基站ID_小区ID，用于标题下小区行，取不到为 null
    val pci: String? = null        // 当前小区 PCI，与 cellTag 同时显示
)

/** 一个采样点：真实时刻 + 系统回报值，横轴按时刻定位，不用下标拉伸 */
data class TrendPoint(val t: Long, val v: Float)

/**
 * 实时采样：只读系统真实值，读不到返回 null（页面显示等待，不画假线）。
 * 优先「信号强度更新」通道（不少 ROM 只在这里填 RSSNR），拿不到再退回小区列表。
 */
object TrendSampler {

    private const val NA_INT = Int.MAX_VALUE

    @SuppressLint("MissingPermission")
    fun sample(context: Context, subId: Int, metric: TrendMetric): Float? {
        val tm = try {
            (context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)
                ?.createForSubscriptionId(subId)
        } catch (_: Exception) {
            null
        } ?: return null

        fromSignalStrength(tm, metric)?.let { return it }
        return fromCellInfo(tm, metric)
    }

    /**
     * 从一次系统推送的 SignalStrength 里取值（回调驱动用）。
     * 先按制式挑对应的小区，取不到再看其它类别，避免 NSA 下 LTE/NR 混排时漏读。
     */
    @SuppressLint("NewApi")
    fun fromSignalStrength(ss: SignalStrength?, metric: TrendMetric): Float? {
        if (ss == null) return null
        val cells = try { ss.cellSignalStrengths.orEmpty() } catch (_: Exception) { emptyList() }
        for (c in cells) {
            if (metric.isNr) {
                if (c is CellSignalStrengthNr) pickNr(c, metric)?.let { return it }
            } else {
                if (c is CellSignalStrengthLte) pickLte(c, metric)?.let { return it }
            }
        }
        return null
    }

    /** SignalStrength 通道：Android 10（API 29）起才有公开的 cellSignalStrengths 列表 */
    private fun fromSignalStrength(tm: TelephonyManager, metric: TrendMetric): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val ss = try { tm.signalStrength } catch (_: Exception) { null } ?: return null
        return fromSignalStrength(ss, metric)
    }

    /** 小区列表通道：所有版本都可用，字段缺失时也返回 null */
    @SuppressLint("MissingPermission")
    private fun fromCellInfo(tm: TelephonyManager, metric: TrendMetric): Float? {
        val cells = try { tm.allCellInfo.orEmpty() } catch (_: Exception) { emptyList() }
        return fromCellInfo(cells, metric)
    }

    /**
     * 从一次小区信息里取值（回调驱动用）。
     * 只认注册小区，不再退到全部小区：邻区也带 RSRP，退回去会把邻区值串进服务小区曲线。
     */
    fun fromCellInfo(cells: List<CellInfo>, metric: TrendMetric): Float? {
        if (cells.isEmpty()) return null
        val registered = cells.filter { it.isRegistered }
        if (registered.isEmpty()) return null
        for (c in registered) {
            if (metric.isNr) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && c is CellInfoNr) {
                    val s = c.cellSignalStrength as? CellSignalStrengthNr ?: continue
                    return pickNr(s, metric)
                }
            } else {
                if (c is CellInfoLte) {
                    val s = c.cellSignalStrength ?: continue
                    return pickLte(s, metric)
                }
            }
        }
        return null
    }

    private fun pickLte(s: CellSignalStrengthLte, metric: TrendMetric): Float? = when (metric) {
        TrendMetric.RSRP -> valid(s.rsrp)?.toFloat()
        TrendMetric.RSSI -> valid(s.rssi)?.toFloat()
        TrendMetric.RSRQ -> valid(s.rsrq)?.toFloat()
        TrendMetric.SINR -> valid(s.rssnr)?.let { sinrValue(it) }
        else -> null
    }

    private fun pickNr(s: CellSignalStrengthNr, metric: TrendMetric): Float? = when (metric) {
        TrendMetric.SS_RSRP -> valid(s.ssRsrp)?.toFloat()
        TrendMetric.SS_RSRQ -> valid(s.ssRsrq)?.toFloat()
        TrendMetric.SS_SINR -> valid(s.ssSinr)?.let { sinrValue(it) }
        else -> null
    }

    private fun valid(v: Int): Int? =
        if (v == NA_INT || v == Int.MIN_VALUE) null else v

    /** 部分机型 RSSNR 按 0.1 dB 上报（60 即 6.0 dB），与面板 sinrDb() 同一口径 */
    private fun sinrValue(raw: Int): Float =
        if (abs(raw) > 40) raw / 10f else raw.toFloat()
}
