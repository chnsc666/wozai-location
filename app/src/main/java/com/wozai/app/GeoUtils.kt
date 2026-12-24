package com.wozai.app

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 坐标系转换工具。
 * - 手机 GPS 返回 WGS-84（原始坐标）
 * - 高德 使用 GCJ-02（火星坐标），本工程仅使用高德，调用前自动转换
 */
object GeoUtils {

    private const val PI = 3.1415926535897932384626
    private const val AXIS = 6378245.0            // 长半轴
    private const val EE = 0.00669342162296594323 // 偏心率平方

    /** WGS-84 → GCJ-02（高德可直接使用） */
    fun wgs84ToGcj02(lat: Double, lng: Double): Pair<Double, Double> {
        if (isOutOfChina(lat, lng)) return lat to lng

        var dLat = transformLat(lng - 105.0, lat - 35.0)
        var dLng = transformLng(lng - 105.0, lat - 35.0)

        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = sqrt(magic)

        dLat = (dLat * 180.0) / ((AXIS * (1 - EE)) / (magic * sqrtMagic) * PI)
        dLng = (dLng * 180.0) / (AXIS / sqrtMagic * cos(radLat) * PI)

        return (lat + dLat) to (lng + dLng)
    }

    /** GCJ-02 → WGS-84（高德地理编码返回的是 GCJ-02，存本地前转回原始坐标） */
    fun gcj02ToWgs84(lat: Double, lng: Double): Pair<Double, Double> {
        if (isOutOfChina(lat, lng)) return lat to lng
        // 用迭代反解：先拿 GCJ 坐标当近似 WGS，反复修正直到收敛
        var wgsLat = lat
        var wgsLng = lng
        repeat(5) {
            val (gLat, gLng) = wgs84ToGcj02(wgsLat, wgsLng)
            wgsLat += lat - gLat
            wgsLng += lng - gLng
        }
        return wgsLat to wgsLng
    }

    /** 是否在中国境外。境外不做偏移，原样返回（主流通用实现的判定范围，港澳台按境内处理） */
    fun isOutOfChina(lat: Double, lng: Double): Boolean =
        lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271

    /**
     * GCJ-02 → BD-09（百度坐标）。
     * 百度在火星坐标之上又加了一层极坐标偏移，所以要先把 WGS-84 转 GCJ-02，再转这一层。
     */
    fun gcj02ToBd09(lat: Double, lng: Double): Pair<Double, Double> {
        val x = lng
        val y = lat
        val z = sqrt(x * x + y * y) + 0.00002 * sin(y * PI)
        val theta = atan2(y, x) + 0.000003 * cos(x * PI)
        return (z * sin(theta) + 0.006) to (z * cos(theta) + 0.0065)
    }

    /** BD-09 → GCJ-02（上一层的逆运算，之后再 gcj02ToWgs84 才回到原始坐标） */
    fun bd09ToGcj02(lat: Double, lng: Double): Pair<Double, Double> {
        val x = lng - 0.0065
        val y = lat - 0.006
        val z = sqrt(x * x + y * y) - 0.00002 * sin(y * PI)
        val theta = atan2(y, x) - 0.000003 * cos(x * PI)
        return (z * sin(theta)) to (z * cos(theta))
    }

    /** WGS-84 → BD-09（经 GCJ-02 中转） */
    fun wgs84ToBd09(lat: Double, lng: Double): Pair<Double, Double> {
        val (gLat, gLng) = wgs84ToGcj02(lat, lng)
        return gcj02ToBd09(gLat, gLng)
    }

    /** BD-09 → WGS-84（经 GCJ-02 中转） */
    fun bd09ToWgs84(lat: Double, lng: Double): Pair<Double, Double> {
        val (gLat, gLng) = bd09ToGcj02(lat, lng)
        return gcj02ToWgs84(gLat, gLng)
    }

    /** 方位角（0 正北，顺时针）对应的中文方向，用八方位 */
    fun bearingText(bearing: Float): String {
        val names = arrayOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")
        var deg = bearing % 360f
        if (deg < 0) deg += 360f
        val index = ((deg + 22.5f) / 45f).toInt() % 8
        return names[index]
    }

    /** 距离展示：不足 10 公里给整数米，超过给公里四位小数 */
    fun distanceText(meters: Float): String =
        if (meters < 10000f) "${Math.round(meters)} 米"
        else String.format("%.4f 公里", meters / 1000f)

    /** 地图链接里的坐标：最多保留 10 位小数、去尾零，避免长串小数塞进 URI */
    fun coord10(value: Double): String =
        BigDecimal.valueOf(value).setScale(10, RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }
}
