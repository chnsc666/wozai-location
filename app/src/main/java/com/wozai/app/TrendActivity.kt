package com.wozai.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellIdentityNr
import android.telephony.PhoneStateListener
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import java.util.Locale

/**
 * 信号实时趋势页：长按搜星面板里的 RSRP / RSSI / RSRQ / SINR（5G 为 SS-*）进入。
 * - 主通道：小区信息回调（CellInfoListener），每次收到就记一点，带真实时刻
 * - 触发器：信号强度回调一到，就请基带重测一次小区（requestCellInfoUpdate，≥3 秒限频）
 * - 兜底：3 秒内没有小区新测量用信号强度的值补点；超过 5 秒完全没数据才读缓存
 * - 同一秒只留一个点，且小区测量通道优先，信号强度不覆盖已有点（避免同秒多点连成竖线）
 * - 窗口 90 秒，最新点贴右边界，老点向左推
 * - 只读系统真实值，读不到显示「等待信号」，不编数据
 * - 切后台不停采样，回调与定时器保留到页面真正关闭
 */
class TrendActivity : AppCompatActivity() {

    private lateinit var tvValue: TextView
    private lateinit var tvGrade: TextView
    private lateinit var tvMeta: TextView
    private lateinit var tvHint: TextView
    private lateinit var tvPause: TextView
    private lateinit var tvMin: TextView
    private lateinit var tvAvg: TextView
    private lateinit var tvMax: TextView
    private lateinit var tvCount: TextView
    private lateinit var chart: TrendChartView

    private var metric: TrendMetric = TrendMetric.RSRP
    private var subId: Int = SubscriptionManager.getDefaultDataSubscriptionId()
    private val samples = ArrayList<TrendPoint>()
    private var paused = false
    private var misses = 0
    private var lastPushAt = 0L

    /** 当前显示的小区标识（基站ID_小区ID）；小区切换后跟着换，并清空重画 */
    private var currentTag: String? = null

    /** 当前小区 PCI：与 currentTag 同一次回调里取，保证两者说的是同一个小区 */
    private var currentPci: String? = null

    private var telephonyCallback: TelephonyCallback? = null
    private var cellInfoCallback: TelephonyCallback? = null
    private var phoneStateListener: PhoneStateListener? = null
    private var callbackRegistered = false
    private var cellInfoRegistered = false

    /** 上一次拿到小区新测量的时刻；3 秒内有新值就不再拿信号强度兜底 */
    private var lastCellAt = 0L
    private var cellRequestInFlight = false
    private var lastCellRequestAt = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val mainExec = java.util.concurrent.Executor { r -> handler.post(r) }
    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            trim(now)
            // 回调正常工作时只重绘；长时间没有推送才降级读缓存
            if (now - lastPushAt > FALLBACK_MS) {
                val v = try {
                    TrendSampler.sample(this@TrendActivity, subId, metric)
                } catch (_: Exception) {
                    null
                }
                if (v != null) {
                    record(now, v, false)
                } else {
                    requestFreshMeasure()
                    misses++
                    if (misses >= MISS_LIMIT) hint("该指标本机未上报，等待中…")
                }
            }
            render()
            if (!paused) handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_trend)

        metric = TrendMetric.ofKey(intent.getStringExtra(EXTRA_METRIC))
        subId = resolveSubId(intent.getStringExtra(EXTRA_SLOT).orEmpty())

        tvValue = findViewById(R.id.tvTrendValue)
        tvGrade = findViewById(R.id.tvTrendGrade)
        tvMeta = findViewById(R.id.tvTrendMeta)
        tvHint = findViewById(R.id.tvTrendHint)
        tvPause = findViewById(R.id.btnTrendPause)
        tvMin = findViewById(R.id.tvTrendMin)
        tvAvg = findViewById(R.id.tvTrendAvg)
        tvMax = findViewById(R.id.tvTrendMax)
        tvCount = findViewById(R.id.tvTrendCount)
        chart = findViewById(R.id.trendChart)

        findViewById<View>(R.id.btnTrendBack).setOnClickListener { finish() }

        chart.metric = metric
        val rat = if (metric.isNr) "NR" else "LTE"
        val slot = intent.getStringExtra(EXTRA_SLOT).orEmpty()
        tvMeta.text = listOf(rat, metric.label, slot)
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
        findViewById<TextView>(R.id.tvTrendLegend).text = "${metric.label} 实时值"
        findViewById<TextView>(R.id.tvTrendKpiLabel).text = "${metric.label} · 当前"
        // 4G 叫 eNodeBID，5G 叫 gNodeBID：同一套取值口径，只是名字跟着制式走
        findViewById<TextView>(R.id.tvCellNodeLabel).text =
            if (metric.isNr) "gNodeBID：" else "eNodeBID："
        currentTag = intent.getStringExtra(EXTRA_CELL_TAG)
        currentPci = intent.getStringExtra(EXTRA_CELL_PCI)
        applyCellId(currentTag, currentPci)

        findViewById<TextView>(R.id.btnTrendClose).setOnClickListener { finish() }
        tvPause.setOnClickListener { togglePause() }
        findViewById<TextView>(R.id.btnTrendClear).setOnClickListener { clearSamples() }

        if (!hasPhonePermission()) {
            hint("缺少电话权限，无法读取信号")
        }
    }

    override fun onResume() {
        super.onResume()
        if (!hasPhonePermission()) return
        registerSignalCallback()
        requestFreshMeasure()
        if (!paused) startTicker()
    }

    /** 切后台不再暂停：回调与定时器继续跑，回到前台时 onResume 只会补注册、重启 ticker */
    override fun onPause() {
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tick)
        unregisterSignalCallback()
    }

    /** 默认不显示任何说明；只有权限、未上报、小区切换这类异常才临时露一行 */
    private fun hint(text: String?) {
        tvHint.text = text.orEmpty()
        tvHint.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * 标题下面那一行：左 eNodeBID、中 小区ID、右 PCI，取不到的项显示 --。
     * 三个值都来自同一次回调，小区一换就同时换，不会一半新一半旧。
     */
    private fun applyCellId(cellTag: String?, pci: String?) {
        val parts = cellTag?.split("_")
        findViewById<TextView>(R.id.tvCellNodeValue).text = parts?.getOrNull(0) ?: "--"
        findViewById<TextView>(R.id.tvCellIdValue).text = parts?.getOrNull(1) ?: "--"
        findViewById<TextView>(R.id.tvCellPciValue).text = pci ?: "--"
    }

    /**
     * 按制式取当前注册小区，算出「基站ID_小区ID」和 PCI。
     * 与采样同一口径（metric.isNr 决定看 LTE 还是 NR），保证显示和曲线说的是同一个小区。
     */
    private fun cellIdOf(cells: List<CellInfo>): Pair<String, String?>? {
        if (cells.isEmpty()) return null
        val registered = cells.filter { it.isRegistered }
        // 只认注册小区：邻区也带 RSRP，退到全部小区会把邻值串进服务小区曲线
        if (registered.isEmpty()) return null
        for (c in registered) {
            if (metric.isNr) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && c is CellInfoNr) {
                    val id = c.cellIdentity as? CellIdentityNr ?: continue
                    val nci = try {
                        id.nci
                    } catch (_: Exception) {
                        continue
                    }
                    if (nci == NA_LONG || nci <= 0L) continue
                    val pci = try {
                        id.pci
                    } catch (_: Exception) {
                        NA_INT
                    }
                    return "${nci shr 12}_${nci and 0xFFFL}" to pciText(pci, 1007)
                }
            } else {
                // CellInfoLte.getCellIdentity() 是 API 28 起才有的方法，低版本直接跳过
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && c is CellInfoLte) {
                    val id = try {
                        c.cellIdentity
                    } catch (_: Exception) {
                        continue
                    }
                    val ci = id.ci
                    if (ci == NA_INT || ci <= 0) continue
                    val pci = try {
                        id.pci
                    } catch (_: Exception) {
                        NA_INT
                    }
                    return "${ci shr 8}_${ci and 0xFF}" to pciText(pci, 503)
                }
            }
        }
        return null
    }

    /** PCI 有效范围：4G 0..503、5G 0..1007；系统无效值显示 --，不编数 */
    private fun pciText(pci: Int, max: Int): String? =
        if (pci in 0..max) pci.toString() else null

    /** 小区行跟随切换；真发生切换就把已有样本作废，从新小区重新画 */
    private fun syncCellId(cells: List<CellInfo>) {
        val (tag, pci) = cellIdOf(cells) ?: return
        if (tag == currentTag && pci == currentPci) return
        val switched = currentTag != null && tag != currentTag
        currentTag = tag
        currentPci = pci
        applyCellId(tag, pci)
        if (!switched) return
        samples.clear()
        misses = 0
        lastPushAt = 0L
        hint("已切换到新小区，重新记录")
        render()
    }

    private fun hasPhonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    /** 主动请求小区测量必须有精确定位权限，没有就只走信号强度那条 */
    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun telephonyManager(): TelephonyManager? = try {
        (getSystemService(TELEPHONY_SERVICE) as? TelephonyManager)
            ?.createForSubscriptionId(subId)
    } catch (_: Exception) {
        null
    }

    /** 注册信号强度推送：Android 12+ 用 TelephonyCallback，10/11 用 PhoneStateListener */
    private fun registerSignalCallback() {
        if (!callbackRegistered) {
            val tm = telephonyManager()
            if (tm != null) try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val cb = object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener {
                        override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                            onPushed(signalStrength)
                        }
                    }
                    tm.registerTelephonyCallback(mainExec, cb)
                    telephonyCallback = cb
                    callbackRegistered = true
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    val l = object : PhoneStateListener() {
                        override fun onSignalStrengthsChanged(signalStrength: SignalStrength?) {
                            signalStrength?.let { onPushed(it) }
                        }

                        @Suppress("DEPRECATION")
                        override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>?) {
                            onCells(cellInfo.orEmpty())
                        }
                    }
                    @Suppress("DEPRECATION")
                    var events = PhoneStateListener.LISTEN_SIGNAL_STRENGTHS
                    @Suppress("DEPRECATION")
                    if (hasFineLocation()) events = events or PhoneStateListener.LISTEN_CELL_INFO
                    @Suppress("DEPRECATION")
                    tm.listen(l, events)
                    phoneStateListener = l
                    callbackRegistered = true
                }
            } catch (_: Exception) {
                callbackRegistered = false
            }
        }
        registerCellInfoCallback()
    }

    /**
     * 小区信息推送（Android 12+）。它才是「新测量」的来源，
     * 缺精确定位权限会整段注册失败，所以单独一个回调、单独 try，不连坐信号强度那条。
     */
    private fun registerCellInfoCallback() {
        if (cellInfoRegistered) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (!hasFineLocation()) return
        val tm = telephonyManager() ?: return
        try {
            val cb = object : TelephonyCallback(), TelephonyCallback.CellInfoListener {
                override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>) {
                    onCells(cellInfo)
                }
            }
            tm.registerTelephonyCallback(mainExec, cb)
            cellInfoCallback = cb
            cellInfoRegistered = true
        } catch (_: Exception) {
            cellInfoRegistered = false
        }
    }

    private fun unregisterSignalCallback() {
        val tm = telephonyManager()
        if (callbackRegistered) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    telephonyCallback?.let { tm?.unregisterTelephonyCallback(it) }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    phoneStateListener?.let { tm?.listen(it, PhoneStateListener.LISTEN_NONE) }
                }
            } catch (_: Exception) {
            }
            telephonyCallback = null
            phoneStateListener = null
            callbackRegistered = false
        }
        if (cellInfoRegistered) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    cellInfoCallback?.let { tm?.unregisterTelephonyCallback(it) }
                }
            } catch (_: Exception) {
            }
            cellInfoCallback = null
            cellInfoRegistered = false
        }
        cellRequestInFlight = false
    }

    /**
     * 信号强度推送：系统给的可能只是缓存，所以这里主要当「触发器」——
     * 顺手请基带重测一次；3 秒内没有小区新测量才用这里的值兜底，避免两条通道来回跳。
     */
    private fun onPushed(ss: SignalStrength) {
        if (paused) return
        val now = System.currentTimeMillis()
        if (now - lastCellAt > CELL_FRESH_MS) {
            TrendSampler.fromSignalStrength(ss, metric)?.let { record(now, it, false) }
        }
        requestFreshMeasure()
    }

    /** 小区信息回调：刚测出来的值，作为主通道记点 */
    private fun onCells(cells: List<CellInfo>) {
        if (paused) return
        // 先让小区行跟上当前小区；发生切换时这里会把旧小区的点清掉
        syncCellId(cells)
        val v = TrendSampler.fromCellInfo(cells, metric) ?: return
        val now = System.currentTimeMillis()
        lastCellAt = now
        record(now, v, true)
    }

    /** 主动请求一次新的小区测量：间隔不小于 3 秒、不并发（与 SignalScope 同一口径） */
    private fun requestFreshMeasure() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (cellRequestInFlight || paused) return
        if (!hasFineLocation()) return
        val now = SystemClock.elapsedRealtime()
        if (lastCellRequestAt != 0L && now - lastCellRequestAt < CELL_REQUEST_MS) return
        val tm = telephonyManager() ?: return
        lastCellRequestAt = now
        cellRequestInFlight = true
        try {
            tm.requestCellInfoUpdate(mainExec, object : TelephonyManager.CellInfoCallback() {
                override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                    cellRequestInFlight = false
                    onCells(cellInfo)
                }

                override fun onError(errorCode: Int, detail: Throwable?) {
                    cellRequestInFlight = false
                }
            })
        } catch (_: Exception) {
            cellRequestInFlight = false
        }
    }

    /**
     * 记一个采样点：同一秒只留一个点，横坐标不会挤在一起形成竖线。
     * - 小区测量（fromCell=true）后到：保留原时刻，只把该点的值换成这次测量值；
     * - 信号强度 / 缓存兜底后到：不动已有点，避免邻区/另一通道的跳变值顶掉服务小区的值。
     */
    private fun record(now: Long, v: Float, fromCell: Boolean) {
        val lastIndex = samples.lastIndex
        if (lastIndex >= 0) {
            val last = samples[lastIndex]
            if (now - last.t < MIN_SAMPLE_GAP_MS) {
                if (fromCell) {
                    samples[lastIndex] = TrendPoint(last.t, v)
                    lastPushAt = now
                    misses = 0
                    hint(null)
                    render()
                }
                return
            }
        }
        lastPushAt = now
        samples.add(TrendPoint(now, v))
        trim(now)
        misses = 0
        hint(null)
        render()
    }

    private fun trim(now: Long) {
        val cutoff = now - WINDOW_MS
        while (samples.isNotEmpty() && samples[0].t < cutoff) samples.removeAt(0)
    }

    private fun startTicker() {
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    private fun togglePause() {
        paused = !paused
        if (paused) {
            handler.removeCallbacks(tick)
            tvPause.text = "继续"
        } else {
            tvPause.text = "暂停"
            if (hasPhonePermission()) startTicker()
        }
    }

    private fun clearSamples() {
        samples.clear()
        misses = 0
        hint(null)
        tvValue.text = "--"
        tvGrade.text = ""
        tvGrade.visibility = View.GONE
        tvCount.text = ""
        tvMin.text = "--"
        tvAvg.text = "--"
        tvMax.text = "--"
        chart.submit(emptyList())
    }

    private fun render() {
        val now = System.currentTimeMillis()
        trim(now)
        val last = samples.lastOrNull()
        if (last == null) {
            tvValue.text = "--"
            tvGrade.text = ""
            tvGrade.visibility = View.GONE
            tvCount.text = ""
            tvMin.text = "--"
            tvAvg.text = "--"
            tvMax.text = "--"
            chart.submit(emptyList(), now)
            return
        }

        setValueText(last.v)
        val g = metric.grade(last.v)
        val gradeColor = ContextCompat.getColor(this, GRADE_COLOR_IDS[g])
        tvGrade.text = TrendMetric.GRADE_LABELS[g]
        tvGrade.setTextColor(gradeColor)
        tvGrade.background = gradeChip()
        tvGrade.visibility = View.VISIBLE
        tvCount.text = "${samples.size} 个采样点"

        var mn = samples[0].v
        var mx = samples[0].v
        var sum = 0f
        for (p in samples) {
            if (p.v < mn) mn = p.v
            if (p.v > mx) mx = p.v
            sum += p.v
        }
        tvMin.text = withUnit(mn)
        tvAvg.text = withUnit(sum / samples.size)
        tvMax.text = withUnit(mx)

        chart.submit(samples, now)
    }

    private fun setValueText(v: Float) {
        val number = numText(v)
        val unit = metric.unit
        val full = "$number $unit"
        val s = SpannableString(full)
        val start = full.length - unit.length
        s.setSpan(RelativeSizeSpan(0.47f), start, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, R.color.sec_blue)), start, full.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        tvValue.text = s
    }

    private fun withUnit(v: Float): String = "${numText(v)} ${metric.unit}"

    /** 整数就显示整数，带小数保留一位，与面板口径一致 */
    private fun numText(v: Float): String {
        val r = Math.round(v * 10f) / 10f
        return if (r == r.toInt().toFloat()) r.toInt().toString()
        else String.format(Locale.US, "%.1f", r)
    }

    /** 卡1 / 卡2 → 该卡 subscriptionId；取不到就用默认数据卡，避免整页无数据 */
    private fun resolveSubId(slotLabel: String): Int {
        val fallback = SubscriptionManager.getDefaultDataSubscriptionId()
        if (slotLabel.isEmpty()) return fallback
        return try {
            val slotIndex = slotLabel.removePrefix("卡").toIntOrNull()?.minus(1) ?: return fallback
            val subs = SubscriptionManager.from(this).activeSubscriptionInfoList.orEmpty()
            subs.firstOrNull { it.simSlotIndex == slotIndex }?.subscriptionId ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    /** 五档等级色（很差 → 极好），深浅色跟随 values / values-night */
    private val GRADE_COLOR_IDS = intArrayOf(
        R.color.m3_grade_0, R.color.m3_grade_1, R.color.m3_grade_2,
        R.color.m3_grade_3, R.color.m3_grade_4
    )

    /** 等级胶囊：淡蓝卡上用白底，文字就是等级色 */
    private fun gradeChip(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = 100f
        setColor(ContextCompat.getColor(this@TrendActivity, R.color.m3_surface_container_lowest))
    }

    companion object {
        const val EXTRA_METRIC = "metric"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_CELL_TAG = "cellTag"
        const val EXTRA_CELL_PCI = "cellPci"

        private const val TICK_MS = 1000L
        private const val WINDOW_MS = 90_000L
        private const val FALLBACK_MS = 5_000L
        private const val MISS_LIMIT = 8

        /** 主动请求新测量的最小间隔，与 SignalScope 的 MIN_CELL_REQUEST_INTERVAL_MS 一致 */
        private const val CELL_REQUEST_MS = 3_000L

        /** 小区新测量距今多久以内，就不再拿信号强度兜底 */
        private const val CELL_FRESH_MS = 3_000L

        /** 同秒节流：距上一点不足 1 秒就不再新增点 */
        private const val MIN_SAMPLE_GAP_MS = 1_000L

        /** 系统「无效 ID」哨兵值，与 CellInfo.UNAVAILABLE / UNAVAILABLE_LONG 同值 */
        private const val NA_INT = Int.MAX_VALUE
        private const val NA_LONG = Long.MAX_VALUE
    }
}
