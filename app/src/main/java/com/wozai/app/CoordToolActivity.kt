package com.wozai.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 坐标小工具：
 * - 转换页：三组坐标一屏，改哪组哪组就是源，另外两组自动算出
 * - 测距页：A、B 两点，给出距离与方位
 *
 * 全部在本机计算，不联网、不上传。
 */
class CoordToolActivity : AppCompatActivity() {

    private companion object {
        const val GROUP_WGS = 0
        const val GROUP_GCJ = 1
        const val GROUP_BD = 2
        const val REQ_LOCATION = 1001
        const val CONVERT_DELAY_MS = 300L
    }

    private lateinit var tvTabConvert: TextView
    private lateinit var tvTabDistance: TextView
    private lateinit var scrollConvert: ScrollView
    private lateinit var scrollDistance: ScrollView

    private lateinit var cardWgs: LinearLayout
    private lateinit var cardGcj: LinearLayout
    private lateinit var cardBd: LinearLayout

    private lateinit var tvWgsTitle: TextView
    private lateinit var tvGcjTitle: TextView
    private lateinit var tvBdTitle: TextView
    private lateinit var tvWgsBadge: TextView
    private lateinit var tvGcjBadge: TextView
    private lateinit var tvBdBadge: TextView
    private lateinit var tvConvertTip: TextView

    private lateinit var cardGap: LinearLayout
    private lateinit var tvGapGcj: TextView
    private lateinit var tvGapBd: TextView
    private lateinit var tvGapGcjBd: TextView

    private lateinit var etWgsLat: EditText
    private lateinit var etWgsLng: EditText
    private lateinit var etGcjLat: EditText
    private lateinit var etGcjLng: EditText
    private lateinit var etBdLat: EditText
    private lateinit var etBdLng: EditText

    private lateinit var etALat: EditText
    private lateinit var etALng: EditText
    private lateinit var etBLat: EditText
    private lateinit var etBLng: EditText
    private lateinit var tvATitle: TextView
    private lateinit var tvBTitle: TextView
    private lateinit var cardA: LinearLayout
    private lateinit var cardB: LinearLayout
    private lateinit var btnCalc: TextView
    private lateinit var cardResult: LinearLayout
    private lateinit var tvDistance: TextView
    private lateinit var tvDistanceSub: TextView

    private lateinit var btnUseCurrent: TextView
    private lateinit var btnClear: TextView
    private lateinit var btnClose: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val convertTask = Runnable { doConvert() }

    /** 正在由程序回写输入框，忽略 TextWatcher，避免 A 改 B、B 又改 A */
    private var writingByCode = false

    /** 当前源：最后被输入的那一组 */
    private var sourceGroup = GROUP_WGS

    /** 当前页：false 转换，true 测距 */
    private var onDistancePage = false

    private var locateCallback: ((Double, Double) -> Unit)? = null
    private var locating = false
    private var locListener: LocationListener? = null

    private val redColor by lazy { ContextCompat.getColor(this, R.color.m3_primary) }
    private val darkColor by lazy { ContextCompat.getColor(this, R.color.m3_on_surface) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.coordtool_main)
        bindViews()
        setupTabs()
        setupInputs()
        setupBadges()
        setupLongPressMap()
        setupButtons()
        setupCardHighlight()
        setupBackPress()
        switchPage(convert = true)
    }

    private fun bindViews() {
        tvTabConvert = findViewById(R.id.tvTabConvert)
        tvTabDistance = findViewById(R.id.tvTabDistance)
        scrollConvert = findViewById(R.id.scrollConvert)
        scrollDistance = findViewById(R.id.scrollDistance)

        cardWgs = findViewById(R.id.cardWgs)
        cardGcj = findViewById(R.id.cardGcj)
        cardBd = findViewById(R.id.cardBd)
        tvWgsTitle = findViewById(R.id.tvWgsTitle)
        tvGcjTitle = findViewById(R.id.tvGcjTitle)
        tvBdTitle = findViewById(R.id.tvBdTitle)
        tvWgsBadge = findViewById(R.id.tvWgsBadge)
        tvGcjBadge = findViewById(R.id.tvGcjBadge)
        tvBdBadge = findViewById(R.id.tvBdBadge)
        tvConvertTip = findViewById(R.id.tvConvertTip)

        cardGap = findViewById(R.id.cardGap)
        tvGapGcj = findViewById(R.id.tvGapGcj)
        tvGapBd = findViewById(R.id.tvGapBd)
        tvGapGcjBd = findViewById(R.id.tvGapGcjBd)

        etWgsLat = findViewById(R.id.etWgsLat)
        etWgsLng = findViewById(R.id.etWgsLng)
        etGcjLat = findViewById(R.id.etGcjLat)
        etGcjLng = findViewById(R.id.etGcjLng)
        etBdLat = findViewById(R.id.etBdLat)
        etBdLng = findViewById(R.id.etBdLng)

        etALat = findViewById(R.id.etALat)
        etALng = findViewById(R.id.etALng)
        etBLat = findViewById(R.id.etBLat)
        etBLng = findViewById(R.id.etBLng)
        tvATitle = findViewById(R.id.tvATitle)
        tvBTitle = findViewById(R.id.tvBTitle)
        cardA = findViewById(R.id.cardA)
        cardB = findViewById(R.id.cardB)
        btnCalc = findViewById(R.id.btnCalc)
        cardResult = findViewById(R.id.cardResult)
        tvDistance = findViewById(R.id.tvDistance)
        tvDistanceSub = findViewById(R.id.tvDistanceSub)
        // 这行现在可能有两行字（方向 / 横竖分量），行距拉开一点
        tvDistanceSub.setLineSpacing(3f * resources.displayMetrics.density, 1f)

        btnUseCurrent = findViewById(R.id.btnUseCurrent)
        btnClear = findViewById(R.id.btnClear)
        btnClose = findViewById(R.id.btnClose)
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
    }

    private fun setupTabs() {
        tvTabConvert.setOnClickListener { switchPage(convert = true) }
        tvTabDistance.setOnClickListener { switchPage(convert = false) }
    }

    private fun switchPage(convert: Boolean) {
        onDistancePage = !convert
        scrollConvert.visibility = if (convert) View.VISIBLE else View.GONE
        scrollDistance.visibility = if (convert) View.GONE else View.VISIBLE

        tvTabConvert.setBackgroundResource(if (convert) R.drawable.bg_m3_seg_on else 0)
        tvTabDistance.setBackgroundResource(if (convert) 0 else R.drawable.bg_m3_seg_on)
        tvTabConvert.setTextColor(
            ContextCompat.getColor(this, if (convert) R.color.m3_on_secondary_container else R.color.m3_on_surface_variant)
        )
        tvTabDistance.setTextColor(
            ContextCompat.getColor(this, if (convert) R.color.m3_on_surface_variant else R.color.m3_on_secondary_container)
        )
        tvTabConvert.setTypeface(null, if (convert) Typeface.BOLD else Typeface.NORMAL)
        tvTabDistance.setTypeface(null, if (convert) Typeface.NORMAL else Typeface.BOLD)
    }

    private fun setupBackPress() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (onDistancePage) {
                    switchPage(convert = true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    // ---------------- 转换页 ----------------

    private fun setupInputs() {
        attachWatcher(etWgsLat, GROUP_WGS)
        attachWatcher(etWgsLng, GROUP_WGS)
        attachWatcher(etGcjLat, GROUP_GCJ)
        attachWatcher(etGcjLng, GROUP_GCJ)
        attachWatcher(etBdLat, GROUP_BD)
        attachWatcher(etBdLng, GROUP_BD)
        attachFocus(etWgsLat, GROUP_WGS)
        attachFocus(etWgsLng, GROUP_WGS)
        attachFocus(etGcjLat, GROUP_GCJ)
        attachFocus(etGcjLng, GROUP_GCJ)
        attachFocus(etBdLat, GROUP_BD)
        attachFocus(etBdLng, GROUP_BD)
        updateSourceUi()
    }

    /**
     * 光标一进到某一组的框里，这一组就算「输入」：红边和红字立刻过来，
     * 不用等真的敲了字。这样点一下空框，也能先看清自己在改哪一组。
     */
    private fun attachFocus(et: EditText, group: Int) {
        et.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && sourceGroup != group) {
                sourceGroup = group
                updateSourceUi()
            }
        }
    }

    private fun attachWatcher(et: EditText, group: Int) {
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (writingByCode) return
                if (sourceGroup != group) {
                    sourceGroup = group
                    updateSourceUi()
                }
                handler.removeCallbacks(convertTask)
                handler.postDelayed(convertTask, CONVERT_DELAY_MS)
            }
        })
    }

    private fun fieldsOf(group: Int): Pair<EditText, EditText> = when (group) {
        GROUP_GCJ -> etGcjLat to etGcjLng
        GROUP_BD -> etBdLat to etBdLng
        else -> etWgsLat to etWgsLng
    }

    /**
     * 三组坐标各一个固定色相（蓝 / 青 / 紫），切换输入源只换胶囊和文字色，不换底色。
     * 这样「哪组坐标」靠颜色辨认、「谁是输入源」靠实心胶囊辨认，两种信息不打架。
     */
    private fun updateSourceUi() {
        val cards = arrayOf(cardWgs, cardGcj, cardBd)
        val cardBg = intArrayOf(
            R.drawable.bg_m3_section_blue,
            R.drawable.bg_m3_section_teal,
            R.drawable.bg_m3_section_purple
        )
        val secColor = intArrayOf(R.color.sec_blue, R.color.sec_teal, R.color.sec_purple)
        cards.forEachIndexed { index, card -> card.setBackgroundResource(cardBg[index]) }
        for (g in GROUP_WGS..GROUP_BD) {
            val (lat, lng) = fieldsOf(g)
            val color = if (g == sourceGroup) ContextCompat.getColor(this, secColor[g]) else darkColor
            lat.setTextColor(color)
            lng.setTextColor(color)
        }
        val badges = arrayOf(tvWgsBadge, tvGcjBadge, tvBdBadge)
        badges.forEachIndexed { index, badge ->
            val isSource = index == sourceGroup
            badge.text = if (isSource) "输入源" else "结果"
            badge.setBackgroundResource(
                if (isSource) R.drawable.bg_m3_chip_primary else R.drawable.bg_m3_chip_white
            )
            badge.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (isSource) R.color.m3_on_primary else secColor[index]
                )
            )
        }
    }

    /** 点标题右侧的「输入 / 结果」，复制这一组坐标；输入框本身不受影响 */
    private fun setupBadges() {
        tvWgsBadge.setOnClickListener { copyGroup(GROUP_WGS) }
        tvGcjBadge.setOnClickListener { copyGroup(GROUP_GCJ) }
        tvBdBadge.setOnClickListener { copyGroup(GROUP_BD) }
    }

    private fun groupName(group: Int): String = when (group) {
        GROUP_GCJ -> "高德 / 腾讯坐标"
        GROUP_BD -> "百度坐标"
        else -> "原始坐标"
    }

    private fun copyGroup(group: Int) {
        val (latEt, lngEt) = fieldsOf(group)
        val lat = latEt.text.toString().trim()
        val lng = lngEt.text.toString().trim()
        if (lat.isEmpty() || lng.isEmpty()) {
            toast("这一组还没有数值")
            return
        }
        val text = "$lat, $lng"
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("坐标", text))
        toast("已复制${groupName(group)}\n$text")
    }

    private fun doConvert() {
        val (latEt, lngEt) = fieldsOf(sourceGroup)
        val latText = latEt.text.toString().trim()
        val lngText = lngEt.text.toString().trim()
        if (latText.isEmpty() || lngText.isEmpty()) {
            hideTip()
            hideGap()
            return
        }
        val lat = latText.toDoubleOrNull()
        val lng = lngText.toDoubleOrNull()
        if (lat == null || lng == null || lat < -90 || lat > 90 || lng < -180 || lng > 180) {
            showTip("纬度要在 -90 ~ 90，经度要在 -180 ~ 180")
            hideGap()
            return
        }

        if (GeoUtils.isOutOfChina(lat, lng)) {
            writeGroup(GROUP_WGS, lat, lng)
            writeGroup(GROUP_GCJ, lat, lng)
            writeGroup(GROUP_BD, lat, lng)
            showTip("境外坐标不做偏移，三组数值相同")
            updateGap()
            return
        }

        when (sourceGroup) {
            GROUP_WGS -> {
                val g = GeoUtils.wgs84ToGcj02(lat, lng)
                val b = GeoUtils.gcj02ToBd09(g.first, g.second)
                writeGroup(GROUP_GCJ, g.first, g.second)
                writeGroup(GROUP_BD, b.first, b.second)
            }
            GROUP_GCJ -> {
                val w = GeoUtils.gcj02ToWgs84(lat, lng)
                val b = GeoUtils.gcj02ToBd09(lat, lng)
                writeGroup(GROUP_WGS, w.first, w.second)
                writeGroup(GROUP_BD, b.first, b.second)
            }
            else -> {
                val g = GeoUtils.bd09ToGcj02(lat, lng)
                val w = GeoUtils.gcj02ToWgs84(g.first, g.second)
                writeGroup(GROUP_WGS, w.first, w.second)
                writeGroup(GROUP_GCJ, g.first, g.second)
            }
        }
        updateGap()
        hideTip()
    }

    /**
     * 底部三行：三套坐标两两之间的距离。
     * 都是同一个点在三套坐标系里的固有差别，跟当前从哪一组输入无关；
     * 和测距页用同一套椭球距离算法，两处数字不会打架。
     */
    private fun updateGap() {
        val wgs = readPair(etWgsLat, etWgsLng)
        val gcj = readPair(etGcjLat, etGcjLng)
        val bd = readPair(etBdLat, etBdLng)
        if (wgs == null || gcj == null || bd == null) {
            hideGap()
            return
        }
        tvGapGcj.text = gapLine(wgs, gcj)
        tvGapBd.text = gapLine(wgs, bd)
        tvGapGcjBd.text = gapLine(gcj, bd)
        cardGap.visibility = View.VISIBLE
    }

    /**
     * 一行差距：距离 + 方向，方向是「后者相对前者」的方位（八方位）。
     * 例如 gapLine(wgs, gcj) 读作「高德坐标在原始坐标的东南 360 米」。
     */
    private fun gapLine(from: Pair<Double, Double>, to: Pair<Double, Double>): String {
        val result = FloatArray(3)
        Location.distanceBetween(from.first, from.second, to.first, to.second, result)
        val meters = result[0]
        if (meters < 0.5f) return "无偏移"
        return "约 " + GeoUtils.distanceText(meters) + "（" + GeoUtils.bearingText(result[1]) + "）"
    }

    private fun distanceMeters(from: Pair<Double, Double>, to: Pair<Double, Double>): Float {
        val result = FloatArray(3)
        Location.distanceBetween(from.first, from.second, to.first, to.second, result)
        return result[0]
    }

    private fun hideGap() {
        cardGap.visibility = View.GONE
    }

    private fun writeGroup(group: Int, lat: Double, lng: Double) {
        if (group == sourceGroup) return
        val (latEt, lngEt) = fieldsOf(group)
        writingByCode = true
        latEt.setText(fmtExact(lat))
        lngEt.setText(fmtExact(lng))
        latEt.setTextColor(darkColor)
        lngEt.setTextColor(darkColor)
        writingByCode = false
    }

    /** 转换结果与定位填入：按 Double 的完整数值输出，不限制小数位数，也不用科学计数法 */
    private fun fmtExact(value: Double): String = java.math.BigDecimal.valueOf(value).toPlainString()

    private fun showTip(text: String) {
        tvConvertTip.text = text
        tvConvertTip.visibility = View.VISIBLE
    }

    private fun hideTip() {
        tvConvertTip.text = ""
        tvConvertTip.visibility = View.GONE
    }

    // ---------------- 长按标题开地图 ----------------

    /**
     * 三组标题都能长按开地图，一律用框里显示的原值，不做任何换算：
     * 原始坐标 + 高德坐标都交给高德，百度坐标交给百度。
     * 原始坐标原值直传时，高德会当成自己的坐标显示，钉的位置会偏出约 WGS↔GCJ 的距离，
     * 这正是要给人看的差别，所以打开前提示一句，免得以为定位错了。
     */
    private fun setupLongPressMap() {
        val wgsAmap: (View) -> Unit = { view ->
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val p = readPair(etWgsLat, etWgsLng)
            if (p == null) {
                toast("先填好原始坐标")
            } else {
                val gcj = readPair(etGcjLat, etGcjLng)
                val extra = if (gcj != null) {
                    "，地图上的点会偏出约 " + GeoUtils.distanceText(distanceMeters(p, gcj))
                } else {
                    ""
                }
                toast("原始坐标原样交给高德$extra")
                openAmapAt(p.first, p.second)
            }
        }
        val amap: (View) -> Unit = { view ->
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val p = readPair(etGcjLat, etGcjLng)
            if (p == null) toast("先填好 GCJ-02 这组坐标") else openAmapAt(p.first, p.second)
        }
        val bmap: (View) -> Unit = { view ->
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val p = readPair(etBdLat, etBdLng)
            if (p == null) toast("先填好 BD-09 这组坐标") else openBaiduAt(p.first, p.second)
        }
        tvWgsTitle.setOnLongClickListener { wgsAmap(it); true }
        cardWgs.setOnLongClickListener { wgsAmap(it); true }
        tvGcjTitle.setOnLongClickListener { amap(it); true }
        cardGcj.setOnLongClickListener { amap(it); true }
        tvBdTitle.setOnLongClickListener { bmap(it); true }
        cardBd.setOnLongClickListener { bmap(it); true }

        // 测距页 A/B：只给标题文字挂长按，卡片其余区域不响应
        val askAmap: (View, EditText, EditText) -> Unit = { view, latEt, lngEt ->
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val p = readPair(latEt, lngEt)
            if (p == null) {
                toast("先填好这一点的经纬度")
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("是否转换到高德坐标？")
                    .setMessage(fmtPairRaw(p.first, p.second))
                    .setNegativeButton("否，直接打开") { _, _ -> openAmapAt(p.first, p.second) }
                    .setPositiveButton("是，转换打开") { _, _ ->
                        val (gLat, gLng) = GeoUtils.wgs84ToGcj02(p.first, p.second)
                        openAmapAt(gLat, gLng)
                    }
                    .show()
            }
        }
        tvATitle.setOnLongClickListener { askAmap(it, etALat, etALng); true }
        tvBTitle.setOnLongClickListener { askAmap(it, etBLat, etBLng); true }
    }

    private fun openAmapAt(lat: Double, lng: Double) {
        val pos = fmtPairRaw(lat, lng)
        val appUri = Uri.parse(
            "androidamap://viewMap?sourceApplication=coordtool&poiname=%E5%9D%90%E6%A0%87&lat=$lat&lon=$lng&dev=0"
        )
        try {
            startActivity(Intent(Intent.ACTION_VIEW, appUri).setPackage("com.autonavi.minimap"))
            return
        } catch (_: Exception) {
            // 没装高德地图，退到网页版
        }
        val web = Uri.parse("https://uri.amap.com/marker?position=$pos&name=坐标&coordinate=gaode&callnative=1")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, web))
        } catch (_: Exception) {
            toast("没有可用的浏览器")
        }
    }

    private fun openBaiduAt(lat: Double, lng: Double) {
        val pos = fmtPairRaw(lat, lng)
        val appUri = Uri.parse(
            "baidumap://map/marker?location=$pos&title=%E5%9D%90%E6%A0%87&content=%E5%9D%90%E6%A0%87&coord_type=bd09ll&src=coordtool"
        )
        try {
            startActivity(Intent(Intent.ACTION_VIEW, appUri).setPackage("com.baidu.BaiduMap"))
            return
        } catch (_: Exception) {
            // 没装百度地图，退到网页版
        }
        val web = Uri.parse(
            "https://api.map.baidu.com/marker?location=$pos&title=坐标&content=坐标&output=html&coord_type=bd09ll&src=coordtool"
        )
        try {
            startActivity(Intent(Intent.ACTION_VIEW, web))
        } catch (_: Exception) {
            toast("没有可用的浏览器")
        }
    }

    /** 三组标题长按开地图：坐标按 Double 原值直接拼，不截位 */
    private fun fmtPairRaw(lat: Double, lng: Double): String = "$lat,$lng"

    // ---------------- 测距页 ----------------

    private fun setupButtons() {
        btnCalc.setOnClickListener { calcDistance() }
        btnUseCurrent.setOnClickListener { useCurrentLocation() }
        btnClear.setOnClickListener { clearCurrentPage() }
        // 关闭这一页，回到「我在哪」主界面
        btnClose.setOnClickListener { finish() }
    }

    /**
     * 红边跟着当前输入的那一组的卡片走：焦点在 A 的任意一格就亮 A，
     * 在 B 的任意一格就亮 B；焦点离开时保持最后一次的位置，不会两卡同时亮。
     */
    private fun setupCardHighlight() {
        for ((et, card) in listOf(
            etALat to cardA, etALng to cardA,
            etBLat to cardB, etBLng to cardB
        )) {
            et.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) highlightCard(card)
            }
        }
    }

    private fun highlightCard(target: LinearLayout) {
        cardA.setBackgroundResource(
            if (target === cardA) R.drawable.bg_m3_card_source else R.drawable.bg_m3_card
        )
        cardB.setBackgroundResource(
            if (target === cardB) R.drawable.bg_m3_card_source else R.drawable.bg_m3_card
        )
    }

    private fun calcDistance() {
        val a = readPair(etALat, etALng)
        val b = readPair(etBLat, etBLng)
        if (a == null) {
            toast("先填好 A 点的纬度和经度")
            return
        }
        if (b == null) {
            toast("先填好 B 点的纬度和经度")
            return
        }
        val results = FloatArray(3)
        Location.distanceBetween(a.first, a.second, b.first, b.second, results)
        val meters = results[0]
        // results[1] 是起点出发的方位角，results[2] 是终点处的方位角；
        // 说「从 A 看 B 在什么方向」要用前者，远距离时两者能差出好几度。
        val bearing = results[1]

        if (meters < 0.5f) {
            tvDistance.text = "两点相同"
            tvDistanceSub.text = "距离 0 米，方位角无意义"
        } else {
            tvDistance.text = GeoUtils.distanceText(meters)
            // 第一行说方向（方位角 + 八方位），第二行说横竖各偏了多少
            val head = String.format(
                Locale.US,
                "方位角 %d 度 · %s方向",
                ((bearing % 360f + 360f) % 360f).roundToInt(),
                GeoUtils.bearingText(bearing)
            )
            val parts = offsetParts(a, b)
            if (parts.isEmpty()) {
                tvDistanceSub.text = head
            } else {
                val text = head + "\n" + parts
                val ss = SpannableString(text)
                ss.setSpan(
                    ForegroundColorSpan(ContextCompat.getColor(this, R.color.m3_on_surface)),
                    head.length + 1,
                    text.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                tvDistanceSub.text = ss
            }
        }
        cardResult.visibility = View.VISIBLE
    }

    /**
     * B 相对 A 的横竖分量，写成「向东 845 米 · 向北 425 米」。
     * 这两段是同一个位移在两个方向上的投影，不是先往东再往北的两段路；
     * 某个方向几乎为 0（正南正北、正东正西）时只保留有值的那一段。
     */
    private fun offsetParts(a: Pair<Double, Double>, b: Pair<Double, Double>): String {
        val dNorth = (b.first - a.first) * 111320.0
        val dEast = (b.second - a.second) * 111320.0 * Math.cos(Math.toRadians(a.first))
        val north = Math.round(Math.abs(dNorth))
        val east = Math.round(Math.abs(dEast))
        val parts = ArrayList<String>(2)
        if (east > 0) parts.add((if (dEast >= 0) "向东 " else "向西 ") + east + " 米")
        if (north > 0) parts.add((if (dNorth >= 0) "向北 " else "向南 ") + north + " 米")
        return parts.joinToString(" · ")
    }

    private fun useCurrentLocation() {
        if (locating) {
            toast("正在定位，请稍等")
            return
        }
        locateOnce { lat, lng ->
            if (onDistancePage) {
                writingByCode = true
                etALat.setText(fmtExact(lat))
                etALng.setText(fmtExact(lng))
                writingByCode = false
                etALat.setTextColor(redColor)
                etALng.setTextColor(redColor)
                highlightCard(cardA)
                cardResult.visibility = View.GONE
            } else {
                sourceGroup = GROUP_WGS
                updateSourceUi()
                writingByCode = true
                etWgsLat.setText(fmtExact(lat))
                etWgsLng.setText(fmtExact(lng))
                writingByCode = false
                updateSourceUi()
                doConvert()
            }
        }
    }

    /**
     * 取一次当前位置：先给 10 分钟内的已知点，让界面立刻有反应，
     * 随后等系统上报的新点覆盖它；12 秒拿不到新点就停。
     */
    @SuppressLint("MissingPermission")
    private fun locateOnce(onResult: (Double, Double) -> Unit) {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED) {
            locateCallback = onResult
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                REQ_LOCATION
            )
            return
        }

        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        val providers = try {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { manager.isProviderEnabled(it) }
        } catch (_: Exception) {
            emptyList()
        }
        if (providers.isEmpty()) {
            toast("手机的「定位服务」没打开，请先在设置里打开")
            return
        }

        locating = true
        toast("正在定位…")

        val candidates = providers.mapNotNull { provider ->
            try {
                manager.getLastKnownLocation(provider)
            } catch (_: Exception) {
                null
            }
        }
        val newest = candidates.maxByOrNull { it.time }
        var freshEnough = false
        if (newest != null && System.currentTimeMillis() - newest.time < 10 * 60 * 1000L) {
            freshEnough = true
            onResult(newest.latitude, newest.longitude)
        }

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                finishLocate(manager, this)
                onResult(location.latitude, location.longitude)
            }

            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        locListener = listener
        try {
            for (provider in providers) {
                manager.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper())
            }
        } catch (_: Exception) {
            // 权限或 provider 异常时不影响已填入的旧点
        }

        handler.postDelayed({
            if (locating) {
                finishLocate(manager, listener)
                if (!freshEnough) toast("定位超时，可以手动输入经纬度")
            }
        }, 12_000L)
    }

    private fun finishLocate(manager: LocationManager, listener: LocationListener) {
        if (!locating) return
        locating = false
        try {
            manager.removeUpdates(listener)
        } catch (_: Exception) {
            // 忽略
        }
        locListener = null
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_LOCATION) return
        val callback = locateCallback
        locateCallback = null
        val granted = grantResults.isNotEmpty() && grantResults.any { it == PackageManager.PERMISSION_GRANTED }
        if (granted && callback != null) {
            locateOnce(callback)
        } else {
            toast("没开定位权限，可以手动输入经纬度")
        }
    }

    // ---------------- 清空 ----------------

    private fun clearCurrentPage() {
        handler.removeCallbacks(convertTask)
        if (onDistancePage) {
            clearFields(listOf(etALat, etALng, etBLat, etBLng))
            // 测距页四格都是输入，清空后仍是红字，和转换页的输入态一致
            for (et in listOf(etALat, etALng, etBLat, etBLng)) et.setTextColor(redColor)
            cardResult.visibility = View.GONE
        } else {
            clearFields(listOf(etWgsLat, etWgsLng, etGcjLat, etGcjLng, etBdLat, etBdLng))
            sourceGroup = GROUP_WGS
            updateSourceUi()
            hideTip()
            hideGap()
        }
    }

    private fun clearFields(fields: List<EditText>) {
        writingByCode = true
        fields.forEach { it.setText("") }
        writingByCode = false
    }

    // ---------------- 公共 ----------------

    private fun readPair(latEt: EditText, lngEt: EditText): Pair<Double, Double>? {
        val lat = latEt.text.toString().trim().toDoubleOrNull() ?: return null
        val lng = lngEt.text.toString().trim().toDoubleOrNull() ?: return null
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) return null
        return lat to lng
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        val manager = getSystemService(LOCATION_SERVICE) as? LocationManager
        val listener = locListener
        if (manager != null && listener != null) {
            try {
                manager.removeUpdates(listener)
            } catch (_: Exception) {
                // 忽略
            }
        }
        locListener = null
        locating = false
    }
}
