package com.wozai.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlin.math.min

/**
 * 基站信息页（v0.9.70 起由弹窗改为独立页面）。
 *
 * 页面打开后每 2 秒请基带重测一次（基带限频 3 秒，实际约 4 秒一轮）：
 * 小区 ID 没变只换「信号质量」这一块，滚动位置不动；变了整页重建并回到顶部。
 * 切后台（onPause）即停，回来（onResume）继续。
 *
 * 唯一出口是底部「关闭」（或系统返回键）：关掉本页回到主界面。
 * 长按任一信号指标进「实时趋势图」时，本页先关闭。
 */
class CellInfoActivity : AppCompatActivity() {

    private lateinit var tabs: LinearLayout
    private lateinit var fields: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var permNote: TextView

    private val details = mutableListOf<CellDetail>()
    private var selIndex = 0
    private var signalBlock: LinearLayout? = null
    private var cellKey: String? = null
    private var requestInFlight = false
    private var lastRequestAt = 0L

    private val loopHandler = Handler(Looper.getMainLooper())
    private var loopRunning = false

    private val loop = object : Runnable {
        override fun run() {
            requestRefresh()
            if (loopRunning) loopHandler.postDelayed(this, REFRESH_MS)
        }
    }

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cell_info)
        tabs = findViewById(R.id.cellTabs)
        fields = findViewById(R.id.cellFields)
        scroll = findViewById(R.id.cellScroll)
        permNote = findViewById(R.id.tvCellPermNote)

        findViewById<View>(R.id.btnCloseCell).setOnClickListener { finish() }
        findViewById<View>(R.id.btnBackCell).setOnClickListener { finish() }

        details.addAll(CellDetailReader.readAll(this))
        if (details.isEmpty()) {
            fields.addView(
                simpleText(
                    "读不到 SIM 信息，请确认已插入 SIM 卡并允许「电话」权限",
                    14f, ContextCompat.getColor(this, R.color.m3_on_surface_variant)
                ).apply { setPadding(0, dp(14), 0, 0) }
            )
            return
        }

        // 卡的切换标签
        details.forEachIndexed { idx, d ->
            val tab = TextView(this).apply {
                text = d.slotLabel
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(
                        this@CellInfoActivity,
                        if (idx == 0) R.color.m3_on_secondary_container else R.color.m3_on_surface_variant
                    )
                )
                typeface = Typeface.create(Typeface.DEFAULT, if (idx == 0) Typeface.BOLD else Typeface.NORMAL)
                gravity = Gravity.CENTER
                background = if (idx == 0) {
                    ContextCompat.getDrawable(this@CellInfoActivity, R.drawable.bg_m3_seg_on)
                } else null
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            // 长按卡标签：复制该卡下全部信息
            val copiedText = cellAllCopyText(d)
            tab.isLongClickable = true
            tab.setOnLongClickListener {
                val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("基站信息", copiedText))
                bigToast("已复制：${d.slotLabel}全部信息")
                true // 消费长按，避免误触切换卡
            }
            tabs.addView(tab)
        }
        render(0)
        for (i in details.indices) {
            tabs.getChildAt(i).setOnClickListener {
                render(i)
                // 切卡后立刻取一次新测量，不用等下一轮定时
                lastRequestAt = 0L
                requestRefresh()
            }
        }

        if (!hasFineLocation()) permNote.visibility = View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        if (details.isEmpty()) return
        loopRunning = true
        loopHandler.post(loop)
    }

    override fun onPause() {
        super.onPause()
        loopRunning = false
        loopHandler.removeCallbacksAndMessages(null)
    }

    /** 精确定位权限：没有它 requestCellInfoUpdate 会被系统拒绝，只能读缓存 */
    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** 卡1 / 卡2 → 该卡 subscriptionId；取不到用默认数据卡 */
    private fun subIdOfSlot(slotLabel: String): Int {
        val fallback = SubscriptionManager.getDefaultDataSubscriptionId()
        return try {
            val slot = slotLabel.removePrefix("卡").toIntOrNull()?.minus(1) ?: return fallback
            SubscriptionManager.from(this).activeSubscriptionInfoList.orEmpty()
                .firstOrNull { it.simSlotIndex == slot }?.subscriptionId ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    /** 小区唯一标识：4G 用 ECI、5G 用 NCI，用于判断是否切换小区 */
    private fun cellKeyOf(d: CellDetail): String? = d.nci ?: d.ci

    /** 基站ID_小区ID：任一缺失就返回 null，标题右侧整段不显示 */
    private fun cellTagOf(baseId: String?, cellId: String?): String? =
        if (baseId != null && cellId != null) "${baseId}_${cellId}" else null

    /** 信号质量块：单独抽出来，小区没变时可以整块换掉而不重建整页 */
    private fun signalSection(d: CellDetail): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (d.rat == "5G") {
            val blk = sectionBlock(R.color.sec_purple, "信号质量 · 5G", hint = "长按格子看趋势")
            blk.addView(fieldGrid(
                "SS-RSRP" to d.ssRsrp, "SS-RSRQ" to d.ssRsrq, "SS-SINR" to d.ssSinr,
                "CSI-RSRP" to d.csiRsrp, "CSI-RSRQ" to d.csiRsrq, "CSI-SINR" to d.csiSinr,
                gradeOn = setOf("SS-RSRP"),
                trendOn = mapOf(
                    "SS-RSRP" to TrendTarget(TrendMetric.SS_RSRP, d.slotLabel, cellTagOf(d.gnodebId, d.cellId), d.pci),
                    "SS-RSRQ" to TrendTarget(TrendMetric.SS_RSRQ, d.slotLabel, cellTagOf(d.gnodebId, d.cellId), d.pci),
                    "SS-SINR" to TrendTarget(TrendMetric.SS_SINR, d.slotLabel, cellTagOf(d.gnodebId, d.cellId), d.pci)
                ),
                labelColor = R.color.sec_purple
            ))
            box.addView(blk)
        } else {
            val blk = sectionBlock(R.color.sec_purple, "信号质量 · 4G", hint = "长按格子看趋势")
            blk.addView(fieldGrid(
                "RSRP" to d.rsrp, "RSRQ" to d.rsrq, "RSSI" to d.rssi,
                "SINR" to d.sinr, "TA" to d.ta, "CQI" to d.cqi,
                gradeOn = setOf("RSRP"),
                trendOn = mapOf(
                    "RSRP" to TrendTarget(TrendMetric.RSRP, d.slotLabel, cellTagOf(d.enodebId, d.cellId), d.pci),
                    "RSRQ" to TrendTarget(TrendMetric.RSRQ, d.slotLabel, cellTagOf(d.enodebId, d.cellId), d.pci),
                    "RSSI" to TrendTarget(TrendMetric.RSSI, d.slotLabel, cellTagOf(d.enodebId, d.cellId), d.pci),
                    "SINR" to TrendTarget(TrendMetric.SINR, d.slotLabel, cellTagOf(d.enodebId, d.cellId), d.pci)
                ),
                labelColor = R.color.sec_purple
            ))
            box.addView(blk)
        }
        return box
    }

    /** 当前小区块 */
    private fun cellSection(d: CellDetail): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (d.rat == "5G") {
            val cellFields = listOf(
                "小区PLMN" to d.cellPlmn,
                "PCI" to d.pci, "TAC" to d.tac,
                "NCI" to d.nci, "gNodeB ID" to d.gnodebId,
                "小区ID" to d.cellId, "NRARFCN" to d.nrarfcn,
                "频段" to d.band, "参考频率" to d.channelFreq,
                "SSB频域位置" to d.ssbGscn
            )
            val copyPairs = cellFields.toMutableList()
            if (d.ipv4 != null || d.ipv6 != null) {
                copyPairs.add("IPv4" to d.ipv4)
                copyPairs.add("IPv6" to d.ipv6)
            }
            val blk = sectionBlock(
                R.color.sec_teal, "当前小区 · 5G",
                cellCopyText("当前小区 · 5G", copyPairs), "长按标题可复制"
            )
            blk.addView(fieldGrid(
                *cellFields.toTypedArray(), copyable = true,
                notes = mapOf("参考频率" to "由频点推导", "SSB频域位置" to "由频点推导"),
                labelColor = R.color.sec_teal
            ))
            if (d.ipv4 != null || d.ipv6 != null) {
                blk.addView(ipRow("IPv4", d.ipv4, R.color.sec_teal))
                blk.addView(ipRow("IPv6", d.ipv6, R.color.sec_teal))
            }
            box.addView(blk)
        } else {
            val bandBandwidth = listOfNotNull(d.band, d.bandwidth).joinToString(" / ").ifEmpty { null }
            val cellFields = listOf(
                "小区PLMN" to d.cellPlmn,
                "PCI" to d.pci, "TAC" to d.tac,
                "ECI" to d.ci, "eNodeB ID" to d.enodebId,
                "小区ID" to d.cellId, "EARFCN" to d.earfcn,
                "频段/带宽" to bandBandwidth, "下行频率" to d.channelFreq
            )
            val copyPairs = cellFields.toMutableList()
            if (d.ipv4 != null || d.ipv6 != null) {
                copyPairs.add("IPv4" to d.ipv4)
                copyPairs.add("IPv6" to d.ipv6)
            }
            val blk = sectionBlock(
                R.color.sec_teal, "当前小区 · 4G",
                cellCopyText("当前小区 · 4G", copyPairs), "长按标题可复制"
            )
            blk.addView(fieldGrid(
                *cellFields.toTypedArray(), copyable = true,
                notes = mapOf("下行频率" to "由频点推导"),
                labelColor = R.color.sec_teal
            ))
            if (d.ipv4 != null || d.ipv6 != null) {
                blk.addView(ipRow("IPv4", d.ipv4, R.color.sec_teal))
                blk.addView(ipRow("IPv6", d.ipv6, R.color.sec_teal))
            }
            box.addView(blk)
        }
        return box
    }

    /** 整页重建：切卡、小区切换时用 */
    private fun render(index: Int) {
        if (index !in details.indices) return
        selIndex = index
        for (i in 0 until tabs.childCount) {
            val t = tabs.getChildAt(i) as? TextView ?: continue
            val on = i == index
            t.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (on) R.color.m3_on_secondary_container else R.color.m3_on_surface_variant
                )
            )
            t.typeface = Typeface.create(Typeface.DEFAULT, if (on) Typeface.BOLD else Typeface.NORMAL)
            t.background = if (on) {
                ContextCompat.getDrawable(this, R.drawable.bg_m3_seg_on)
            } else null
        }
        fields.removeAllViews()
        val d = details[index]
        val ratLabel = when (d.rat) {
            "5G" -> "NR"
            "4G" -> "LTE"
            else -> d.rat
        }
        val simBlock = sectionBlock(
            R.color.sec_blue, "SIM 信息 · ${d.slotLabel}", hint = "长按卡标签可复制全部"
        )
        simBlock.addView(fieldGrid(
            "运营商" to d.operator,
            "PLMN" to d.plmn,
            "漫游" to d.roaming,
            "制式" to ratLabel,
            labelColor = R.color.sec_blue
        ))
        fields.addView(simBlock)
        fields.addView(cellSection(d))
        val sig = signalSection(d)
        signalBlock = sig
        fields.addView(sig)
        cellKey = cellKeyOf(d)
    }

    /** 拿到一轮新读数：小区没变只换信号质量块（滚动位置不动），变了整页重建并回到顶部 */
    private fun applyFresh(fresh: CellDetail) {
        val before = cellKey
        val after = cellKeyOf(fresh)
        if (selIndex !in details.indices) return
        details[selIndex] = fresh
        if (before != null && after != null && before != after) {
            render(selIndex)
            scroll.scrollTo(0, 0)
            return
        }
        cellKey = after ?: before
        val old = signalBlock
        val idx = if (old != null) fields.indexOfChild(old) else -1
        val nb = signalSection(fresh)
        if (idx >= 0) {
            fields.removeViewAt(idx)
            fields.addView(nb, idx)
        } else {
            fields.addView(nb)
        }
        signalBlock = nb
    }

    /** cells 为空表示这次没拿到新测量，退回读缓存 */
    private fun refreshFrom(cells: List<CellInfo>?) {
        val d = details.getOrNull(selIndex) ?: return
        val fresh = CellDetailReader.readSlot(this, d.slotLabel, cells) ?: return
        applyFresh(fresh)
    }

    /** 请基带重测一次：最低 3 秒一次、不并发；没精确定位权限就只读缓存 */
    private fun requestRefresh() {
        if (requestInFlight || isFinishing || isDestroyed) return
        val d = details.getOrNull(selIndex) ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !hasFineLocation()) {
            refreshFrom(null)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lastRequestAt != 0L && now - lastRequestAt < 3000L) return
        lastRequestAt = now
        val tm = try {
            (getSystemService(TELEPHONY_SERVICE) as TelephonyManager)
                .createForSubscriptionId(subIdOfSlot(d.slotLabel))
        } catch (_: Exception) {
            null
        }
        if (tm == null) {
            refreshFrom(null)
            return
        }
        requestInFlight = true
        try {
            tm.requestCellInfoUpdate(
                ContextCompat.getMainExecutor(this),
                object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                        requestInFlight = false
                        if (!isFinishing && !isDestroyed) refreshFrom(cellInfo)
                    }

                    override fun onError(errorCode: Int, detail: Throwable?) {
                        requestInFlight = false
                        if (!isFinishing && !isDestroyed) refreshFrom(null)
                    }
                }
            )
        } catch (_: Exception) {
            requestInFlight = false
            refreshFrom(null)
        }
    }

    // ---------------- 视图构造 ----------------

    /**
     * 分区容器（方案 A：薄色分层）——淡色底 + 14dp 圆角，标题行带同色小图标和右侧操作提示。
     * 返回的容器里由调用方继续 addView 数据网格，这样「只有容器上色、数据块保持白底」。
     * copyText 非空时标题行可长按，复制这一块的全部内容。
     */
    private fun sectionBlock(
        sec: Int,
        text: String,
        copyText: String? = null,
        hint: String? = null
    ): LinearLayout {
        val ctx = this
        val secColor = ContextCompat.getColor(ctx, sec)
        val bgRes = when (sec) {
            R.color.sec_teal -> R.drawable.bg_m3_section_teal
            R.color.sec_purple -> R.drawable.bg_m3_section_purple
            else -> R.drawable.bg_m3_section_blue
        }
        val iconRes = when (sec) {
            R.color.sec_teal -> R.drawable.ic_sec_cell
            R.color.sec_purple -> R.drawable.ic_sec_signal
            else -> R.drawable.ic_sec_sim
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(ctx, bgRes)
            setPadding(dp(8), dp(6), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(7))
            if (copyText != null) {
                isLongClickable = true
                setOnLongClickListener {
                    val cb = ctx.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText("小区信息", copyText))
                    bigToast("已复制：当前小区全部信息")
                    true
                }
            }
        }
        head.addView(ImageView(ctx).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(secColor)
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_m3_icon_chip)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        })
        head.addView(TextView(ctx).apply {
            this.text = text
            textSize = 11f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(secColor)
            letterSpacing = 0.02f
            setPadding(dp(7), 0, 0, 0)
        })
        if (hint != null) {
            head.addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
            head.addView(TextView(ctx).apply {
                this.text = hint
                textSize = 10f
                setTextColor(ContextCompat.getColor(ctx, R.color.m3_on_surface_variant))
            })
        }
        box.addView(head)
        return box
    }

    /** 组装「当前小区」标题长按复制用的完整文本 */
    private fun cellCopyText(title: String, pairs: List<Pair<String, String?>>): String =
        buildString {
            append(title).append('\n')
            pairs.forEach { (label, value) -> append(label).append(": ").append(value ?: "--").append('\n') }
        }.trimEnd()

    /** 组装单张卡的全部信息（SIM 信息 + 当前小区 + IP + 信号质量） */
    private fun cellAllCopyText(d: CellDetail): String = buildString {
        append(d.slotLabel).append(" · 全部信息\n\n")
        val ratLabel = when (d.rat) {
            "5G" -> "NR"
            "4G" -> "LTE"
            else -> d.rat ?: "--"
        }
        append("SIM 信息\n")
        append("运营商: ").append(d.operator).append('\n')
        append("PLMN: ").append(d.plmn ?: "--").append('\n')
        append("漫游: ").append(d.roaming ?: "--").append('\n')
        append("制式: ").append(ratLabel).append("\n\n")
        if (d.rat == "5G") {
            append("当前小区 · 5G\n")
            append("小区PLMN: ").append(d.cellPlmn ?: "--").append('\n')
            append("PCI: ").append(d.pci ?: "--").append('\n')
            append("TAC: ").append(d.tac ?: "--").append('\n')
            append("NCI: ").append(d.nci ?: "--").append('\n')
            append("gNodeB ID: ").append(d.gnodebId ?: "--").append('\n')
            append("小区ID: ").append(d.cellId ?: "--").append('\n')
            append("NRARFCN: ").append(d.nrarfcn ?: "--").append('\n')
            append("频段: ").append(d.band ?: "--").append('\n')
            append("参考频率: ").append(d.channelFreq ?: "--").append('\n')
            append("SSB频域位置: ").append(d.ssbGscn ?: "--").append('\n')
            if (d.ipv4 != null || d.ipv6 != null) {
                append("IPv4: ").append(d.ipv4 ?: "--").append('\n')
                append("IPv6: ").append(d.ipv6 ?: "--").append('\n')
            }
            append("\n信号质量 · 5G\n")
            append("SS-RSRP: ").append(d.ssRsrp ?: "--").append('\n')
            append("SS-RSRQ: ").append(d.ssRsrq ?: "--").append('\n')
            append("SS-SINR: ").append(d.ssSinr ?: "--").append('\n')
            append("CSI-RSRP: ").append(d.csiRsrp ?: "--").append('\n')
            append("CSI-RSRQ: ").append(d.csiRsrq ?: "--").append('\n')
            append("CSI-SINR: ").append(d.csiSinr ?: "--").append('\n')
        } else {
            append("当前小区 · 4G\n")
            append("小区PLMN: ").append(d.cellPlmn ?: "--").append('\n')
            append("PCI: ").append(d.pci ?: "--").append('\n')
            append("TAC: ").append(d.tac ?: "--").append('\n')
            append("ECI: ").append(d.ci ?: "--").append('\n')
            append("eNodeB ID: ").append(d.enodebId ?: "--").append('\n')
            append("小区ID: ").append(d.cellId ?: "--").append('\n')
            append("EARFCN: ").append(d.earfcn ?: "--").append('\n')
            append("频段/带宽: ").append(
                listOfNotNull(d.band, d.bandwidth).joinToString(" / ").ifEmpty { "--" }
            ).append('\n')
            append("下行频率: ").append(d.channelFreq ?: "--").append('\n')
            if (d.ipv4 != null || d.ipv6 != null) {
                append("IPv4: ").append(d.ipv4 ?: "--").append('\n')
                append("IPv6: ").append(d.ipv6 ?: "--").append('\n')
            }
            append("\n信号质量 · 4G\n")
            append("RSRP: ").append(d.rsrp ?: "--").append('\n')
            append("RSRQ: ").append(d.rsrq ?: "--").append('\n')
            append("RSSI: ").append(d.rssi ?: "--").append('\n')
            append("SINR: ").append(d.sinr ?: "--").append('\n')
            append("TA: ").append(d.ta ?: "--").append('\n')
            append("CQI: ").append(d.cqi ?: "--").append('\n')
        }
    }.trimEnd()

    /** RSRP / SS-RSRP 等级评价（dBm），只做显示，不进入复制文本 */
    private fun rsrpGrade(raw: String?): Pair<String, Int>? {
        val dbm = raw?.substringBefore(" ")?.toDoubleOrNull() ?: return null
        return when {
            dbm >= -80.0 -> "极好" to color(R.color.m3_grade_4)
            dbm >= -90.0 -> "良好" to color(R.color.m3_grade_3)
            dbm >= -100.0 -> "一般" to color(R.color.m3_grade_2)
            dbm >= -110.0 -> "较差" to color(R.color.m3_grade_1)
            else -> "很差" to color(R.color.m3_grade_0)
        }
    }

    /**
     * 两列网格：值为 null 显示 --（不填假数字）；copyable=true 时长按该格复制「标签 值」。
     * 信号质量格子长按 → 该指标的实时趋势页（本页随即关闭）。
     */
    private fun fieldGrid(
        vararg pairs: Pair<String, String?>,
        copyable: Boolean = false,
        notes: Map<String, String> = emptyMap(),
        gradeOn: Set<String> = emptySet(),
        trendOn: Map<String, TrendTarget> = emptyMap(),
        labelColor: Int = R.color.m3_on_surface_variant
    ): LinearLayout {
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val ctx = this
        pairs.toList().chunked(2).forEach { row ->
            val rowLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(7) }
            }
            row.forEach { (label, value) ->
                val cell = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ContextCompat.getDrawable(ctx, R.drawable.bg_m3_tile)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { if (rowLayout.childCount > 0) setMargins(dp(7), 0, 0, 0) }
                    setPadding(dp(12), dp(8), dp(12), dp(9))
                    if (copyable) {
                        isLongClickable = true
                        setOnLongClickListener {
                            val text = "$label: ${value ?: "--"}"
                            val cb = ctx.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("小区信息", text))
                            bigToast("已复制：$text")
                            true
                        }
                    }
                    trendOn[label]?.let { target ->
                        isLongClickable = true
                        setOnLongClickListener {
                            startActivity(
                                Intent(ctx, TrendActivity::class.java)
                                    .putExtra(TrendActivity.EXTRA_METRIC, target.metric.key)
                                    .putExtra(TrendActivity.EXTRA_SLOT, target.slotLabel)
                                    .putExtra(TrendActivity.EXTRA_CELL_TAG, target.cellTag)
                                    .putExtra(TrendActivity.EXTRA_CELL_PCI, target.pci)
                            )
                            // 进趋势页后本页关闭：栈里只留主界面 + 趋势页
                            finish()
                            true
                        }
                    }
                }
                cell.addView(TextView(ctx).apply {
                    this.text = label
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(ctx, labelColor))
                })
                val grade = if (label in gradeOn) rsrpGrade(value) else null
                if (grade != null) {
                    val valueRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.BOTTOM
                    }
                    valueRow.addView(TextView(ctx).apply {
                        this.text = value
                        textSize = 14f
                        typeface = Typeface.MONOSPACE
                        setTextColor(ContextCompat.getColor(ctx, R.color.m3_on_surface))
                    })
                    valueRow.addView(TextView(ctx).apply {
                        this.text = grade.first
                        textSize = 10f
                        setTextColor(grade.second)
                        setPadding(dp(6), 0, 0, dp(1))
                    })
                    cell.addView(valueRow)
                } else {
                    cell.addView(TextView(ctx).apply {
                        this.text = value ?: "--"
                        textSize = 14f
                        typeface = Typeface.MONOSPACE
                        setTextColor(
                            ContextCompat.getColor(
                                ctx,
                                if (value == null) R.color.m3_outline else R.color.m3_on_surface
                            )
                        )
                    })
                }
                val note = notes[label]
                if (value != null && note != null) {
                    cell.addView(TextView(ctx).apply {
                        this.text = note
                        textSize = 9.5f
                        setTextColor(ContextCompat.getColor(ctx, R.color.m3_on_surface_variant))
                        setPadding(0, dp(2), 0, 0)
                    })
                }
                rowLayout.addView(cell)
            }
            // 奇数个字段时补一个等宽占位，让最后一格只占左半行
            if (row.size == 1) {
                rowLayout.addView(View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { setMargins(dp(7), 0, 0, 0) }
                })
            }
            grid.addView(rowLayout)
        }
        return grid
    }

    /**
     * IP 行：左标签、右侧地址。IPv4 居中；
     * IPv6 放得下就一行靠左，放不下才拆前 4 段 / 后 4 段两行居中。长按复制原始地址。
     */
    private fun ipRow(label: String, value: String?, labelColor: Int = R.color.m3_on_surface_variant): LinearLayout {
        val ctx = this
        val shown = value ?: "--"
        val labelW = (52 * resources.displayMetrics.density).toInt()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_m3_tile)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7) }
            setPadding(dp(12), dp(9), dp(12), dp(9))
            gravity = Gravity.CENTER_VERTICAL
            isLongClickable = true
            val copyText = "$label: $shown"
            setOnLongClickListener {
                val cb = ctx.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("小区信息", copyText))
                bigToast("已复制：$copyText")
                true
            }
            addView(TextView(ctx).apply {
                this.text = label
                textSize = 11f
                setTextColor(ContextCompat.getColor(ctx, labelColor))
                layoutParams = LinearLayout.LayoutParams(labelW, LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            val valueView = TextView(ctx).apply {
                text = shown
                textSize = 13f
                typeface = Typeface.MONOSPACE
                gravity = if (label == "IPv6") Gravity.START else Gravity.CENTER
                setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (value == null) R.color.m3_outline else R.color.m3_on_surface
                    )
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(8, 0, 0, 0) }
                addView(valueView)
            })
            if (label == "IPv6" && shown != "--") {
                valueView.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        valueView.viewTreeObserver.removeOnPreDrawListener(this)
                        val avail = valueView.width.toFloat()
                        if (avail > 0f && valueView.paint.measureText(shown) > avail) {
                            val parts = shown.split(":")
                            if (!shown.contains("::") && parts.size >= 5) {
                                valueView.text = parts.take(4).joinToString(":") + ":\n" + parts.drop(4).joinToString(":")
                                valueView.gravity = Gravity.CENTER
                            }
                        }
                        return true
                    }
                })
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun color(id: Int): Int = ContextCompat.getColor(this, id)

    private fun simpleText(content: String, sizeSp: Float, color: Int): TextView = TextView(this).apply {
        text = content
        textSize = sizeSp
        setTextColor(color)
    }

    /** 大字提示：系统 Toast 字号改不了，这里放大，方便老人看清 */
    private fun bigToast(message: String) {
        val pad = (22 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            text = message
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(pad, pad / 2, pad, pad / 2)
            maxWidth = (resources.displayMetrics.widthPixels * 0.86f).toInt()
        }
        val container = LinearLayout(this).apply {
            setBackgroundColor(Color.parseColor("#D9000000"))
            addView(tv)
        }
        Toast(this).apply {
            duration = Toast.LENGTH_LONG
            view = container
        }.show()
    }

    private companion object {
        /** 基站信息页自动跟新的节拍：2 秒试一次（基带限频 3 秒，多试无益） */
        const val REFRESH_MS = 2_000L
    }
}
