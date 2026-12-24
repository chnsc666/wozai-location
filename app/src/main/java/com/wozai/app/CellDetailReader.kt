package com.wozai.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.Locale

/** 单卡小区详情：只放系统真实返回的值，缺失为 null（界面显示 --，不填 0 或假数据）。 */
data class CellDetail(
    val slotLabel: String,      // 卡1 / 卡2
    val operator: String,       // 运营商
    val plmn: String?,          // SIM 注册网络的 MCC+MNC
    val cellPlmn: String?,      // 当前小区的 MCC+MNC（从小区信息读取，区别于 SIM 的 plmn）
    val roaming: String?,       // 是否漫游
    val rat: String?,           // 4G / 5G（null = 未识别）
    // 4G LTE
    val pci: String?, val tac: String?, val ci: String?, val enodebId: String?,
    val cellId: String?,        // 小区ID：4G = ECI 低 8 位，5G = NCI 低 12 位
    val earfcn: String?, val band: String?, val bandwidth: String?,
    // 由信道号按 3GPP 公式推导的中心频率：5G 参考频率 / 4G 下行频率；推导不出为 null
    val channelFreq: String?,
    // 5G 专用：由 NRARFCN 推导的 SSB 频域位置（同步栅格编号）；推导不出为 null
    val ssbGscn: String?,
    val rsrp: String?, val rsrq: String?, val rssi: String?, val sinr: String?,
    val ta: String?, val cqi: String?,
    // 5G NR
    val nci: String?, val gnodebId: String?, val nrarfcn: String?,
    val ssRsrp: String?, val ssRsrq: String?,
    val ssSinr: String?, val csiRsrp: String?, val csiRsrq: String?, val csiSinr: String?,
    // 移动数据 IP：仅当该卡是当前默认数据卡且数据已连接时有值，否则为 null（不显示）
    val ipv4: String?, val ipv6: String?
)

object CellDetailReader {

    private fun hasPhonePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    private val NA: String? = null

    /** 读取所有已激活 SIM 的详情；无权限返回空列表。 */
    @SuppressLint("MissingPermission")
    fun readAll(context: Context): List<CellDetail> {
        if (!hasPhonePermission(context)) return emptyList()
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return emptyList()
        val subs = try {
            SubscriptionManager.from(context).activeSubscriptionInfoList.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        if (subs.isEmpty()) return emptyList()

        return subs.mapIndexed { index, sub ->
            readOne(context, tm, sub, index)
        }
    }

    /**
     * 只读一张卡的详情：基站信息面板自动刷新时用。
     * cells 非空表示调用方刚拿到的新测量（requestCellInfoUpdate 的回调结果），
     * 直接拿它解析，省掉一轮重复读。
     */
    @SuppressLint("MissingPermission")
    fun readSlot(
        context: Context,
        slotLabel: String,
        cells: List<android.telephony.CellInfo>? = null
    ): CellDetail? {
        if (!hasPhonePermission(context)) return null
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
        val subs = try {
            SubscriptionManager.from(context).activeSubscriptionInfoList.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val index = subs.indexOfFirst { "卡${it.simSlotIndex + 1}" == slotLabel }
        if (index < 0) return null
        return try {
            readOne(context, tm, subs[index], index, cells)
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun readOne(
        context: Context,
        tm: TelephonyManager,
        sub: SubscriptionInfo,
        index: Int,
        cellsOverride: List<android.telephony.CellInfo>? = null
    ): CellDetail {
        val subId = sub.subscriptionId
        val slotLabel = "卡${sub.simSlotIndex + 1}"

        val subTm = try {
            tm.createForSubscriptionId(subId)
        } catch (_: Exception) {
            tm
        }

        // PLMN：优先 SIM 专属 TM
        var plmn: String? = try {
            subTm.networkOperator?.let { digitsPlmn(it) }
        } catch (_: Exception) { null }
        if (plmn == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mccStr = sub.mccString
            val mncStr = sub.mncString
            if (!mccStr.isNullOrEmpty() && !mncStr.isNullOrEmpty()) {
                plmn = mccStr + mncStr.padStart(2, '0')
            }
        }
        if (plmn == null) plmn = try { digitsPlmn(tm.networkOperator) } catch (_: Exception) { null }

        // 运营商：PLMN 映射 → SIM carrierName → 全局
        val operator = operatorFromPlmn(plmn)
            ?: cleanOperator(sub.carrierName)
            ?: cleanOperator(try { subTm.networkOperatorName } catch (_: Exception) { null })
            ?: "未知运营商"

        // 漫游
        val roaming = try {
            if (subTm.isNetworkRoaming) "漫游中" else "否"
        } catch (_: Exception) { NA }

        // 制式：SIM 专属 TM 优先
        var rat = try { ratOf(subTm.networkType) } catch (_: Exception) { null }
        if (rat == null) rat = try { ratOf(subTm.dataNetworkType) } catch (_: Exception) { null }

        // 该卡的小区：优先用 subId 专属 TM 的小区列表；系统不按卡过滤时取已注册的对应制式小区
        // cellsOverride 非空时直接用调用方刚拿到的新测量，避免一轮读两次
        val cells = cellsOverride ?: try {
            subTm.allCellInfo?.filterNotNull().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val cell = pickCell(cells, rat)

        var pci: String? = NA; var tac: String? = NA; var ci: String? = NA
        var enodebId: String? = NA; var cellId: String? = NA
        var earfcn: String? = NA; var band: String? = NA
        var bandwidth: String? = NA
        var rsrp: String? = NA; var rsrq: String? = NA; var rssi: String? = NA
        var sinr: String? = NA; var ta: String? = NA; var cqi: String? = NA
        var nci: String? = NA; var gnodebId: String? = NA; var nrarfcn: String? = NA
        var ssRsrp: String? = NA; var ssRsrq: String? = NA; var ssSinr: String? = NA
        var csiRsrp: String? = NA; var csiRsrq: String? = NA; var csiSinr: String? = NA
        var cellPlmn: String? = NA   // 小区信息里的 MCC+MNC

        // 移动数据 IP：只有该卡是默认数据卡、且蜂窝数据已连接时才读得到，否则整块不显示
        val (ipv4, ipv6) = mobileIpIfDataOn(context, subId)

        // 信号强度通道的备用快照：小区列表缺 SINR 时用它补
        val sinrSink = sinrFromSignalStrength(subTm)

        when (cell) {
            is CellInfoLte -> {
                val id = cell.cellIdentity
                val s = cell.cellSignalStrength
                cellPlmn = plmnFromCell(id)
                pci = num(id.pci)
                tac = num(id.tac)
                val ciNum = id.ci
                ci = num(ciNum)                 // ECI（28 位 E-UTRAN 小区标识）
                if (ciNum > 0 && ciNum != Int.MAX_VALUE) {
                    enodebId = (ciNum shr 8).toString()   // 高 20 位
                    cellId = (ciNum and 0xFF).toString()  // 低 8 位 = 小区ID
                }
                earfcn = num(id.earfcn)
                // getBandwidth() 单位是 kHz，换算成 MHz（20000 kHz → 20 MHz）
                bandwidth = if (id.bandwidth > 0 && id.bandwidth != Int.MAX_VALUE) {
                    val khz = id.bandwidth
                    if (khz % 1000 == 0) "${khz / 1000} MHz" else "${khz / 1000f} MHz"
                } else NA
                band = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    id.bands?.firstOrNull()?.let { "B$it" } ?: bandFromEarfcn(id.earfcn)
                } else bandFromEarfcn(id.earfcn)
                rsrp = dbm(s.rsrp)
                rsrq = db(s.rsrq)
                rssi = dbm(s.rssi)
                // 小区列表常不填 RSSNR，取不到时用信号强度通道补读
                sinr = sinrDb(s.rssnr) ?: sinrDb(sinrSink.rssnr)
                ta = num(s.timingAdvance)
                cqi = num(s.cqi)
                if (rat == null) rat = "4G"
            }
            is CellInfoNr -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val id = cell.cellIdentity as? CellIdentityNr
                    val s = cell.cellSignalStrength as? CellSignalStrengthNr
                    cellPlmn = id?.let { plmnFromCell(it) }
                    pci = id?.let { num(it.pci) }
                    tac = id?.let { num(it.tac) }
                    val nciNum = id?.nci ?: -1L
                    if (nciNum > 0) {
                        nci = nciNum.toString()                       // 36 位 NR 小区标识
                        gnodebId = (nciNum shr 12).toString()         // 高 24 位 gNodeB ID
                        cellId = (nciNum and 0xFFFL).toString()       // 低 12 位 = 小区ID
                    }
                    nrarfcn = id?.let { num(it.nrarfcn) }
                    band = nrarfcn?.let { bandFromNrarfcn(it.toLongOrNull()) }
                    ssRsrp = s?.let { dbm(it.ssRsrp) }
                    ssRsrq = s?.let { db(it.ssRsrq) }
                    ssSinr = sinrDb(s?.ssSinr) ?: sinrDb(sinrSink.ssSinr)
                    csiRsrp = s?.let { dbm(it.csiRsrp) }
                    csiRsrq = s?.let { db(it.csiRsrq) }
                    csiSinr = sinrDb(s?.csiSinr) ?: sinrDb(sinrSink.csiSinr)
                    if (rat == null) rat = "5G"
                }
            }
        }

        // 频率只从频点推导，不冒充系统实测值；与界面「5G / 4G」分支判断保持一致
        val channelFreq = if (rat == "5G") {
            nrReferenceFrequency(nrarfcn?.toLongOrNull())
        } else {
            lteDownlinkFrequency(earfcn?.toIntOrNull())
        }
        // SSB 频域位置只对 5G 有意义，同样只从频点推导，不冒充系统实测值
        val ssbGscn = if (rat == "5G") ssbFrequencyPosition(nrarfcn?.toLongOrNull()) else NA

        return CellDetail(
            slotLabel = slotLabel, operator = operator, plmn = plmn, cellPlmn = cellPlmn,
            roaming = roaming, rat = rat,
            pci = pci, tac = tac, ci = ci, enodebId = enodebId, cellId = cellId,
            earfcn = earfcn, band = band, bandwidth = bandwidth, channelFreq = channelFreq,
            ssbGscn = ssbGscn,
            rsrp = rsrp, rsrq = rsrq, rssi = rssi,
            sinr = sinr, ta = ta, cqi = cqi,
            nci = nci, gnodebId = gnodebId, nrarfcn = nrarfcn, ssRsrp = ssRsrp, ssRsrq = ssRsrq, ssSinr = ssSinr,
            csiRsrp = csiRsrp, csiRsrq = csiRsrq, csiSinr = csiSinr,
            ipv4 = ipv4, ipv6 = ipv6
        )
    }

    /**
     * 读取移动数据 IP（IPv4 / IPv6），参照 SignalScope 的可靠做法：
     * - 只认带 NET_CAPABILITY_INTERNET 的蜂窝网络：IMS/彩信 (MMS) 也是蜂窝网络但不是数据连接，
     *   它们常常只有 IPv6，若读到它们就提前返回，真正的 IPv4 数据网络就被漏掉了。
     * - API 31+ 用 NetworkCapabilities.subscriptionIds 精确匹配这张卡；低版本只能用默认数据卡。
     * - IPv6 去掉 hostAddress 附带的 %zone 后缀，link-local 不显示。
     */
    private fun mobileIpIfDataOn(context: Context, subId: Int): Pair<String?, String?> {
        val defaultSub = try {
            SubscriptionManager.getDefaultDataSubscriptionId()
        } catch (_: Exception) {
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null to null
        val networks = try { cm.allNetworks } catch (_: Exception) { null }.orEmpty()
        var v4: String? = null
        var v6: String? = null
        for (network in networks) {
            val caps = try { cm.getNetworkCapabilities(network) } catch (_: Exception) { null }
                ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            val ids: Set<Int>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    caps.subscriptionIds?.mapNotNull { it.toString().toIntOrNull() }?.toSet()
                } catch (_: Exception) { null }
            } else null
            val belongs = if (!ids.isNullOrEmpty()) subId in ids else subId == defaultSub
            if (!belongs) continue
            val props: LinkProperties = try { cm.getLinkProperties(network) } catch (_: Exception) { null }
                ?: continue
            for (addr in props.linkAddresses) {
                val host = addr.address
                when (host) {
                    is Inet4Address -> {
                        if (v4 == null && !host.isLoopbackAddress) v4 = host.hostAddress
                    }
                    is Inet6Address -> {
                        if (v6 == null && !host.isLoopbackAddress && !host.isLinkLocalAddress) {
                            v6 = host.hostAddress?.substringBefore('%')
                        }
                    }
                }
            }
        }
        return v4 to v6
    }

    /** 按制式挑已注册小区：4G→LTE，5G→NR；取不到制式则已注册优先。 */
    @SuppressLint("MissingPermission")
    private fun pickCell(cells: List<android.telephony.CellInfo>, rat: String?): android.telephony.CellInfo? {
        val nr = cells.filter { it is CellInfoNr }
        val lte = cells.filter { it is CellInfoLte }
        return when (rat) {
            "4G" -> lte.firstOrNull { it.isRegistered } ?: lte.firstOrNull()
            "5G" -> nr.firstOrNull { it.isRegistered } ?: nr.firstOrNull()
            else -> nr.firstOrNull { it.isRegistered }
                ?: lte.firstOrNull { it.isRegistered }
                ?: cells.firstOrNull { it.isRegistered }
                ?: cells.firstOrNull()
        }
    }

    private fun ratOf(netType: Int): String? = when (netType) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G"
        TelephonyManager.NETWORK_TYPE_LTE -> "4G"
        else -> null
    }

    private fun digitsPlmn(raw: String?): String? =
        raw?.takeIf { it.length >= 5 && it.all { c -> c.isDigit() } }?.substring(0, 5)

    /**
     * 从小区身份 CellIdentity 读取 PLMN（MCC+MNC），与 SIM 注册网络的 PLMN 可能不同（如漫游时）。
     * getMccString/getMncString 是 API 28 起才有；低版本用已弃用的 getMcc/getMnc（Int）兜底。
     * 任一缺失返回 null（界面显示 --），不填假值。
     */
    private fun plmnFromCell(id: android.telephony.CellIdentity): String? {
        var mcc: String? = null
        var mnc: String? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // mccString/mncString 定义在 LTE/NR 等子类上，基类 CellIdentity 没有
            when (id) {
                is CellIdentityLte -> { mcc = id.mccString; mnc = id.mncString }
                is CellIdentityNr -> { mcc = id.mccString; mnc = id.mncString }
            }
        } else {
            @Suppress("DEPRECATION")
            val mc: Int
            @Suppress("DEPRECATION")
            val mn: Int
            when (id) {
                is CellIdentityLte -> { mc = id.mcc; mn = id.mnc }
                else -> return null   // 低版本只覆盖 LTE（NR 需 API 29，本就不走这分支）
            }
            if (mc > 0 && mc != Int.MAX_VALUE) mcc = mc.toString()
            if (mn >= 0 && mn != Int.MAX_VALUE) mnc = mn.toString().padStart(2, '0')
        }
        return if (!mcc.isNullOrEmpty() && !mnc.isNullOrEmpty()) mcc + mnc else null
    }

    private fun operatorFromPlmn(plmn: String?): String? = when (plmn) {
        "46000", "46002", "46007", "46008" -> "中国移动"
        "46001", "46006", "46009" -> "中国联通"
        "46003", "46005", "46011", "46012", "46004" -> "中国电信"
        "46015" -> "中国广电"
        else -> null
    }

    private fun cleanOperator(raw: CharSequence?): String? {
        val s = raw?.toString()?.trim().orEmpty()
        if (s.isEmpty() || s.all { it.isDigit() }) return null
        return s.replace(Regex("""[\s　]*(4G|5G|LTE|NR)\s*$""", RegexOption.IGNORE_CASE), "").trim()
            .ifEmpty { null }
    }

    private fun num(v: Int): String? =
        if (v > 0 && v != Int.MAX_VALUE) v.toString() else NA

    private fun dbm(v: Int): String? =
        if (v != Int.MAX_VALUE && v != Int.MIN_VALUE) "$v dBm" else NA

    private fun db(v: Int): String? =
        if (v != Int.MAX_VALUE && v != Int.MIN_VALUE) "$v dB" else NA

    /**
     * SINR 类数值（RSSNR / SS-SINR / CSI-SINR）：缺失返回 null。
     * 多数机型按 0.1 dB 上报（60 即 6.0 dB），按 3GPP 范围 -20..30 dB 判断，
     * 绝对值超过 40 视为 0.1 dB 单位，折算成一位小数；否则按整数 dB 原样显示。
     */
    private fun sinrDb(v: Int?): String? {
        val raw = v ?: return NA
        if (raw == Int.MAX_VALUE || raw == Int.MIN_VALUE) return NA
        return if (Math.abs(raw) > 40) String.format(Locale.US, "%.1f dB", raw / 10.0) else "$raw dB"
    }

    /** 信号强度更新通道里补读到的小区信号值；缺失为 null */
    private class SinrSink(var rssnr: Int? = null, var ssSinr: Int? = null, var csiSinr: Int? = null)

    /**
     * 部分 ROM 只在「信号强度更新」通道填 RSSNR / SS-SINR，小区的 cellInfo 列表里给 UNAVAILABLE。
     * 这里从 SignalStrength 的快照里补读一份，取不到就返回空对象，绝不编数。
     */
    private fun sinrFromSignalStrength(tm: TelephonyManager): SinrSink {
        val sink = SinrSink()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return sink
        val ss = try { tm.signalStrength } catch (_: Exception) { null } ?: return sink
        val list = try { ss.cellSignalStrengths.orEmpty() } catch (_: Exception) { emptyList() }
        for (cs in list) {
            when (cs) {
                is CellSignalStrengthLte -> if (sink.rssnr == null) sink.rssnr = cs.rssnr
                is CellSignalStrengthNr -> {
                    if (sink.ssSinr == null) sink.ssSinr = cs.ssSinr
                    if (sink.csiSinr == null) sink.csiSinr = cs.csiSinr
                }
            }
        }
        return sink
    }

    /** LTE EARFCN → 频段号（低版本兜底，仅覆盖国内常见 band，推不出返回 --） */
    private fun bandFromEarfcn(earfcn: Int): String? {
        // (低频EARFCN, 高频EARFCN, band号)，只列中国大陆常见的
        val table = arrayOf(
            intArrayOf(0, 599, 1), intArrayOf(600, 1199, 2), intArrayOf(1200, 1949, 3),
            intArrayOf(1950, 2399, 4), intArrayOf(2400, 2649, 5), intArrayOf(2650, 2699, 6),
            intArrayOf(2750, 3449, 7), intArrayOf(3450, 3799, 8), intArrayOf(3800, 4149, 9),
            intArrayOf(4150, 4749, 10), intArrayOf(4750, 4949, 11), intArrayOf(5010, 5179, 12),
            intArrayOf(5180, 5279, 13), intArrayOf(5280, 5379, 14), intArrayOf(5730, 5849, 17),
            intArrayOf(6400, 6599, 20), intArrayOf(9260, 9669, 28),
            intArrayOf(37750, 38249, 38), intArrayOf(38600, 38949, 41)
        )
        val row = table.firstOrNull { earfcn in it[0]..it[1] } ?: return NA
        return "B${row[2]}"
    }

    /** NR ARFCN → 频段号（常见 n1/n3/n28/n41/n78/n79，推不出返回 --） */
    private fun bandFromNrarfcn(nrarfcn: Long?): String? {
        if (nrarfcn == null) return NA
        return when (nrarfcn) {
            in 422000L..434000L -> "n1"
            in 361000L..376000L -> "n3"
            in 294000L..318000L -> "n28"
            in 499200L..537999L -> "n41"
            in 620000L..680000L -> "n78"
            in 693333L..733333L -> "n79"
            else -> NA
        }
    }

    /**
     * LTE EARFCN → 下行中心频率（MHz）。
     * 按 3GPP TS 36.101 表 5.7.3-1：F_DL = F_DL_low + 0.1 × (EARFCN − N_Offs_DL)。
     * 每行是「下行起始频率 / 该频段 EARFCN 下限 / 上限」，只列常用频段；落在表外返回 null。
     */
    private fun lteDownlinkFrequency(earfcn: Int?): String? {
        if (earfcn == null || earfcn <= 0) return NA
        val n = earfcn.toDouble()
        val table = arrayOf(
            doubleArrayOf(2110.0, 0.0, 599.0),        // B1
            doubleArrayOf(1930.0, 600.0, 1199.0),     // B2
            doubleArrayOf(1805.0, 1200.0, 1949.0),    // B3
            doubleArrayOf(2110.0, 1950.0, 2399.0),    // B4
            doubleArrayOf(869.0, 2400.0, 2649.0),     // B5
            doubleArrayOf(2620.0, 2750.0, 3449.0),    // B7
            doubleArrayOf(925.0, 3450.0, 3799.0),     // B8
            doubleArrayOf(1844.9, 3800.0, 4149.0),    // B9
            doubleArrayOf(729.0, 5010.0, 5179.0),     // B12
            doubleArrayOf(746.0, 5180.0, 5279.0),     // B13
            doubleArrayOf(734.0, 5730.0, 5849.0),     // B17
            doubleArrayOf(791.0, 6150.0, 6449.0),     // B20
            doubleArrayOf(758.0, 9210.0, 9659.0),     // B28
            doubleArrayOf(2010.0, 36200.0, 36349.0),  // B34
            doubleArrayOf(2570.0, 37750.0, 38249.0),  // B38
            doubleArrayOf(1880.0, 38250.0, 38649.0),  // B39
            doubleArrayOf(2300.0, 38650.0, 39649.0),  // B40
            doubleArrayOf(2496.0, 39650.0, 41589.0)   // B41
        )
        val row = table.firstOrNull { n >= it[1] && n <= it[2] } ?: return NA
        val mhz = row[0] + 0.1 * (n - row[1])
        return String.format(java.util.Locale.US, "%.1f MHz", mhz)
    }

    /**
     * NR-ARFCN → 参考频率 F_REF（MHz）。
     * 按 3GPP TS 38.104 表 5.4.2.1-1 的三段全局频率栅格，表外返回 null。
     */
    private fun nrReferenceFrequency(nrarfcn: Long?): String? {
        if (nrarfcn == null || nrarfcn <= 0L) return NA
        val n = nrarfcn.toDouble()
        val mhz = when {
            n <= 599999.0 -> 0.005 * n
            n <= 2016666.0 -> 3000.0 + 0.015 * (n - 600000.0)
            n <= 3279165.0 -> 24250.08 + 0.06 * (n - 2016667.0)
            else -> return NA
        }
        return String.format(java.util.Locale.US, "%.2f MHz", mhz)
    }

    /**
     * NR-ARFCN → SSB 频域位置（同步栅格编号 GSCN）。
     * 按用户给出的换算口径：
     *   N >= 600000: 7499 + (N - 600000) / 96
     *   N <  600000: 3 × INT(N / 240) + (MOD(N / 10, 24) - 3) / 2
     * 结果为整数时显示整数，否则保留 1 位小数；无效输入返回 null（界面显示 --）。
     */
    private fun ssbFrequencyPosition(nrarfcn: Long?): String? {
        if (nrarfcn == null || nrarfcn <= 0L) return NA
        val n = nrarfcn.toDouble()
        val v = if (n >= 600000.0) {
            7499.0 + (n - 600000.0) / 96.0
        } else {
            3.0 * kotlin.math.floor(n / 240.0) + (((n / 10.0) % 24.0) - 3.0) / 2.0
        }
        if (!v.isFinite() || v < 0.0) return NA
        val nearest = kotlin.math.round(v)
        return if (kotlin.math.abs(v - nearest) < 1e-9) {
            nearest.toLong().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", v)
        }
    }
}
