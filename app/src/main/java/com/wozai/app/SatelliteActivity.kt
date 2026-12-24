package com.wozai.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 卫星信息页（v0.9.70 起由弹窗改为独立页面）。
 *
 * 页面自己负责三路数据，切后台（onPause）全部注销，回来（onResume）重新注册：
 * ① GNSS 卫星状态回调，画天空图与卫星列表；
 * ② 1 秒一次的 GPS，既点亮 GNSS 引擎，也驱动顶部经纬度与精度/海拔/速度；
 * ③ 方向传感器，驱动天空图朝向与「真北 / 磁北」角标。
 *
 * 唯一出口是底部「关闭」（或系统返回键）：关掉本页回到主界面。
 * 长按标题进入「坐标小工具」时，本页先关闭。
 */
class SatelliteActivity : AppCompatActivity() {

    private lateinit var locationManager: LocationManager

    private lateinit var tvCoord: TextView
    private lateinit var tvBadge: TextView
    private lateinit var tvCompassHint: TextView
    private lateinit var tvSatVisible: TextView
    private lateinit var tvSatUsed: TextView
    private lateinit var tvSatTracked: TextView
    private lateinit var tvSatMetrics: TextView
    private lateinit var tvSatTip: TextView
    private lateinit var tvConstellation: TextView
    private lateinit var skyView: SatelliteSkyView
    private lateinit var satListContainer: LinearLayout
    private lateinit var satListBlock: View

    /** 页面是否在前台：前后台切换时回调仍可能来一两个，用它挡住 */
    private var pageActive = false

    // ---- GNSS 卫星状态 ----
    private var gnssRegistered = false
    private var wakeRegistered = false
    private var gnssTtffMs = -1L

    // ---- 本页自己的定位（1 秒一次 GPS）----
    private var hasFix = false
    private var curLat = 0.0
    private var curLng = 0.0
    private var lastAccuracy = -1f
    private var lastAltitude = Double.NaN
    private var lastSpeed = Float.NaN
    private var lastProvider = ""
    private var startMs = 0L
    private var firstFixElapsedMs = -1L
    private var lastRenderMs = 0L

    // ---- 底部提示防抖 ----
    private var tipInit = false
    private var tipStable = ""
    private var tipPending = ""
    private var tipPendingCount = 0
    private var noFixSinceMs = 0L

    /** 定位解算的理论下限：经度、纬度、高度 + 接收机钟差，需要 4 颗卫星的 4 个方程 */
    private val minSatsForFix = 4

    // ---- 罗盘 ----
    private var compassRegistered = false
    private var compassAvailable = false
    private var headingDeg = 0f
    private var headingInitialized = false
    private var lastAccel = FloatArray(3)
    private var lastMag = FloatArray(3)
    private var compassMode = CompassMode.NONE
    private var magStrength = 0f
    private var compassAccuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH
    private var magAccuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH
    private var declinationCache = 0f
    private var declinationCacheLat = Double.NaN
    private var declinationCacheLng = Double.NaN
    private var declinationCacheAt = 0L
    /** 上次写进界面的角标文字，避免 50Hz 反复 setText 触发重排 */
    private var compassUiKey = ""
    /** 是否真的收到过方位数据：权限被 ROM 掐掉时一个事件都收不到，用它决定角标 */
    private var compassDataSeen = false
    /** 首帧等待期：先隐藏角标，2 秒内没数据才显示「方向不可用」，避免先闪一下 */
    private var compassWaitData = false
    private val compassWatchdog = Runnable {
        if (!pageActive || compassDataSeen) return@Runnable
        compassWaitData = false
        updateCompassUi()
        AppLogger.log("GNSS", "方向传感器 2 秒无数据，角标标记「方向不可用」")
    }

    /** 动作与方向权限只请求一次，用户拒绝后不反复弹 */
    private var motionPermissionAsked = false

    /** 动作与方向权限申请：部分国产 ROM 靠它放行传感器数据 */
    private val requestMotionPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLogger.log("GNSS", "动作与方向权限申请结果=$granted")
        if (granted && pageActive) {
            // 权限刚给到，重新注册一次让数据立刻进来
            unregisterCompass()
            registerCompass()
        }
    }

    private enum class CompassMode { NONE, ROTATION_VECTOR, GEOMAGNETIC_RV, ACC_MAG }

    /** 页面里的一颗卫星：数值全来自 GnssStatus，缺失传负值，界面显示 -- */
    private data class SatItem(
        val prn: Int,
        val constellation: Int,
        val cn0: Float,
        val elevation: Float,
        val azimuth: Float,
        val used: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!hasLocationPermission()) {
            Toast.makeText(this, "请先允许定位权限，才能查看卫星", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContentView(R.layout.activity_satellite)
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager

        tvCoord = findViewById(R.id.tvSatSkyTitle)
        tvBadge = findViewById(R.id.tvCompassBadge)
        tvCompassHint = findViewById(R.id.tvCompassHint)
        tvSatVisible = findViewById(R.id.tvSatVisible)
        tvSatUsed = findViewById(R.id.tvSatUsed)
        tvSatTracked = findViewById(R.id.tvSatTracked)
        tvSatMetrics = findViewById(R.id.tvSatMetrics)
        tvSatTip = findViewById(R.id.tvSatTip)
        tvConstellation = findViewById(R.id.tvConstellation)
        skyView = findViewById(R.id.skyView)
        satListContainer = findViewById(R.id.satListContainer)
        satListBlock = findViewById(R.id.satListBlock)

        // 关闭 = 回到主界面（主界面一直在栈底等着，不重建）
        findViewById<View>(R.id.btnCloseSat).setOnClickListener { finish() }
        // 长按标题进坐标小工具：本页先关掉，栈里始终只有主界面 + 1 页
        findViewById<View>(R.id.tvSatTitle).setOnLongClickListener {
            startActivity(Intent(this, CoordToolActivity::class.java))
            finish()
            true
        }

        // 展开/收起只控制卫星列表，天空图与星座分布常驻
        var expanded = false
        val toggle = findViewById<TextView>(R.id.btnToggleDetail)
        satListBlock.visibility = View.GONE
        toggle.text = "展开详情 ▼"
        toggle.setOnClickListener {
            expanded = !expanded
            satListBlock.visibility = if (expanded) View.VISIBLE else View.GONE
            toggle.text = if (expanded) "收起详情 ▲" else "展开详情 ▼"
        }
        startMs = SystemClock.elapsedRealtime()

        // 设备动作与方向权限：Android 10+ 需要动态申请，部分国产 ROM 靠它放行加速度计/磁力计。
        // 只问一次，拒绝后不再弹；拒绝也没关系，下面的首帧探测会把角标标成「方向不可用」。
        if (!motionPermissionAsked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            motionPermissionAsked = true
            try {
                requestMotionPermission.launch(Manifest.permission.ACTIVITY_RECOGNITION)
            } catch (e: Exception) {
                AppLogger.log("GNSS", "申请动作与方向权限失败：${e.message}")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!hasLocationPermission()) {
            finish()
            return
        }
        pageActive = true
        registerGnssStatus()
        registerWake()
        registerCompass()
        // 切回前台保留上一帧：天空图与列表直接接着看，等新回调来了再覆盖
        // 只有第一次进页面（还没收到过任何卫星）才画「--」占位，不显示假数字
        if (lastItems.isEmpty()) renderSatellitePanel(emptyList())
    }

    override fun onPause() {
        super.onPause()
        pageActive = false
        tvBadge.removeCallbacks(compassWatchdog)
        unregisterGnssStatus()
        unregisterWake()
        unregisterCompass()
        AppLogger.log("GNSS", "卫星信息页切后台：已注销卫星、GPS 唤醒与方向传感器")
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED
    }

    // ---------------- GNSS ----------------

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onFirstFix(ttffMillis: Int) {
            gnssTtffMs = ttffMillis.toLong()
            AppLogger.log("GNSS", "首次定位 TTFF=${ttffMillis}ms")
        }

        override fun onSatelliteStatusChanged(status: GnssStatus) {
            if (!pageActive) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastRenderMs < 250L) return
            lastRenderMs = now
            val items = mutableListOf<SatItem>()
            for (i in 0 until status.satelliteCount) {
                items.add(
                    SatItem(
                        prn = status.getSvid(i),
                        constellation = status.getConstellationType(i),
                        cn0 = status.getCn0DbHz(i),
                        elevation = status.getElevationDegrees(i),
                        azimuth = status.getAzimuthDegrees(i),
                        used = status.usedInFix(i)
                    )
                )
            }
            renderSatellitePanel(items)
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerGnssStatus() {
        if (gnssRegistered) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                locationManager.registerGnssStatusCallback(gnssCallback, Handler(mainLooper))
            } else {
                @Suppress("DEPRECATION")
                locationManager.registerGnssStatusCallback(gnssCallback)
            }
            gnssRegistered = true
        } catch (e: Exception) {
            AppLogger.log("GNSS", "注册卫星回调失败：${e.message}")
        }
    }

    private fun unregisterGnssStatus() {
        if (!gnssRegistered) return
        try {
            locationManager.unregisterGnssStatusCallback(gnssCallback)
        } catch (_: Exception) { }
        gnssRegistered = false
    }

    /**
     * 只注册 GnssStatus 回调不会启动引擎，卫星数据会迟迟不来，所以主动请求一路 GPS 更新。
     * 这一路同时驱动顶部经纬度与精度/海拔/速度，不再另开监听。
     */
    @SuppressLint("MissingPermission")
    private fun registerWake() {
        if (wakeRegistered) return
        try {
            if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) return
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 1000L, 0f, wakeListener, mainLooper
            )
            wakeRegistered = true
        } catch (e: Exception) {
            AppLogger.log("GNSS", "卫星信息页：GPS 唤醒请求失败 ${e.message}")
        }
    }

    private fun unregisterWake() {
        if (!wakeRegistered) return
        try {
            locationManager.removeUpdates(wakeListener)
        } catch (_: Exception) { }
        wakeRegistered = false
    }

    private val wakeListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!pageActive) return
            hasFix = true
            curLat = location.latitude
            curLng = location.longitude
            lastAccuracy = if (location.hasAccuracy()) location.accuracy else -1f
            lastAltitude = if (location.hasAltitude()) location.altitude else Double.NaN
            lastSpeed = if (location.hasSpeed()) location.speed else Float.NaN
            lastProvider = location.provider ?: ""
            if (firstFixElapsedMs < 0L && startMs > 0L) {
                firstFixElapsedMs = SystemClock.elapsedRealtime() - startMs
            }
            tvCoord.text = String.format(
                Locale.CHINA, "%.6f, %.6f", location.latitude, location.longitude
            )
            updateCompassUi()
            // 位置一变，精度/海拔/速度也应跟着走；卫星数没变时也要重画这一行
            renderSatellitePanel(lastItems)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    // ---------------- 罗盘 ----------------

    private val compassListener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
            when (sensor?.type) {
                Sensor.TYPE_ROTATION_VECTOR,
                Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> compassAccuracy = accuracy
                Sensor.TYPE_MAGNETIC_FIELD -> magAccuracy = accuracy
                else -> return
            }
            updateCompassUi()
        }

        override fun onSensorChanged(event: SensorEvent) {
            if (!pageActive) return
            val magneticAzimuth: Float = when (event.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR,
                Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                    val r = FloatArray(9)
                    SensorManager.getRotationMatrixFromVector(r, event.values)
                    azimuthFromMatrix(r)
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    lastAccel = event.values.clone()
                    azimuthFromAccMag() ?: return
                }
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    lastMag = event.values.clone()
                    magStrength = magnitude(lastMag)
                    if (compassMode != CompassMode.ACC_MAG) {
                        updateCompassUi()
                        return
                    }
                    azimuthFromAccMag() ?: return
                }
                else -> return
            }
            // 收到真实方位数据：撤销首帧探测，角标恢复按真北/磁北判定
            if (!compassDataSeen) {
                compassDataSeen = true
                compassWaitData = false
                tvBadge.removeCallbacks(compassWatchdog)
                updateCompassUi()
            }
            var target = (magneticAzimuth + declinationDeg()) % 360f
            if (target < 0f) target += 360f
            if (!headingInitialized) {
                headingDeg = target
                headingInitialized = true
            } else {
                val diff = ((target - headingDeg + 540f) % 360f) - 180f
                val ad = abs(diff)
                if (ad < 0.2f) return
                val alpha = when {
                    ad > 10f -> 0.50f
                    ad > 3f -> 0.22f
                    else -> 0.10f
                }
                headingDeg = (headingDeg + diff * alpha + 360f) % 360f
            }
            skyView.setHeading(headingDeg)
        }
    }

    private fun magnitude(v: FloatArray): Float =
        sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private fun azimuthFromAccMag(): Float? {
        val r = FloatArray(9)
        if (!SensorManager.getRotationMatrix(r, null, lastAccel, lastMag)) return null
        return azimuthFromMatrix(r)
    }

    /** 屏幕法线的水平投影求磁方位角，绕开欧拉角在竖直握持时的死锁 */
    private fun azimuthFromMatrix(r: FloatArray): Float {
        val ex = -r[2]
        val ny = -r[5]
        val horizontal = sqrt(ex.toDouble() * ex + ny.toDouble() * ny).toFloat()
        var deg: Float
        if (horizontal > 0.1f) {
            deg = Math.toDegrees(atan2(ex.toDouble(), ny.toDouble())).toFloat()
        } else {
            deg = Math.toDegrees(atan2(r[1].toDouble(), r[4].toDouble())).toFloat()
        }
        if (deg < 0f) deg += 360f
        return deg
    }

    /** 磁偏角（度，东偏为正）；没有定位时返回 0，界面标成「磁北」 */
    private fun declinationDeg(): Float {
        if (!hasTrueNorthReference()) return 0f
        val now = System.currentTimeMillis()
        val cached = !declinationCacheLat.isNaN() &&
            abs(curLat - declinationCacheLat) < 0.01 &&
            abs(curLng - declinationCacheLng) < 0.01 &&
            now - declinationCacheAt < 10 * 60 * 1000L
        if (cached) return declinationCache
        return try {
            val geo = GeomagneticField(curLat.toFloat(), curLng.toFloat(), 0f, now)
            declinationCache = geo.declination
            declinationCacheLat = curLat
            declinationCacheLng = curLng
            declinationCacheAt = now
            declinationCache
        } catch (_: Exception) {
            0f
        }
    }

    private fun hasTrueNorthReference(): Boolean = hasFix && !(curLat == 0.0 && curLng == 0.0)

    /** 磁力质量：0 良好 / 1 一般 / 2 差 / 3 未知，取强度与系统精度里更差的那个 */
    private fun magneticQuality(): Int {
        val byStrength = when {
            magStrength <= 0f -> 3
            magStrength in 22f..67f -> 0
            magStrength in 19.8f..73.7f -> 1
            else -> 2
        }
        val byAccuracy = when (minOf(compassAccuracy, magAccuracy)) {
            SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> 0
            SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> 1
            SensorManager.SENSOR_STATUS_ACCURACY_LOW -> 2
            else -> 3
        }
        return maxOf(byStrength, byAccuracy)
    }

    /** 右上角角标「真北 / 磁北 / 方向不可用」，下面一行只在磁力不好时出现 */
    private fun updateCompassUi() {
        // 东南西北四个方位字跟着角标走：等待期和「方向不可用」都不画，
        // 只有真正收到方位数据（真北/磁北）才显示，避免假装在指北
        skyView.setAzimuthLabelsVisible(!compassWaitData && compassDataSeen)
        // 首帧等待期先隐藏角标，2 秒探测到点后会再进来落定，避免闪一下错误文案
        if (compassWaitData) {
            tvBadge.visibility = View.INVISIBLE
            tvCompassHint.visibility = View.GONE
            compassUiKey = ""
            return
        }
        tvBadge.visibility = View.VISIBLE
        // 真正收到方位数据才区分真北/磁北；一条都没收到就如实标「方向不可用」
        val hasDirection = compassDataSeen
        val trueNorth = hasDirection && hasTrueNorthReference()
        val quality = magneticQuality()
        val badgeText = when {
            !hasDirection -> "方向不可用"
            trueNorth -> "真北"
            else -> "磁北"
        }
        val hintText = when {
            !hasDirection -> ""
            magStrength <= 0f -> ""
            quality == 1 -> "磁力一般，离音箱、磁铁、磁吸支架远一点"
            quality == 2 -> String.format(Locale.US, "磁力差（%.0f μT），请拿手机慢慢画 8 字校准", magStrength)
            quality == 3 -> "磁力未知，请拿手机慢慢画 8 字校准"
            else -> ""
        }
        val key = "$badgeText|$hintText"
        if (key == compassUiKey) return
        compassUiKey = key

        tvBadge.text = badgeText
        val badgeColor = when {
            !hasDirection -> 0xFF6B7280.toInt()
            trueNorth -> 0xFF2E6B4F.toInt()
            else -> 0xFFC26A00.toInt()
        }
        tvBadge.setTextColor(badgeColor)
        if (hintText.isEmpty()) {
            tvCompassHint.visibility = View.GONE
        } else {
            tvCompassHint.visibility = View.VISIBLE
            tvCompassHint.text = hintText
            tvCompassHint.setTextColor(if (quality >= 2) 0xFFC0392B.toInt() else 0xFFC26A00.toInt())
        }
    }

    /**
     * 方向传感器三级回退：旋转矢量 → 地磁旋转矢量 → 加速度计+磁力计自己算，
     * 另挂一路磁力计只盯磁场强度；只在页面前台期间注册。
     */
    private fun registerCompass() {
        if (compassRegistered) return
        val sm = getSystemService(SENSOR_SERVICE) as? SensorManager ?: return
        headingInitialized = false
        headingDeg = 0f
        magStrength = 0f
        compassAccuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        magAccuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        compassUiKey = ""

        val rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val grv = sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        val delay = SensorManager.SENSOR_DELAY_GAME
        when {
            rv != null -> {
                compassMode = CompassMode.ROTATION_VECTOR
                sm.registerListener(compassListener, rv, delay)
                compassAvailable = true
            }
            grv != null -> {
                compassMode = CompassMode.GEOMAGNETIC_RV
                sm.registerListener(compassListener, grv, delay)
                compassAvailable = true
            }
            acc != null && mag != null -> {
                compassMode = CompassMode.ACC_MAG
                sm.registerListener(compassListener, acc, delay)
                sm.registerListener(compassListener, mag, delay)
                compassAvailable = true
            }
            else -> {
                compassMode = CompassMode.NONE
                compassAvailable = false
            }
        }
        if (mag != null && compassMode != CompassMode.ACC_MAG) {
            sm.registerListener(compassListener, mag, SensorManager.SENSOR_DELAY_UI)
        }
        compassRegistered = compassAvailable
        tvBadge.removeCallbacks(compassWatchdog)
        if (!compassAvailable) {
            // 连传感器硬件都没有：角标和方位字都隐藏
            compassWaitData = false
            tvBadge.visibility = View.GONE
            tvCompassHint.visibility = View.GONE
            skyView.setAzimuthLabelsVisible(false)
        } else if (!compassDataSeen) {
            // 有硬件但还没收到过方位数据：等 2 秒再落定角标，期间先隐藏
            compassWaitData = true
            tvBadge.postDelayed(compassWatchdog, 2000L)
            updateCompassUi()
        } else {
            // 之前收到过数据（例如切后台回来）：直接恢复角标
            compassWaitData = false
            updateCompassUi()
        }
    }

    private fun unregisterCompass() {
        if (!compassRegistered) return
        try {
            val sm = getSystemService(SENSOR_SERVICE) as? SensorManager
            sm?.unregisterListener(compassListener)
        } catch (_: Exception) { }
        compassRegistered = false
        compassMode = CompassMode.NONE
    }

    // ---------------- 渲染 ----------------

    private var lastItems: List<SatItem> = emptyList()

    /** 把系统真实数据填进页面；items 为空一律显示 --，不造数字 */
    private fun renderSatellitePanel(items: List<SatItem>) {
        lastItems = items
        val visible = items.size
        val used = items.count { it.used }
        val tracked = items.count { it.cn0 > 0f }

        tvSatVisible.text = if (visible > 0) visible.toString() else "--"
        tvSatUsed.text = if (visible > 0) used.toString() else "--"
        tvSatTracked.text = if (visible > 0) tracked.toString() else "--"

        val accuracy = if (lastAccuracy > 0f) "±${lastAccuracy.toInt()} 米" else "--"
        val ttff = when {
            gnssTtffMs > 0L -> String.format(Locale.CHINA, "%.1f 秒", gnssTtffMs / 1000f)
            firstFixElapsedMs > 0L -> String.format(Locale.CHINA, "%.1f 秒", firstFixElapsedMs / 1000f)
            else -> "--"
        }
        val altitude = if (!lastAltitude.isNaN()) String.format(Locale.CHINA, "%.0f 米", lastAltitude) else "--"
        val speed = if (!lastSpeed.isNaN() && lastSpeed >= 0f) {
            String.format(Locale.CHINA, "%.1f 米/秒", lastSpeed)
        } else "--"
        tvSatMetrics.text = "精度 $accuracy　·　首次定位 $ttff\n海拔 $altitude　·　速度 $speed"

        val gpsOn = try {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        } catch (_: Exception) {
            false
        }
        val nowMs = SystemClock.elapsedRealtime()
        val noSatFix = visible >= minSatsForFix && used == 0
        if (noSatFix) {
            if (noFixSinceMs == 0L) noFixSinceMs = nowMs
        } else {
            noFixSinceMs = 0L
        }
        val noSatFixSec = if (noFixSinceMs > 0L) (nowMs - noFixSinceMs) / 1000 else 0L

        val tip = when {
            !gpsOn -> "卫星定位未开启，请打开手机设置“定位服务”开关并选高精度"
            visible == 0 && hasFix && lastProvider == LocationManager.NETWORK_PROVIDER ->
                "当前用网络定位，看不到卫星（非卫星定位）"
            visible == 0 -> "正在搜星，请稍候…"
            visible < minSatsForFix -> "卫星太少（${visible} 颗），请走到窗边或室外"
            !noSatFix -> ""
            hasFix && lastProvider == LocationManager.NETWORK_PROVIDER -> "当前用网络定位，卫星未参与"
            hasFix -> "卫星暂时没参与，正在沿用上次的位置"
            noSatFixSec >= 20 -> "卫星一直没用上，可能在室内，请到窗边走一走"
            else -> "正在定位，请稍候…"
        }
        applySatTip(tip)

        // 天空图：只画有有效角度的卫星
        skyView.setSatellites(
            items.filter { it.elevation >= 0f }.map {
                SatelliteSkyView.SkySat(it.prn, it.constellation, it.elevation, it.azimuth, it.used, it.cn0 > 0f)
            }
        )

        // 星座分布：各星座按自身颜色显示，名称后标所属国家
        val grouped = items.groupBy { it.constellation }
        val distText = if (grouped.isEmpty()) {
            SpannableString("--")
        } else {
            val sb = SpannableStringBuilder()
            grouped.entries.sortedByDescending { it.value.size }.forEachIndexed { idx, entry ->
                if (idx > 0) sb.append("　")
                val seg = "${constellationNameWithCountry(entry.key)} ${entry.value.size} 颗"
                val start = sb.length
                sb.append(seg)
                sb.setSpan(
                    ForegroundColorSpan(SatelliteSkyView.constellationColor(entry.key)),
                    start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            sb.append("　")
            val hintStart = sb.length
            sb.append("实心=定位 空心=已跟踪 淡色=未跟踪")
            sb.setSpan(
                ForegroundColorSpan(0xFF000000.toInt()),
                hintStart, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sb
        }
        tvConstellation.text = distText

        satListContainer.removeAllViews()
        if (items.isEmpty()) {
            satListContainer.addView(simpleText("（暂无卫星数据）", 15f, 0xFF9AA4AE.toInt()))
            return
        }
        for ((type, group) in grouped.entries.sortedByDescending { it.value.size }) {
            val header = simpleText(
                "● ${SatelliteSkyView.constellationName(type)} · ${group.size} 颗",
                16f, SatelliteSkyView.constellationColor(type)
            )
            header.setPadding(0, 12, 0, 4)
            satListContainer.addView(header)
            for (sat in group.sortedByDescending { it.cn0 }) {
                val line = simpleText(formatSatLine(sat), 15f, 0xFF37474F.toInt())
                line.setPadding(12, 2, 0, 2)
                satListContainer.addView(line)
            }
        }
    }

    /** 底部提示防抖：新文案要连续两次刷新都成立（约 0.5 秒）才切换，避免卫星数跳动时来回闪 */
    private fun applySatTip(tip: String) {
        if (!tipInit) {
            tipInit = true
            tipStable = tip
            tipPending = ""
            tipPendingCount = 0
            showSatTip(tip)
            return
        }
        if (tip == tipStable) {
            tipPending = ""
            tipPendingCount = 0
            return
        }
        if (tip == tipPending) {
            tipPendingCount++
        } else {
            tipPending = tip
            tipPendingCount = 1
        }
        if (tipPendingCount >= 2) {
            tipStable = tip
            tipPending = ""
            tipPendingCount = 0
            showSatTip(tip)
        }
    }

    private fun showSatTip(tip: String) {
        tvSatTip.text = tip
        tvSatTip.visibility = if (tip.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun constellationNameWithCountry(type: Int): String {
        val name = SatelliteSkyView.constellationName(type)
        val country = when (type) {
            GnssStatus.CONSTELLATION_BEIDOU -> "中国"
            GnssStatus.CONSTELLATION_GPS -> "美国"
            GnssStatus.CONSTELLATION_GLONASS -> "俄罗斯"
            GnssStatus.CONSTELLATION_GALILEO -> "欧盟"
            GnssStatus.CONSTELLATION_QZSS -> "日本"
            GnssStatus.CONSTELLATION_SBAS -> "国际"
            GnssStatus.CONSTELLATION_IRNSS -> "印度"
            else -> ""
        }
        return if (country.isEmpty()) name else "$name($country)"
    }

    private fun simpleText(content: String, sizeSp: Float, color: Int): TextView = TextView(this).apply {
        text = content
        textSize = sizeSp
        setTextColor(color)
    }

    /** 信号五格条：C/N0 越高格数越多；系统没上报（<=0）显示 -- 和空条 */
    private fun formatSatLine(sat: SatItem): String {
        val bars = if (sat.cn0 > 0f) {
            val level = when {
                sat.cn0 >= 45f -> 5
                sat.cn0 >= 38f -> 4
                sat.cn0 >= 30f -> 3
                sat.cn0 >= 22f -> 2
                else -> 1
            }
            "█".repeat(level) + "░".repeat(5 - level) +
                " ${String.format(Locale.CHINA, "%.1f", sat.cn0)} dBHz"
        } else {
            "░░░░░ --"
        }
        val elev = if (sat.elevation >= 0f) "${sat.elevation.toInt()}°" else "--"
        val mark = if (sat.used) "　●参与" else ""
        return "${sat.prn}  $bars　仰角 $elev$mark"
    }
}
