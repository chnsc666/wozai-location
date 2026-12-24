package com.wozai.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.location.Geocoder
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.provider.MediaStore
import android.provider.Settings
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.TextPaint
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.MotionEvent
import android.view.GestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 定位助手：打开 App 即显示当前位置（详细地址 + 经纬度 + 网络小区信息）。
 *
 * 定位全部使用 Android 系统原生能力（GPS / 基站 / WiFi），不依赖 Google 服务；
 * 地址解析用高德 → 腾讯 Web 服务（Key 在 App「设置」里填，不打包默认值），
 * 两家都失败才回退到系统 Geocoder。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvTitle: TextView
    private lateinit var tvAddress: TextView
    private lateinit var tvLat: TextView
    private lateinit var tvLng: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvNetBadge: TextView
    private lateinit var tvFixTime: TextView
    private lateinit var tvSystemShort: TextView
    private lateinit var tvCell: TextView
    private lateinit var btnRefresh: LinearLayout
    private lateinit var btnWechat: LinearLayout
    private lateinit var btnSpeak: LinearLayout
    /** 「播放位置」按钮上的文字，按钮本身是 LinearLayout（图标 + 文字整体居中） */
    private lateinit var tvSpeak: TextView

    private lateinit var locationManager: LocationManager

    /** 最后一次定位的精度/海拔/速度/来源；系统没上报时保留无效值，界面显示 -- */
    private var lastAccuracy = -1f
    private var lastAltitude = Double.NaN
    private var lastSpeed = Float.NaN
    private var lastProvider = ""
    /** 定位总开关关闭时地址栏显示的结论；开关重新打开后靠它判断要不要恢复「获取中…」 */
    private val noServiceText = "“定位服务”开关未打开"
    /** 定位请求开始时刻，用它算首次定位耗时 */
    private var locationStartMs = 0L
    private var firstFixElapsedMs = -1L

    /** 地址解析专用单线程，保证同一时刻只解析一个坐标 */
    private val geocodeExecutor = Executors.newSingleThreadExecutor()
    /** POI 搜索/地图对比专用线程：与地址解析分开，手动搜索时不会排在定位解析后面干等 */
    private val poiExecutor = Executors.newSingleThreadExecutor()
    /** 系统 Geocoder 短地址专用线程：独立并行，绝不拖慢高德/腾讯主地址解析 */
    private val shortAddrExecutor = Executors.newSingleThreadExecutor()
    /** 时间格式化复用一个实例，避免每次显示/分享都 new SimpleDateFormat */
    private val fixTimeFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)

    /** 系统语音朗读（TTS）：只朗读详细地址文字 */
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    /** 当前默认语音引擎包名（初始化成功后读取），用于语速适配与日志 */
    private var ttsEnginePackage = ""
    private var isSpeaking = false
    /** 语速弹窗里正在试听示例句（utteranceId = tts_preview） */
    @Volatile private var previewSpeaking = false
    /** TTS 初始化自愈：onCreate 那次失败后仍可重建，不再永远卡在「正在准备」 */
    private var ttsInitInFlight = false
    private var ttsInitRetry = 0
    private var ttsPendingEngine: TextToSpeech? = null
    /** 引擎没就绪时先存下这次要读的内容，初始化成功后自动补播 */
    private var pendingSpeak: Pair<String, String>? = null
    /**
     * 引擎假死自愈：系统 TTS 是独立进程，放久后可能被回收，但 App 手里的 tts 对象还在。
     * 这时 speak() 照常调用却不出声、也不回调。发起后 2.5 秒内若一个回调都没有，
     * 就判定假死，关掉旧对象重建引擎，并把这句话补播一次。
     */
    @Volatile private var ttsCallbackSeen = false
    @Volatile private var ttsDeadRebuildCount = 0
    private var ttsWatchText: String? = null
    private var ttsWatchId: String? = null
    /** 上次引擎可用的时刻：回前台若隔太久，先静默重建，避免放久后第一次点必失败 */
    private var ttsLastActiveAt = 0L
    private val ttsAliveWatch = Runnable {
        if (ttsCallbackSeen || ttsWatchText == null) return@Runnable
        val text = ttsWatchText ?: return@Runnable
        val id = ttsWatchId ?: return@Runnable
        ttsWatchText = null
        ttsWatchId = null
        if (ttsDeadRebuildCount >= 1) {
            notifyTtsUnavailable()
            return@Runnable
        }
        ttsDeadRebuildCount++
        // resetSpeakButton 会把朗读期间暂存的位置补刷到界面，补播内容按补刷后的屏幕重新取
        resetSpeakButton()
        pendingSpeak = speakRetryText(id, text) to id
        initTts(force = true)
    }
    /** 播放超时兜底：个别引擎不回调 onDone 会卡在「停止播放」，到点强制复位 */
    private val speakTimeout = Runnable {
        if (isSpeaking) {
            // 1.0 直读不经过 MediaPlayer，复位前让引擎也停下，避免按钮已复位声音还在响
            try { tts?.stop() } catch (_: Exception) { }
            resetSpeakButton()
        }
    }
    /** 初始化兜底：个别引擎 onInit 不回调，5 秒后重建一次，不让用户无限等待 */
    private val ttsInitTimeout = Runnable {
        if (!ttsInitInFlight) return@Runnable
        ttsInitInFlight = false
        ttsInitRetry++
        try { ttsPendingEngine?.shutdown() } catch (_: Exception) { }
        ttsPendingEngine = null
        if (ttsInitRetry <= 1) initTts(force = true) else notifyTtsUnavailable()
    }

    /**
     * 方案 C：小米/系统语音引擎（com.xiaomi.mibrain.speech）的 setSpeechRate 不认小于 1.0 的倍率
     * （实测直传 0.4～1.0 全部等价于原生 1.0 倍），有效区间只有 1～5 且只快不慢。
     * 因此对它改为：0.6～0.9 时先 synthesizeToFile 合成一段临时 wav，再用 MediaPlayer 按滑块倍率
     * 慢放（保持音高）；1.0 则与旧版本一样直接 speak() 正常朗读。其他引擎仍直接 speak()。
     */
    private class SynthJob(
        val utteranceId: String,   // 传给引擎合成用的 id（synth_ 前缀）
        val logicalId: String,     // 业务 id：address_tts / short_tts / coord_tts / tts_preview
        val text: String,
        val rate: Float,           // 0.6～1.0 倍速
        val file: File,            // 临时 wav
        val preview: Boolean       // true = 语速弹窗试听
    )
    @Volatile private var synthJob: SynthJob? = null
    private var mediaPlayer: MediaPlayer? = null
    private var synthSeq = 0
    private val synthPrefix = "synth_"

    // ---- 朗读高亮（v0.9.94）：读到哪行，哪行变品牌红 + 淡黄底 ----
    /** 一次朗读的高亮方案：目标 View、朗读时的纯文本、prefixLen 是朗读文本里显示文字前面的字数 */
    private class SpeakHlPlan(
        val views: List<TextView>,
        val plains: List<String>,
        val utteranceId: String,
        val prefixLen: Int,
        val coordSplit: Int
    ) {
        constructor(view: TextView, plain: String, utteranceId: String, prefixLen: Int) :
                this(listOf(view), listOf(plain), utteranceId, prefixLen, -1)
    }

    private var hlPlan: SpeakHlPlan? = null
    /** 已高亮的行号（单段）或段索引（经纬度两段），-1 表示还没高亮 */
    private var hlActive = -1
    /** 引擎是否已经回调过 onRangeStart（逐字/逐词位置） */
    private var hlGotRange = false
    private var hlFallback: Runnable? = null
    private val hlTextColor = 0xFFA62020.toInt()   // 品牌红（与标题/状态栏一致）
    private val hlBgColor = 0xFFFFF3D4.toInt()     // 淡黄底纹

    private var currentLat: Double = 0.0
    private var currentLng: Double = 0.0
    /** 最后一次成功定位的时刻（毫秒）；地址下方显示时间与分享文字共用它，保持一致 */
    private var lastFixTime = 0L
    /** 当前地址来源（高德/腾讯/系统）；定位时间前展示，与定位时间一起持久化 */
    private var addressSource = ""
    private var hasFix = false
    /** 「分享位置时发送邮件」后台发送中标记，防止重复点按叠发 */
    @Volatile private var shareEmailSending = false
    /** 是否拿到过「实时」定位：系统缓存的上次位置不算，避免一进 App 就谎报定位成功 */
    private var hasRealFix = false
    private var lastCell: CellSnapshot? = null
    private var geocodeSeq = 0
    /** 系统短地址查询序号：只显示最新一次定位的结果，避免旧坐标回填 */
    private var systemShortSeq = 0
    /** 逆地理去重：上一次真正发起地址解析的坐标与时间，避免多 provider 短时间内重复请求 */
    private var lastGeoLat = 0.0
    private var lastGeoLng = 0.0
    private var lastGeoAt = 0L
    /** 最近一次解析到的地图地标名（如小区/园区/POI），仅本次会话有效，用于分享链接显示实际地名 */
    private var currentPlaceName = ""

    // ---- 朗读期间冻结位置显示（v0.9.97）：读的时候定位照常收，结果只进暂存区，读完一次性补刷 ----
    // 目的：朗读时屏幕上的地址/经纬度和耳朵里听到的保持完全一致，高亮也不会被定位刷新冲掉。
    /** 朗读期间暂存的最新坐标；NaN 表示朗读期间没有需要补刷的坐标（与地址同源，去重跳过时不记） */
    private var pendingLat = Double.NaN
    private var pendingLng = Double.NaN
    /** 朗读期间暂存的详细地址 / 短地址 / 状态文案：null 表示没有变化 */
    private var pendingAddress: String? = null
    private var pendingShort: String? = null
    private var pendingStatusText: String? = null
    private var pendingStatusColorRes = 0
    /** 朗读期间暂存的定位时间 / 地址来源 / 地标名；0 或空表示没有变化 */
    private var pendingFixTime = 0L
    private var pendingAddressSource = ""
    private var pendingPlaceName = ""
    /** 朗读期间有定位回调，基站信息需要读完补读一次 */
    private var pendingCellDirty = false

    /** 定位监听是否已注册：切后台注销、回前台恢复，避免重复注册 */
    private var isListening = false
    /** 手动定位模式（定位间隔留空）：只定位一次，不注册周期性回调；点刷新/回前台才重新定位 */
    private var manualLocMode = false
    /** 失败引导弹窗本次会话是否已弹过，避免超时反复弹窗打扰 */
    private var failureGuideShown = false

    // ---- 短信直接发送（点击分享即发，默认走上网卡）----
    /** 待发送的短信内容：申请 SEND_SMS 权限是异步的，授权回调里要用 */
    private var pendingSmsText: String? = null
    /** 短信发送回执广播是否已注册（onCreate 注册、onDestroy 注销） */
    private var smsReceiverRegistered = false
    /** 用包名限制的隐式广播 action，避免别的 App 伪造回执 */
    private val smsSentAction = "com.wozai.app.SMS_SENT"
    /** 接收短信发送结果，给老人明确的成功/失败提示，并写日志 */
    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val result = resultCode
            val ok = result == Activity.RESULT_OK
            // 长短信分多段时每段各来一次回执：失败立即提示；成功合并成一次，避免反复弹
            if (ok) {
                smsOkSegments += 1
                if (smsOkSegments < smsExpectedSegments) return
                smsOkSegments = 0
                smsExpectedSegments = 0
            } else {
                smsOkSegments = 0
                smsExpectedSegments = 0
            }
            val msg = when (result) {
                Activity.RESULT_OK -> "位置短信已发送给 ${smsTargetLabel()}"
                SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "短信发送失败，请检查信号"
                SmsManager.RESULT_ERROR_NO_SERVICE -> "无服务，短信没发出去"
                SmsManager.RESULT_ERROR_NULL_PDU -> "短信发送失败，请稍后重试"
                SmsManager.RESULT_ERROR_RADIO_OFF -> "请打开手机的移动网络"
                else -> "短信发送失败（代码 $result）"
            }
            AppLogger.log("SMS", "发送回执 result=$result $msg")
            bigToast(msg)
        }
    }
    /** 当前这次发送的期望分段数与已成功分段数，用于合并长短信的成功提示 */
    private var smsExpectedSegments = 0
    private var smsOkSegments = 0
    /** 本次短信的目标号码与姓名，用于发送后的提示「发给了谁」 */
    private var smsTargetNumber = ""
    private var smsTargetName = ""

    /** 长时间未定位成功时，诊断具体原因并给出可操作的引导 */
    private val noFixChecker = Runnable {
        if (hasRealFix || !tvStatus.text.toString().contains("正在定位")) return@Runnable
        diagnoseAndGuide()
    }

    /** 系统定位回调：GPS / 基站 / WiFi 任一来源有结果都会进来 */
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            // 记录精度/海拔/速度/来源供搜星面板显示；系统没上报就留无效值，界面显示 --
            lastAccuracy = if (location.hasAccuracy()) location.accuracy else -1f
            lastAltitude = if (location.hasAltitude()) location.altitude else Double.NaN
            lastSpeed = if (location.hasSpeed()) location.speed else Float.NaN
            lastProvider = location.provider ?: ""
            if (firstFixElapsedMs < 0L && locationStartMs > 0L) {
                firstFixElapsedMs = System.currentTimeMillis() - locationStartMs
            }
            showLocation(location.latitude, location.longitude)
            // 手动模式：拿到第一个实时定位后就注销监听，不再周期性刷新，
            // 直到用户点「重新定位」或重新回到前台才定位下一次。
            if (manualLocMode && hasRealFix) {
                stopSystemLocation()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

        override fun onProviderEnabled(provider: String) {}

        override fun onProviderDisabled(provider: String) {
            setStatus("请打开手机设置“定位服务”开关")
        }
    }

    /**
     * ②③ 快速刷新：独立一路 2 秒定位，只更新「短地址」和「经纬度」。
     * 详细地址（①）与运营商/基站（④）仍走主定位回调，按 Key 里的定位间隔走，互不影响。
     * 只在 App 前台注册，切后台或退出立即注销，不做后台常驻。
     */
    private val fastLocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            applyFastFix(location.latitude, location.longitude)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

        override fun onProviderEnabled(provider: String) {}

        override fun onProviderDisabled(provider: String) {}
    }

    /** 快刷监听是否已注册 */
    private var fastListening = false
    /** 上一次快刷触发短地址查询的时刻（毫秒） */
    private var fastGeoAt = 0L
    /** 上一次快刷触发短地址查询的坐标，用于判断有没有真的移动 */
    private var fastGeoLat = 0.0
    private var fastGeoLng = 0.0

    /**
     * 快刷一路拿到的坐标：只更新短地址，不动经纬度、状态栏、详细地址与基站。
     * 经纬度与详细地址同属「主定位」那一套（跟长地址一起去重），快刷不再改动，
     * 避免末位数字每 2 秒跳一次。
     */
    private fun applyFastFix(lat: Double, lng: Double) {
        if (isFinishing || isDestroyed) return
        if (!::tvSystemShort.isInitialized) return

        // 短地址是查出来的，不能每 2 秒都去查：站原地不动不重复查，
        // 移动超过 5 米才重查，并且最快 2 秒一次，避免 Geocoder 被限流。
        val now = System.currentTimeMillis()
        val moved = metersBetween(lat, lng, fastGeoLat, fastGeoLng)
        if (fastGeoAt != 0L && now - fastGeoAt < FAST_REFRESH_MS && moved < 5.0) return
        // 主定位那条路刚查过就别重复查（两条路会在启动瞬间同时拿到 fix）
        if (now - lastGeoAt < 1500L) return
        fastGeoAt = now
        fastGeoLat = lat
        fastGeoLng = lng
        val seq = ++systemShortSeq
        shortAddrExecutor.execute {
            val short = systemGeocodeShort(lat, lng)
            runOnUiThread {
                if (seq == systemShortSeq) showShort(short)
            }
        }
    }

    /** 两点间近似距离（米）：短距离判断足够用，不需要大地线公式 */
    private fun metersBetween(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = (lat1 - lat2) * 111320.0
        val dLng = (lng1 - lng2) * 111320.0 * Math.cos(Math.toRadians(lat1))
        return Math.sqrt(dLat * dLat + dLng * dLng)
    }

    /** 注册 2 秒快刷（经纬度 / 短地址）；没权限或定位开关关着就静默跳过 */
    @SuppressLint("MissingPermission")
    private fun startFastLocation() {
        if (fastListening) return
        if (!hasLocPermission()) return
        try {
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER
            ).filter { locationManager.isProviderEnabled(it) }
            if (providers.isEmpty()) return
            providers.forEach { provider ->
                locationManager.requestLocationUpdates(
                    provider, FAST_REFRESH_MS, 0f, fastLocationListener, mainLooper
                )
            }
            fastListening = true
        } catch (e: Exception) {
            AppLogger.log("LOC", "2 秒快刷注册失败：${e.message}")
        }
    }

    private fun stopFastLocation() {
        if (!fastListening) return
        try {
            locationManager.removeUpdates(fastLocationListener)
        } catch (_: Exception) { }
        fastListening = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 屏幕常亮：仅 App 处于前台时保持点亮，方便老人慢慢看位置；
        // 切到后台（onPause）立即清除，恢复系统自动熄屏，不影响锁屏与耗电。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 尽早安装日志收集器（含崩溃堆栈捕获）；正式版设置里也有导出入口
        AppLogger.install(this)
        setContentView(R.layout.activity_main)

        tvTitle = findViewById(R.id.tvTitle)
        tvAddress = findViewById(R.id.tvAddress)
        tvLat = findViewById(R.id.tvLat)
        tvLng = findViewById(R.id.tvLng)
        tvStatus = findViewById(R.id.tvStatus)
        tvNetBadge = findViewById(R.id.tvNetBadge)
        tvFixTime = findViewById(R.id.tvFixTime)
        tvSystemShort = findViewById(R.id.tvSystemShort)
        tvCell = findViewById(R.id.tvCell)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnWechat = findViewById(R.id.btnWechat)
        btnSpeak = findViewById(R.id.btnSpeak)
        tvSpeak = findViewById(R.id.tvSpeak)

        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager

        // 防误触：1.5 秒内的连点只响应第一次，避免老人手抖造成重复定位 / TTS 反复重启
        fun debouncedClick(action: () -> Unit): android.view.View.OnClickListener {
            var lastClickAt = 0L
            return android.view.View.OnClickListener {
                val now = System.currentTimeMillis()
                if (now - lastClickAt >= 1500L) {
                    lastClickAt = now
                    action()
                }
            }
        }
        btnRefresh.setOnClickListener(debouncedClick { requestLocation() })
        btnWechat.setOnClickListener { showShareChooser() }
        btnSpeak.setOnClickListener(debouncedClick { speakAddress() })

        // 地址交互（回到 1.3.0 干净基线）：点按=朗读地址，长按=直接打开高德地图。
        // 无提示文字、无下划线，布局字号完全不动。长按返回 true 消费掉，不触发点按朗读。
        tvAddress.setOnClickListener { speakAddress() }
        tvAddress.setOnLongClickListener {
            openInGaode()
            true
        }

        // 第二行（系统定位短地址）：点按只朗读这一行文字，不带「您的位置：」前缀。
        tvSystemShort.setOnClickListener { speakShortAddress() }

        // 经纬度：点按朗读经纬度（和「播放位置」共用同一套 TTS）；
        // 长按弹出搜星面板，返回 true 消费掉，不触发点按朗读。
        tvLat.setOnClickListener { speakCoordinates() }
        tvLng.setOnClickListener { speakCoordinates() }
        tvLat.setOnLongClickListener { openSatellite(); true }
        tvLng.setOnLongClickListener { openSatellite(); true }

        // 基站详情入口：长按第一行开头的「运营商」三个字，或第二行开头的「基站」两个字，都弹面板。
        // 记下按下坐标，长按回调里用当前字号量出词的宽度与行高做范围判断，
        // 按在词后面的内容上不触发。
        var cellDownX = 0f
        var cellDownY = 0f
        tvCell.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                cellDownX = event.x
                cellDownY = event.y
            }
            false // 不消费，交给系统识别长按
        }
        tvCell.setOnLongClickListener {
            val text = tvCell.text?.toString().orEmpty()
            val paint = tvCell.paint
            val fm = paint.fontMetrics
            val lineHeight = fm.descent - fm.ascent
            val firstLineEnd = tvCell.paddingTop + lineHeight * 1.2f
            val inX = cellDownX >= tvCell.paddingLeft
            // 第一行「运营商」三个字
            val hitOperator = text.startsWith("运营商") &&
                    cellDownY <= firstLineEnd &&
                    inX && cellDownX <= tvCell.paddingLeft + paint.measureText("运营商")
            // 第二行「基站」两个字
            val hitCell = text.contains("\n基站:") &&
                    cellDownY > firstLineEnd &&
                    cellDownY <= tvCell.paddingTop + lineHeight * 2.4f &&
                    inX && cellDownX <= tvCell.paddingLeft + paint.measureText("基站")
            if (hitOperator || hitCell) {
                openCellInfo()
                true // 消费掉，避免误触发其它手势
            } else false
        }

        // 设置菜单入口：只有长按标题第一个字「我」才弹，避免误触整行标题。
        // 记录按下的横坐标，长按回调里用 Paint 量出「我」字宽度做范围判断。
        var downX = 0f
        var downY = 0f
        tvTitle.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                downX = event.x
                downY = event.y
            }
            false // 不消费，交给系统继续识别长按
        }
        tvTitle.setOnLongClickListener {
            val firstCharW = tvTitle.paint.measureText("我")
            val withinHeight = downY in 0f..tvTitle.height.toFloat()
            if (downX in 0f..firstCharW && withinHeight) {
                showSettingsMenu()
            }
            // 无论是否命中都消费掉，长按标题其他位置不弹设置、也不触发系统文本选择弹窗
            true
        }

        // 丢弃旧版持久化的历史定位信息（地址/地标名/定位时间/来源），
        // 彻底避免旧数据被误当成当前位置。
        SettingsStore.discardHistoricalLocation(this)
        // 老版本把地图 Key 存在 app_settings（在备份范围里），这里搬到独立的 app_keys
        //（备份规则已排除该文件），升级后第一次启动就完成迁移
        SettingsStore.migrateMapKeys(this)

        // 重启后地址、定位时间、来源三者一律不用旧值：
        // lastFixTime=0、addressSource="" 是字段初始值，updateFixTimeText() 据此把时间行清空；
        // 等本次真实定位成功后，再由 recordFixTime()/recordAddressSource() 刷新成新值。
        updateFixTimeText()

        initTts()

        // 注册短信发送回执接收器（Android 13+ 必须显式声明导出标志，这里仅限本 App 广播）
        try {
            val filter = IntentFilter(smsSentAction)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(smsSentReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(smsSentReceiver, filter)
            }
            smsReceiverRegistered = true
        } catch (e: Exception) {
            AppLogger.log("SMS", "回执接收器注册失败 ${e.message}")
        }

        // 一打开就申请权限并定位，老人无需任何操作
        requestLocation()
    }

    /**
     * 初始化语音：直接使用系统默认 TTS 引擎——也就是用户在系统设置
     * 「文字转语音输出」里选定、并用“播放”按钮测试成功的那个引擎。
     *
     * 不再枚举引擎、也不根据 setLanguage 的返回值拦截：小米等国产机的
     * setLanguage 检测常误报“缺语音数据/不支持”，实际却能正常朗读，
     * 严格判断反而会把本来可用的引擎挡掉。这里只管初始化成功即可朗读。
     */
    private fun initTts(force: Boolean = false) {
        if (tts != null && !force) return
        if (ttsInitInFlight && !force) return
        // 重建前先关掉旧对象，避免多个引擎实例并存
        btnSpeak.removeCallbacks(ttsInitTimeout)
        try { ttsPendingEngine?.shutdown() } catch (_: Exception) { }
        ttsPendingEngine = null
        if (force) {
            try { tts?.shutdown() } catch (_: Exception) { }
            tts = null
            ttsReady = false
            ttsEnginePackage = ""
        }
        ttsInitInFlight = true

        var engineRef: TextToSpeech? = null
        var earlyStatus: Int? = null
        var handled = false

        fun finish(status: Int, engine: TextToSpeech) {
            if (handled) return
            handled = true
            ttsInitInFlight = false
            btnSpeak.removeCallbacks(ttsInitTimeout)
            ttsPendingEngine = null
            if (status == TextToSpeech.SUCCESS) {
                // 尝试设为中文；即便返回值不理想也不拦截，系统设置里已配好中文语音
                try { engine.setLanguage(Locale.CHINA) } catch (_: Exception) { }
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        val job = synthJob
                        // 方案 C：合成开始（真正的播放由 MediaPlayer 负责，不在这里做高亮兜底）
                        if (utteranceId != null && job != null && job.utteranceId == utteranceId) {
                            ttsCallbackSeen = true
                            ttsLastActiveAt = System.currentTimeMillis()
                            ttsDeadRebuildCount = 0
                            return
                        }
                        if (utteranceId != null && utteranceId.startsWith(synthPrefix)) return
                        ttsCallbackSeen = true
                        ttsLastActiveAt = System.currentTimeMillis()
                        // 新引擎已正常回调，之前的假死重建记录清零，下次再假死仍可自愈
                        ttsDeadRebuildCount = 0
                        runOnUiThread {
                            if (isSpeaking && utteranceId != null) scheduleHlFallback(utteranceId)
                        }
                    }
                    /** 系统回报「当前读到第几个字」：用来让高亮跟着声音逐行移动（API 24+） */
                    override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                        ttsCallbackSeen = true
                        ttsLastActiveAt = System.currentTimeMillis()
                        runOnUiThread {
                            val plan = hlPlan ?: return@runOnUiThread
                            if (!isSpeaking || utteranceId == null || plan.utteranceId != utteranceId) {
                                return@runOnUiThread
                            }
                            hlGotRange = true
                            hlFallback?.let { tvAddress.removeCallbacks(it) }
                            hlFallback = null
                            applySpeakRange(start)
                        }
                    }
                    override fun onDone(utteranceId: String?) {
                        val job = synthJob
                        // 方案 C：合成完成 → 交给 MediaPlayer 按滑块倍率播放
                        if (utteranceId != null && job != null && job.utteranceId == utteranceId) {
                            ttsCallbackSeen = true
                            ttsLastActiveAt = System.currentTimeMillis()
                            runOnUiThread { startMediaPlayback(job) }
                            return
                        }
                        if (utteranceId != null && utteranceId.startsWith(synthPrefix)) {
                            // 已被停止/替换的旧合成任务回调，忽略，不能影响当前新的朗读
                            return
                        }
                        ttsCallbackSeen = true
                        runOnUiThread {
                            if (utteranceId == "tts_preview") {
                                previewSpeaking = false
                                return@runOnUiThread
                            }
                            // 仅自然播完才提示：手动点停止/切后台/超时兜底都会先把 isSpeaking
                            // 置 false，它们触发的 onDone 不弹「读完了」，避免误导老人。
                            if (isSpeaking) bigToast("读完了")
                            resetSpeakButton()
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        handleTtsError(utteranceId, -1)
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        handleTtsError(utteranceId, errorCode)
                    }
                })
                tts = engine
                ttsReady = true
                ttsInitRetry = 0
                ttsLastActiveAt = System.currentTimeMillis()
                // 记录当前默认引擎包名：小爱语音引擎的语速刻度与标准不同，需要按引擎换算
                ttsEnginePackage = try { engine.defaultEngine ?: "" } catch (_: Exception) { "" }
                // 之前点过但引擎没就绪的那一句，就绪后自动补播
                val pending = pendingSpeak
                pendingSpeak = null
                if (pending != null) speakText(pending.first, pending.second)
            } else {
                ttsReady = false
                try { engine.shutdown() } catch (_: Exception) { }
                if (pendingSpeak != null) notifyTtsUnavailable()
            }
        }

        val listener = TextToSpeech.OnInitListener { status ->
            val e = engineRef
            if (e == null) earlyStatus = status else finish(status, e)
        }
        val created = TextToSpeech(this, listener)
        engineRef = created
        ttsPendingEngine = created
        // 竞态兜底：回调若早于构造返回，这里补处理，不再直接丢弃
        earlyStatus?.let { finish(it, created) }
        if (!handled) btnSpeak.postDelayed(ttsInitTimeout, 5_000L)
    }

    /** 引擎确实不可用时给明确指引，不再无限显示「正在准备」 */
    private fun notifyTtsUnavailable() {
        pendingSpeak = null
        resetSpeakButton()
        bigToast("系统语音引擎未就绪，请到系统设置「文字转语音」检查默认引擎")
    }

    private fun resetSpeakButton() {
        val wasSpeaking = isSpeaking
        isSpeaking = false
        clearSpeakHighlight()
        tvSpeak.text = "播放位置"
        btnSpeak.removeCallbacks(speakTimeout)
        // 手动停止/超时/切后台时撤销假死探测，避免随后误判重建
        btnSpeak.removeCallbacks(ttsAliveWatch)
        ttsWatchText = null
        ttsWatchId = null
        // 方案 C：停掉还在进行的合成/倍速播放并清理临时 wav（普通引擎路径下为空操作）
        stopSynthPlayback()
        // 朗读结束（读完 / 手动停止 / 出错 / 超时兜底 / 切后台）统一在这里解除冻结，
        // 把朗读期间暂存的定位结果一次性补刷到界面
        if (wasSpeaking) flushPendingLocation()
    }

    // ======================= 方案 C：合成 wav + MediaPlayer 倍速播放 =======================

    private fun fmtRate(r: Float): String = String.format(Locale.US, "%.2f", r)

    /** TTS 引擎错误回调（在引擎线程）：区分方案 C 的合成任务与普通直接朗读 */
    private fun handleTtsError(utteranceId: String?, errorCode: Int) {
        ttsCallbackSeen = true
        val job = synthJob
        if (utteranceId != null && job != null && job.utteranceId == utteranceId) {
            runOnUiThread { onSynthFailed(job) }
            return
        }
        if (utteranceId != null && utteranceId.startsWith(synthPrefix)) {
            return
        }
        runOnUiThread {
            if (utteranceId == "tts_preview") previewSpeaking = false else resetSpeakButton()
        }
    }

    /** 开始一次合成（主线程）：先合成 wav，合成完成回调里再交给 MediaPlayer 按倍率播放 */
    private fun startSynthPlayback(text: String, logicalId: String, preview: Boolean) {
        val engine = tts
        if (engine == null) {
            if (preview) previewSpeaking = false else if (isSpeaking) resetSpeakButton()
            return
        }
        val seq = ++synthSeq
        val id = synthPrefix + logicalId + "_" + seq
        val file = File(cacheDir, "tts_synth_$seq.wav")
        try { if (file.exists()) file.delete() } catch (_: Exception) { }
        val rate = SettingsStore.getTtsRate(this).coerceIn(0.6f, 1.0f)
        val job = SynthJob(id, logicalId, text, rate, file, preview)
        synthJob = job
        val ret = try {
            engine.synthesizeToFile(text, Bundle(), file, id)
        } catch (e: Exception) {
            TextToSpeech.ERROR
        }
        if (ret != TextToSpeech.SUCCESS && synthJob === job) {
            fallbackDirectSpeak(job)
        }
    }

    /** 合成完成（主线程）：用 MediaPlayer 播放临时 wav，并按滑块倍率慢放（保持音高） */
    private fun startMediaPlayback(job: SynthJob) {
        if (synthJob !== job) return
        val stillWanted = if (job.preview) previewSpeaking else isSpeaking
        if (!stillWanted || !job.file.exists() || job.file.length() <= 0L) {
            synthJob = null
            try { job.file.delete() } catch (_: Exception) { }
            if (job.preview) previewSpeaking = false else if (isSpeaking) resetSpeakButton()
            return
        }
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(job.file.absolutePath)
            player.setOnCompletionListener { onSynthPlaybackDone(job) }
            player.setOnErrorListener { _, what, extra ->
                onSynthPlaybackError(job, what, extra)
                true
            }
            player.prepare()
            try {
                player.playbackParams = PlaybackParams().setSpeed(job.rate).setPitch(1.0f)
            } catch (e: Exception) {
                // 个别机型不支持低于 0.5 倍：记日志并退回原速播放，至少保证能出声
                try { player.playbackParams = PlaybackParams().setSpeed(1.0f).setPitch(1.0f) } catch (_: Exception) { }
            }
            mediaPlayer = player
            player.start()
            // 该系统引擎不回调逐字位置：播放一开始就整段高亮（与之前表现一致）
            if (!job.preview) applyWholeSpeakHighlight()
        } catch (e: Exception) {
            if (mediaPlayer === player) mediaPlayer = null
            try { player.release() } catch (_: Exception) { }
            if (job.preview) {
                if (synthJob === job) synthJob = null
                previewSpeaking = false
                try { job.file.delete() } catch (_: Exception) { }
                try { tts?.stop() } catch (_: Exception) { }
            } else {
                fallbackDirectSpeak(job)
            }
        }
    }

    /** 倍速播放自然结束（主线程，MediaPlayer 回调） */
    private fun onSynthPlaybackDone(job: SynthJob) {
        if (synthJob !== job) return
        releasePlayer()
        try { job.file.delete() } catch (_: Exception) { }
        if (job.preview) {
            synthJob = null
            previewSpeaking = false
            return
        }
        synthJob = null
        // 仅自然播完才提示；resetSpeakButton 负责解锁按钮并补刷暂存位置
        if (isSpeaking) {
            bigToast("读完了")
            resetSpeakButton()
        }
    }

    /** 倍速播放出错（主线程，MediaPlayer 回调） */
    private fun onSynthPlaybackError(job: SynthJob, what: Int, extra: Int) {
        if (synthJob !== job) return
        releasePlayer()
        if (job.preview) {
            synthJob = null
            previewSpeaking = false
            try { job.file.delete() } catch (_: Exception) { }
            try { tts?.stop() } catch (_: Exception) { }
            return
        }
        // 播放失败：清掉任务，退回原生语速直接朗读一次，避免完全没声音
        fallbackDirectSpeak(job)
    }

    /** 合成失败（主线程）：这次朗读改回原生语速直接 speak()，保证能出声 */
    private fun onSynthFailed(job: SynthJob) {
        if (synthJob !== job) return
        fallbackDirectSpeak(job)
    }

    /**
     * 方案 C 的回退路径：合成/倍速播放弃，直接让引擎按原生语速朗读。
     * 不调用 setSpeechRate（该引擎只认 1.0 以上，原生 1.0 即其最慢档）。
     */
    private fun fallbackDirectSpeak(job: SynthJob) {
        if (synthJob !== job) return
        synthJob = null
        try { job.file.delete() } catch (_: Exception) { }
        val engine = tts
        if (engine == null) {
            if (job.preview) previewSpeaking = false else if (isSpeaking) resetSpeakButton()
            return
        }
        try {
            engine.setSpeechRate(1.0f)
            engine.speak(job.text, TextToSpeech.QUEUE_FLUSH, Bundle(), job.logicalId)
        } catch (e: Exception) {
            if (job.preview) previewSpeaking = false else if (isSpeaking) resetSpeakButton()
        }
    }

    /** 释放当前 MediaPlayer（不动 synthJob / 文件） */
    private fun releasePlayer() {
        val p = mediaPlayer
        mediaPlayer = null
        if (p != null) {
            try { p.setOnCompletionListener(null) } catch (_: Exception) { }
            try { p.setOnErrorListener(null) } catch (_: Exception) { }
            try { p.stop() } catch (_: Exception) { }
            try { p.release() } catch (_: Exception) { }
        }
    }

    /** 停掉方案 C 的合成/播放并清理临时文件；有活动任务时一并让引擎停止合成 */
    private fun stopSynthPlayback() {
        val job = synthJob
        val hadActive = job != null || mediaPlayer != null
        synthJob = null
        releasePlayer()
        if (job != null) {
            try { job.file.delete() } catch (_: Exception) { }
        }
        if (hadActive) {
            try { tts?.stop() } catch (_: Exception) { }
        }
    }

    /**
     * 朗读结束后的统一补刷：把朗读期间暂存的坐标、地址、短地址、状态、时间、基站一次写到界面。
     * 暂存全空（人没动、位置没变）时什么都不做，界面不闪。
     */
    private fun flushPendingLocation() {
        if (isFinishing || isDestroyed) return
        val lat = pendingLat
        val lng = pendingLng
        val address = pendingAddress
        val short = pendingShort
        val statusText = pendingStatusText
        val statusColorRes = pendingStatusColorRes
        val fixTime = pendingFixTime
        val source = pendingAddressSource
        val place = pendingPlaceName
        val cellDirty = pendingCellDirty
        // 先清空暂存，避免补刷过程中再次进入或被重复应用
        pendingLat = Double.NaN
        pendingLng = Double.NaN
        pendingAddress = null
        pendingShort = null
        pendingStatusText = null
        pendingStatusColorRes = 0
        pendingFixTime = 0L
        pendingAddressSource = ""
        pendingPlaceName = ""
        pendingCellDirty = false

        val hasCoord = !lat.isNaN() && !lng.isNaN()
        if (!hasCoord && address == null && short == null && statusText == null &&
            fixTime == 0L && source.isEmpty() && place.isEmpty() && !cellDirty
        ) return
        if (source.isNotEmpty()) addressSource = source
        if (fixTime > 0L) lastFixTime = fixTime
        if (source.isNotEmpty() || fixTime > 0L) updateFixTimeText()
        if (place.isNotEmpty()) currentPlaceName = place
        if (hasCoord) applyCoord(lat, lng)
        if (address != null && ::tvAddress.isInitialized) tvAddress.text = address
        if (short != null && ::tvSystemShort.isInitialized) tvSystemShort.text = short
        if (cellDirty) updateCellInfo()
        if (statusText != null) setStatus(statusText, statusColorRes)
    }

    /** 朗读期间位置文字/经纬度/短地址落屏入口：朗读中只暂存不写界面，读完统一补刷 */
    private fun showAddress(text: String) {
        if (!::tvAddress.isInitialized) return
        if (isSpeaking) {
            pendingAddress = text
            return
        }
        tvAddress.text = text
    }

    /** 短地址落屏入口：朗读期间只暂存 */
    private fun showShort(text: String) {
        if (!::tvSystemShort.isInitialized) return
        if (isSpeaking) {
            pendingShort = text
            return
        }
        tvSystemShort.text = text
    }

    /** 假死重建后补播的内容：若朗读期间已补刷位置，按当前屏幕重新取，避免重播旧位置 */
    private fun speakRetryText(utteranceId: String, fallback: String): String = when (utteranceId) {
        "address_tts" -> tvAddress.text.toString().trim().let {
            if (isRealAddress(it)) "您的位置：$it" else fallback
        }
        "short_tts" -> tvSystemShort.text.toString().trim().let {
            if (it.isNotEmpty() && it != "--" && !it.contains("正在获取") && !it.contains("暂无法")) it else fallback
        }
        "coord_tts" -> "纬度 ${coordForSpeech(currentLat)}，经度 ${coordForSpeech(currentLng)}"
        else -> fallback
    }

    /**
     * 朗读详细地址：只取 tvAddress 的中文地址文字，
     * 不朗读经纬度、运营商、基站等内容。再点一次停止。
     */
    private fun speakAddress() {
        val address = tvAddress.text.toString().trim()
        if (address.isEmpty() || address == "获取中…" || address.contains("正在获取") ||
            address.contains("暂无法") || address.contains("失败")) {
            bigToast("详细地址还没准备好，请稍后再试")
            return
        }
        speakText("您的位置：$address", "address_tts")
    }

    /** 点按第二行短地址：只读这一行文字；没准备好时提示，不朗读占位符。 */
    private fun speakShortAddress() {
        val short = tvSystemShort.text.toString().trim()
        if (short.isEmpty() || short == "--" || short.contains("正在获取") || short.contains("暂无法")) {
            bigToast("短地址还没准备好，请稍后再试")
            return
        }
        speakText(short, "short_tts")
    }

    /** 点按经纬度朗读：只读「纬度/经度 + 数字」，再点一次停止。 */
    private fun speakCoordinates() {
        if (!hasFix) {
            bigToast("还没有定位成功，请稍后再试")
            return
        }
        speakText("纬度 ${coordForSpeech(currentLat)}，经度 ${coordForSpeech(currentLng)}", "coord_tts")
    }

    /**
     * 把坐标转成适合 TTS 逐位朗读的形式：每位数字用空格隔开、小数点读成「点」。
     * 不能把小数点直接换成「点」字——那样 TTS 会把后面的 123456 连读成「十二万三千四百五十六」。
     * 例：30.123456 → "3 0 点 1 2 3 4 5 6"，读出来就是「三零点一二三四五六」。
     */
    private fun coordForSpeech(v: Double): String {
        val raw = String.format(Locale.CHINA, "%.6f", v)
        val sb = StringBuilder()
        for (ch in raw) {
            when (ch) {
                '.' -> sb.append(" 点 ")
                '-' -> sb.append("负 ")
                else -> sb.append(ch).append(' ')
            }
        }
        return sb.toString().trim()
    }

    /**
     * 统一的语音播放入口：地址朗读和经纬度朗读共用同一套 TTS 与按钮状态。
     * 正在播放时再点任意朗读入口即停止。
     */
    private fun speakText(text: String, utteranceId: String) {
        val engine = tts
        if (engine == null) {
            // 引擎没就绪（覆盖安装后首次绑定失败很常见）：先存下这一句，重新初始化，
            // 成功后自动补播；不再让用户无限看到「正在准备」。
            pendingSpeak = text to utteranceId
            bigToast("语音正在准备，准备好后会自动播放")
            if (!ttsInitInFlight) {
                ttsInitRetry = 0
                initTts(force = true)
            }
            return
        }
        // 不因 ttsReady 标志拦截：TextToSpeech 内部会排队，引擎就绪后自动播放。
        // 即便初始化回调晚到或未到，只要对象存在就交给系统处理，避免用户一直被提示挡住。
        if (isSpeaking) {
            stopSynthPlayback()
            try { engine.stop() } catch (_: Exception) { }
            resetSpeakButton()
            return
        }
        // 语速弹窗试听还在响：先停掉，避免两路声音叠在一起
        if (previewSpeaking) {
            previewSpeaking = false
            stopSynthPlayback()
            try { engine.stop() } catch (_: Exception) { }
        }
        isSpeaking = true
        tvSpeak.text = "停止播放"
        beginSpeakHighlight(text, utteranceId)
        // 假死探测：2.5 秒内引擎一个回调都没给，判定底层已断开，重建引擎补播
        ttsCallbackSeen = false
        ttsWatchText = text
        ttsWatchId = utteranceId
        btnSpeak.removeCallbacks(ttsAliveWatch)
        btnSpeak.postDelayed(ttsAliveWatch, 2_500L)
        // 兜底：朗读一般不超过 30 秒；慢速 0.6 倍下长地址可能超过 40 秒，这里放到 90 秒。
        // 若 90 秒内仍没收到结束/出错回调，强制复位按钮，避免永久卡在「停止播放」。
        btnSpeak.removeCallbacks(speakTimeout)
        btnSpeak.postDelayed(speakTimeout, 90_000L)
        val rate = SettingsStore.getTtsRate(this)
        if (isXiaomiTtsEngine(ttsEnginePackage) && rate < 0.999f) {
            // 方案 C：小爱/系统语音引擎不认 1.0 以下语速，0.6～0.9 合成 wav 后按滑块倍率慢放；
            // 1.0 恢复旧版直读：不合成、不写 wav、不经过 MediaPlayer
            startSynthPlayback(text, utteranceId, preview = false)
            return
        }
        val params = Bundle()
        // 语速：滑块 0.6～1.0 倍（默认 1.0 正常），1.0 与其他标准引擎直接交给 setSpeechRate
        applySpeechRate(engine, rate, utteranceId)
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
    }

    /**
     * 是否小米/澎湃默认的小爱语音引擎（系统语音引擎）：它的 setSpeechRate 不认标准 0.5～2.0，
     * 小于 1 的倍率会被悄悄钳到 1.0，有效区间只有 1.0～5.0 且只快不慢，因此改走方案 C。
     */
    private fun isXiaomiTtsEngine(pkg: String): Boolean {
        val p = pkg.lowercase(Locale.US)
        return p == "com.xiaomi.mibrain.speech" || p.contains("mibrain") || p.startsWith("com.xiaomi.")
    }

    /**
     * 传给 setSpeechRate 的倍率：仅其他标准引擎走这里，直接使用滑块倍率（0.6～1.0）。
     * 小米/系统语音引擎已改走方案 C（合成 wav + MediaPlayer 倍速），不再调用本函数。
     */
    private fun effectiveSpeechRate(sliderRate: Float): Float = sliderRate.coerceIn(0.6f, 1.0f)

    /** 统一设置语速：按引擎换算后交给 setSpeechRate */
    private fun applySpeechRate(engine: TextToSpeech, sliderRate: Float, tag: String): Int {
        val actual = effectiveSpeechRate(sliderRate)
        return try {
            engine.setSpeechRate(actual)
        } catch (e: Exception) {
            TextToSpeech.ERROR
        }
    }

    /** 开始一次朗读的高亮跟踪：清掉上次残留，按朗读内容确定要高亮的文字 */
    private fun beginSpeakHighlight(text: String, utteranceId: String) {
        clearSpeakHighlight()
        hlPlan = when (utteranceId) {
            "address_tts" -> SpeakHlPlan(
                tvAddress, tvAddress.text.toString(), utteranceId, "您的位置：".length
            )
            "short_tts" -> SpeakHlPlan(
                tvSystemShort, tvSystemShort.text.toString(), utteranceId, 0
            )
            "coord_tts" -> SpeakHlPlan(
                listOf(tvLat, tvLng),
                listOf(tvLat.text.toString(), tvLng.text.toString()),
                utteranceId,
                0,
                // 朗读文本「纬度 xx，经度 yy」里，前半段（含逗号）对应纬度行
                "纬度 ".length + coordForSpeech(currentLat).length + 1
            )
            else -> null
        }
        hlActive = -1
        hlGotRange = false
    }

    /** 引擎 onStart 后 450ms 仍没收到逐字位置回调，就整段高亮兜底（个别引擎不支持 onRangeStart） */
    private fun scheduleHlFallback(utteranceId: String) {
        val plan = hlPlan ?: return
        if (plan.utteranceId != utteranceId) return
        hlFallback?.let { tvAddress.removeCallbacks(it) }
        val r = Runnable {
            hlFallback = null
            if (isSpeaking && hlPlan?.utteranceId == utteranceId && !hlGotRange) applyWholeSpeakHighlight()
        }
        hlFallback = r
        tvAddress.postDelayed(r, 450L)
    }

    /** 兜底：整段文字同时变色 + 淡黄底（没有逐字回调时用） */
    private fun applyWholeSpeakHighlight() {
        val plan = hlPlan ?: return
        for (i in plan.views.indices) {
            val v = plan.views[i]
            val plain = plan.plains[i]
            if (plain.isEmpty() || v.text.toString() != plain) continue
            val sp = SpannableString(plain)
            sp.setSpan(ForegroundColorSpan(hlTextColor), 0, plain.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(BackgroundColorSpan(hlBgColor), 0, plain.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            v.text = sp
        }
    }

    /**
     * 按朗读位置刷新高亮：
     * - 地址 / 短地址：把 start 换算成 view 里的字符位置，再查 layout 得到所在行，只给这一行上色；
     * - 经纬度：start 落在前半段就高亮纬度行，落在后半段就高亮经度行。
     * start 是引擎报告的「当前读到的字」在本次朗读文本里的下标。
     */
    private fun applySpeakRange(start: Int) {
        val plan = hlPlan ?: return
        if (plan.coordSplit >= 0) {
            val idx = if (start < plan.coordSplit) 0 else 1
            if (idx == hlActive) return
            hlActive = idx
            for (i in plan.views.indices) {
                val v = plan.views[i]
                val plain = plan.plains[i]
                // 期间定位刷新换了文字：不回写、不覆盖新文字
                if (v.text.toString() != plain) continue
                if (i == idx && plain.isNotEmpty()) {
                    val sp = SpannableString(plain)
                    sp.setSpan(ForegroundColorSpan(hlTextColor), 0, plain.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sp.setSpan(BackgroundColorSpan(hlBgColor), 0, plain.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    v.text = sp
                } else {
                    v.text = plain
                }
            }
            return
        }
        val v = plan.views[0]
        val plain = plan.plains[0]
        if (plain.isEmpty() || v.text.toString() != plain) return
        val layout = v.layout ?: return
        val pos = (start - plan.prefixLen).coerceIn(0, plain.length - 1)
        val line = layout.getLineForOffset(pos)
        if (line == hlActive) return
        hlActive = line
        val ls = layout.getLineStart(line)
        var le = layout.getLineEnd(line)
        // 行尾若含换行符就去掉，避免底色染到下一行行首
        if (le > ls && plain[le - 1] == '\n') le--
        if (le <= ls) return
        val sp = SpannableString(plain)
        sp.setSpan(ForegroundColorSpan(hlTextColor), ls, le, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        sp.setSpan(BackgroundColorSpan(hlBgColor), ls, le, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        v.text = sp
    }

    /** 清除朗读高亮并恢复纯文本；若期间定位刷新已经换了文字，则跳过不回写旧内容 */
    private fun clearSpeakHighlight() {
        hlFallback?.let { tvAddress.removeCallbacks(it) }
        hlFallback = null
        val plan = hlPlan
        if (plan != null) {
            for (i in plan.views.indices) {
                val v = plan.views[i]
                val plain = plan.plains[i]
                if (v.text.toString() == plain && v.text is Spanned) v.text = plain
            }
        }
        hlPlan = null
        hlActive = -1
        hlGotRange = false
    }

    /** 长按地址：直接打开高德地图 App 主图，由高德自己定位；未安装时回退网页版。 */
    private fun openInGaode() {
        // 高德官方「地图主图」URI：androidamap://rootmap，打开后高德自行定位，无需传经纬度
        val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse("androidamap://rootmap?sourceApplication=wozaina")).apply {
            setPackage("com.autonavi.minimap")
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        // 只有确实装了高德才直接调 App，否则走网页兜底，避免弹「无法打开」
        val installed = packageManager.queryIntentActivities(appIntent, 0).isNotEmpty()
        if (installed) {
            try {
                startActivity(appIntent)
                return
            } catch (_: Exception) {
                // 落空则继续走网页兜底
            }
        }
        if (!hasFix) {
            bigToast("还没有定位成功，请稍后再试")
            return
        }
        val (gcjLat, gcjLng) = GeoUtils.wgs84ToGcj02(currentLat, currentLng)
        val pos = "${GeoUtils.coord10(gcjLng)},${GeoUtils.coord10(gcjLat)}"
        val link = "https://uri.amap.com/marker?position=$pos&src=wozaina&coordinate=gaode&callnative=1"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        } catch (_: Exception) {
            bigToast("请先安装高德地图")
        }
    }

    /**
     * 用给定的 WGS-84 坐标打开高德地图指定点（长按「坐标搜索」用）。
     * 与 openInGaode 不同：这里要跳到具体坐标，不是让高德自己定位。
     * 高德只认 GCJ-02，先转换；坐标顺序 App 内 lat/lon 分开、网页 position=经度,纬度。
     */
    private fun openCoordInGaode(wgsLat: Double, wgsLng: Double) {
        val (gcjLat, gcjLng) = GeoUtils.wgs84ToGcj02(wgsLat, wgsLng)
        val latS = GeoUtils.coord10(gcjLat)
        val lngS = GeoUtils.coord10(gcjLng)
        val appIntent = Intent(Intent.ACTION_VIEW,
            Uri.parse("androidamap://viewMap?sourceApplication=wozaina&lat=$latS&lon=$lngS&dev=0")).apply {
            setPackage("com.autonavi.minimap")
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val installed = packageManager.queryIntentActivities(appIntent, 0).isNotEmpty()
        if (installed) {
            try {
                startActivity(appIntent)
                return
            } catch (_: Exception) {
                // 落空则继续走网页兜底
            }
        }
        val link = "https://uri.amap.com/marker?position=$lngS,$latS&src=wozaina&coordinate=gaode&callnative=1"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        } catch (_: Exception) {
            bigToast("请先安装高德地图")
        }
    }

    private fun requestLocation() {
        // 朗读中主动点「重新定位」：用户主动操作优先，先停读并解除冻结（暂存结果会先补刷一次），再走正常定位
        if (isSpeaking) {
            try { tts?.stop() } catch (_: Exception) { }
            resetSpeakButton()
        }
        if (!hasLocPermission()) {
            requestLocPermissionOrGuide()
            return
        }

        // 搜星面板的「首次定位用时」从本次请求开始计；缓存位置不算真实定位
        locationStartMs = System.currentTimeMillis()
        firstFixElapsedMs = -1L

        // 读取双卡运营商/基站需要 READ_PHONE_STATE：单独申请，即便用户拒绝也不影响定位主流程。
        // 只有毫秒级的运营商识别会用到，不读取短信、通讯录、通话记录等任何内容。
        val phone = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
        if (phone != PackageManager.PERMISSION_GRANTED) {
            try {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.READ_PHONE_STATE), 101
                )
            } catch (_: Exception) { }
        }

        hasRealFix = false          // 重新开始计时，超时提示才能再次生效
        // 手动点「重新定位」/回到前台：清掉去重门槛，保证这次拿到的坐标与地址一定刷新一次，
        // 否则站在原地不动时会被 10 米/3 秒的判定挡住，看着像点了没反应。
        lastGeoAt = 0L
        setStatus("正在定位…请稍等几秒")
        updateCellInfo()
        // 先注销再注册：只有重新注册，系统才会立刻重新定位并回调一次当前位置；
        // 否则监听已在运行，只能干等「间隔 5 秒且移动 5 米」的下一次变化（室内不动就永远等不到）
        stopSystemLocation()
        startSystemLocation()
        // ②③ 的 2 秒快刷跟着一起恢复（首次进入、点「重新定位」、从设置返回都会走到这里）
        startFastLocation()
    }

    /** 精确定位与粗略定位都拿到才算有权限（与原有判断保持一致） */
    private fun hasLocPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED && coarse == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 进「卫星信息」页：独立的 Activity，本页不关闭、留在栈底。
     * 没定位权限就先申请，别让用户进到一个全是 -- 的页面。
     */
    private fun openSatellite() {
        if (!hasLocPermission()) {
            bigToast("请先允许定位权限，才能查看卫星")
            requestLocPermissionOrGuide()
            return
        }
        try {
            startActivity(Intent(this, SatelliteActivity::class.java))
        } catch (e: Exception) {
            bigToast("打不开卫星信息页")
            AppLogger.log("NAV", "打开卫星信息页失败：${e.message}")
        }
    }

    /** 进「基站信息」页：独立 Activity，本页不关闭、留在栈底 */
    private fun openCellInfo() {
        try {
            startActivity(Intent(this, CellInfoActivity::class.java))
        } catch (e: Exception) {
            bigToast("打不开基站信息页")
            AppLogger.log("NAV", "打开基站信息页失败：${e.message}")
        }
    }

    /**
     * 没有定位权限时：从没申请过、或拒绝过但系统还允许再问 → 弹系统框；
     * 已被「拒绝且不再询问」永久拒绝 → 系统框不会再弹，只能大字引导去系统设置里打开。
     * 和短信权限同一套规则，避免老人误点「拒绝」后彻底没救。
     */
    private fun requestLocPermissionOrGuide() {
        val asked = SettingsStore.hasAskedLocPermission(this)
        val canAskAgain = !asked ||
            ActivityCompat.shouldShowRequestPermissionRationale(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) ||
            ActivityCompat.shouldShowRequestPermissionRationale(
                this, Manifest.permission.ACCESS_COARSE_LOCATION
            )
        if (canAskAgain) {
            SettingsStore.setAskedLocPermission(this, true)
            setStatus("请在弹窗中选择“允许”，才能显示位置")
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                100
            )
            return
        }
        AppLogger.log("PERM", "定位权限已被永久拒绝，引导去系统设置")
        showLocPermissionGuide()
    }

    /** 大字引导：定位权限被永久拒绝后，带老人去系统设置里打开 */
    private fun showLocPermissionGuide() {
        setStatus("未获得定位权限", R.color.status_cache)
        if (isFinishing || isDestroyed) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(bigSpan("需要定位权限", 24))
            .setMessage(
                bigSpan(
                    "没有定位权限，就看不到当前位置。\n\n" +
                        "请点「去设置」，在权限里把「位置信息」设为「允许」，" +
                        "返回后再点「重新定位」。",
                    20
                )
            )
            .setPositiveButton(bigSpan("去设置", 22)) { _, _ -> openAppPermissionSettings() }
            .setNegativeButton(bigSpan("知道了", 22), null)
            .show()
    }

    /**
     * 长按标题的设置菜单：地图对比 / 常用位置 / 短信默认号码 / 朗读语速。
     * 备份、导出日志不是老人用的功能，移到「地图 Key 与定位设置」弹窗底部的小灰字里。
     */
    private fun showSettingsMenu() {
        val items = arrayOf("地图对比", "常用位置", "短信默认号码", "朗读语速", "邮箱设置")
        val dp = resources.displayMetrics.density

        // 隐藏入口：长按弹窗标题「设置」打开地图 Key 设置。
        // 之前用 findViewById(android.R.id.title) 在 AppCompat 主题下取不到标题（实际 id 是
        // androidx.appcompat.R.id.alertTitle），导致长按监听没挂上、点击无反应。
        // 改为自己构造标题 View 并用 setCustomTitle 设置，直接持有引用挂监听，不依赖系统内部 id。
        val titleView = TextView(this).apply {
            text = "设置"
            textSize = 26f   // 与「分享位置」弹窗标题一致
            // 标题和下面的菜单项同色同字重（不用主题默认的灰色细体），一眼看成一组
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xFF212121.toInt())
            setPadding((24f * dp).toInt(), (14f * dp).toInt(), (24f * dp).toInt(), (10f * dp).toInt())
            isLongClickable = true
            setOnLongClickListener {
                showMapKeySetting()
                true
            }
        }

        // 系统 setItems 的列表项字号改不了，这里自己拼一份大字列表：
        // 每项 22sp、整行宽都可点、上下各 16dp，老人在小屏上也能看清点准。
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
        }
        items.forEachIndexed { i, label ->
            if (i == 3) {
                // 第 4 项带右侧当前档位（正常 / 慢速 0.x 倍），整行可点，点开语速滑块
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding((24 * dp).toInt(), (16 * dp).toInt(), (24 * dp).toInt(), (16 * dp).toInt())
                    setOnClickListener {
                        dialog.dismiss()
                        showTtsSpeedSetting()
                    }
                }
                row.addView(TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    text = label
                    textSize = 22f
                    setTextColor(0xFF212121.toInt())
                })
                row.addView(TextView(this).apply {
                    text = ttsRateText(SettingsStore.getTtsRatePercent(this@MainActivity))
                    textSize = 18f
                    setTextColor(0xFF888888.toInt())
                })
                list.addView(row)
                return@forEachIndexed
            }
            list.addView(TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                text = label
                textSize = 22f
                setTextColor(0xFF212121.toInt())
                setPadding((24 * dp).toInt(), (16 * dp).toInt(), (24 * dp).toInt(), (16 * dp).toInt())
                setOnClickListener {
                    dialog.dismiss()
                    when (i) {
                        0 -> showThreeGeocode()
                        1 -> showPlacesManager()
                        2 -> showSmsNumberSetting()
                        4 -> showEmailSetting()
                    }
                }
            })
        }

        dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(titleView)
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setNegativeButton(bigSpan("取消", 22), null)
            .create()
        dialog.show()
    }

    /** 语速档位文字：1.0 显示「正常」，其余显示「慢速 0.x 倍」 */
    private fun ttsRateText(pct: Int): String =
        if (pct >= 100) "正常" else "慢速 " + String.format(Locale.US, "%.1f", pct / 100f) + " 倍"

    /**
     * 朗读语速设置：0.6～1.0 倍滑块（步进 0.1，共 5 档）。
     * 拖动即保存生效；「试听」按当前倍率读示例句；「完成」关闭弹窗。
     */
    private fun showTtsSpeedSetting() {
        val dp = resources.displayMetrics.density
        val curPct = SettingsStore.getTtsRatePercent(this)
        val curIdx = ((curPct / 10) - 6).coerceIn(0, 4)
        lateinit var dialog: androidx.appcompat.app.AlertDialog

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
        }

        val numView = TextView(this).apply {
            text = String.format(Locale.US, "%.1f", curPct / 100f) + " 倍"
            textSize = 42f
            setTextColor(0xFFA62020.toInt())
            setTypeface(typeface, Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
        }
        val lvlView = TextView(this).apply {
            textSize = 15f
            setTextColor(0xFF666666.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(0, (2 * dp).toInt(), 0, 0)
        }
        val readout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(0, (6 * dp).toInt(), 0, 0)
            addView(numView)
            addView(lvlView)
        }

        val steps = intArrayOf(60, 70, 80, 90, 100)
        val scaleViews = ArrayList<TextView>(5)
        val scale = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (2 * dp).toInt() }
        }
        for (pct in steps) {
            val tv = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = String.format(Locale.US, "%.1f", pct / 100f)
                textSize = 11f
                gravity = android.view.Gravity.CENTER
            }
            scaleViews.add(tv)
            scale.addView(tv)
        }

        val seek = SeekBar(this).apply {
            max = 4
            progress = curIdx
            progressDrawable = ContextCompat.getDrawable(this@MainActivity, R.drawable.tts_seek_track)
            thumb = ContextCompat.getDrawable(this@MainActivity, R.drawable.tts_seek_thumb)
            splitTrack = false
            setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (34 * dp).toInt()
            ).apply { topMargin = (12 * dp).toInt() }
        }

        fun refresh(pct: Int, idx: Int) {
            numView.text = String.format(Locale.US, "%.1f", pct / 100f) + " 倍"
            lvlView.text = if (pct >= 100) "正常语速（默认）" else "慢速"
            scaleViews.forEachIndexed { i, tv ->
                val on = i == idx
                tv.setTextColor(if (on) 0xFFA62020.toInt() else 0xFF999999.toInt())
                tv.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            }
        }
        refresh(curPct, curIdx)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 60 + progress * 10
                refresh(pct, progress)
                if (fromUser) SettingsStore.setTtsRatePercent(this@MainActivity, pct)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        root.addView(readout)
        root.addView(seek)
        root.addView(scale)

        val tryBtn = TextView(this).apply {
            text = "试听"
            textSize = 19f
            setTextColor(android.graphics.Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_tts_try)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (50 * dp).toInt()
            ).apply {
                topMargin = (16 * dp).toInt()
                marginStart = (20 * dp).toInt()
                marginEnd = (20 * dp).toInt()
            }
            setOnClickListener { speakTtsPreviewCurrentAddress() }
        }
        root.addView(tryBtn)

        val doneBtn = TextView(this).apply {
            text = "完成"
            textSize = 22f
            setTextColor(0xFFA62020.toInt())
            setTypeface(typeface, Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            setPadding(0, (12 * dp).toInt(), 0, (14 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(doneBtn)

        dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(bigBoldSpan("朗读语速", 26))
            .setView(android.widget.ScrollView(this).apply { addView(root) })
            .create()
        dialog.setOnDismissListener {
            if (previewSpeaking) {
                previewSpeaking = false
                stopSynthPlayback()
                try { tts?.stop() } catch (_: Exception) { }
            }
        }
        dialog.show()
    }

    /** 语速弹窗试听：读首页当前的长地址；地址还没准备好则提示，不读占位符 */
    private fun speakTtsPreviewCurrentAddress() {
        // 首页正在朗读时先停掉并解除冻结，让界面补刷到最新地址后再取
        if (isSpeaking) {
            stopSynthPlayback()
            try { tts?.stop() } catch (_: Exception) { }
            resetSpeakButton()
        }
        val address = if (::tvAddress.isInitialized) tvAddress.text.toString().trim() else ""
        if (address.isEmpty() || address == "获取中…" || address.contains("正在获取") ||
            address.contains("暂无法") || address.contains("失败") || address.contains("不可用") ||
            address == noServiceText) {
            bigToast("详细地址还没准备好，请稍后再试")
            return
        }
        speakTtsPreview(address)
    }

    /** 语速弹窗试听：用当前倍率读指定文字（当前长地址）；首页正在朗读则先停止并复位，避免状态错乱 */
    private fun speakTtsPreview(text: String) {
        val engine = tts
        if (engine == null) {
            initTts()
            return
        }
        if (isSpeaking) {
            stopSynthPlayback()
            try { engine.stop() } catch (_: Exception) { }
            resetSpeakButton()
        }
        // 上一次试听还在合成或播放：先停掉再重新开始
        previewSpeaking = false
        stopSynthPlayback()
        try { engine.stop() } catch (_: Exception) { }
        previewSpeaking = true
        val rate = SettingsStore.getTtsRate(this)
        if (isXiaomiTtsEngine(ttsEnginePackage) && rate < 0.999f) {
            // 方案 C：小爱/系统语音引擎不认 1.0 以下语速，0.6～0.9 合成 wav 后按滑块倍率慢放；
            // 1.0 恢复旧版直读：不合成、不写 wav、不经过 MediaPlayer
            startSynthPlayback(text, "tts_preview", preview = true)
            return
        }
        applySpeechRate(engine, rate, "tts_preview")
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "tts_preview")
    }

    /** 简易邮箱格式校验：有本地部分、@、域名且带点 */
    private fun isValidEmail(s: String): Boolean =
        Regex("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$").matches(s.trim())

    /**
     * 邮箱设置：发件邮箱（前缀 + 域名下拉）、登录密码（授权码）、发件邮箱别名、发件人昵称、
     * 收件人邮箱（可添加/删除多行）、邮件主题；选「其他邮箱」时多出服务器信息（主机、端口、
     * 开启 SSL、开启 StartTLS）。「保存」只存在本机；「测试」按当前填写真实发一封测试邮件。
     */
    private fun showEmailSetting() {
        val dp = resources.displayMetrics.density
        fun dpv(v: Int) = (v * dp).toInt()
        fun rounded(fill: Int, stroke: Int, strokeDp: Float, radiusDp: Float) =
            android.graphics.drawable.GradientDrawable().apply {
                setColor(fill)
                setStroke(dpv(strokeDp.toInt()).coerceAtLeast(1), stroke)
                cornerRadius = radiusDp * dp
            }

        val pad = dpv(20)
        var selectedDomain = SettingsStore.getEmailDomain(this).let {
            if (it == EmailSender.OTHER || it in EmailSender.DOMAINS) it else EmailSender.DOMAINS[0]
        }
        var isOther = selectedDomain == EmailSender.OTHER

        fun fieldLabel(text: String, topDp: Int = 10) = TextView(this).apply {
            this.text = text
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF212121.toInt())
            setPadding(0, dpv(topDp), 0, dpv(2))
        }

        // 「分享位置时发送邮件」开关：开启后首页点分享位置，在原有分享弹窗之外静默发一封位置邮件
        val swSendOnShare = SwitchCompat(this).apply {
            text = "分享位置时发送邮件"
            textSize = 16f
            setTextColor(0xFF212121.toInt())
            isChecked = SettingsStore.getEmailSendOnShare(this@MainActivity)
            setPadding(0, dpv(4), 0, dpv(4))
        }
        // 「APP首次启动时发送邮件」开关：开启后每次启动 APP，首次定位且地址解析成功后后台静默发一封位置邮件
        val swAutoShareOnLaunch = SwitchCompat(this).apply {
            text = "APP首次启动时发送邮件"
            textSize = 16f
            setTextColor(0xFF212121.toInt())
            isChecked = SettingsStore.getEmailAutoShareOnLaunch(this@MainActivity)
            setPadding(0, dpv(4), 0, dpv(4))
        }

        // 发件邮箱：前缀输入框 + 右侧域名选择器
        val etFrom = EditText(this).apply {
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setSingleLine()
            setText(SettingsStore.getEmailPrefix(this@MainActivity))
            setSelection(text.length)
            hint = bigSpan(if (isOther) "填写完整地址" else "填写 @ 前面", 14)
        }
        val tvDomain = TextView(this).apply {
            textSize = 16f
            setTextColor(0xFF212121.toInt())
            text = if (isOther) "其他邮箱" else selectedDomain
            background = rounded(0xFFFAFAFA.toInt(), 0xFFC9CED6.toInt(), 1f, 6f)
            setPadding(dpv(10), dpv(5), dpv(10), dpv(5))
        }
        val fromRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        fromRow.addView(etFrom, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        fromRow.addView(tvDomain, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dpv(8) })

        val etPwd = EditText(this).apply {
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            setText(SettingsStore.getEmailPassword(this@MainActivity))
            setSelection(text.length)
            hint = bigSpan("填写登录密码 或 授权码", 14)
        }
        // 密码框右侧眼睛：参考 SmsForwarder（XUI MaterialEditText）
        // 不改变 inputType，只切换 TransformationMethod；聚焦且有内容时才显示图标
        val pwdHiddenMethod = PasswordTransformationMethod.getInstance()
        var pwdVisible = false
        etPwd.setTransformationMethod(pwdHiddenMethod)
        val ivPwdEye = android.widget.ImageView(this@MainActivity).apply {
            setImageResource(R.drawable.ic_eye_off)
            setPadding(dpv(8), dpv(8), dpv(4), dpv(8))
            contentDescription = "显示密码"
            visibility = View.GONE
            setOnClickListener {
                pwdVisible = !pwdVisible
                val start = etPwd.selectionStart.coerceIn(0, etPwd.text.length)
                val end = etPwd.selectionEnd.coerceIn(0, etPwd.text.length)
                etPwd.transformationMethod = if (pwdVisible) null else pwdHiddenMethod
                etPwd.setSelection(start, end)
                setImageResource(if (pwdVisible) R.drawable.ic_eye_on else R.drawable.ic_eye_off)
                contentDescription = if (pwdVisible) "隐藏密码" else "显示密码"
            }
        }
        fun updatePwdEyeVisibility() {
            ivPwdEye.visibility = if (etPwd.hasFocus() && etPwd.text.isNotEmpty()) View.VISIBLE else View.GONE
        }
        etPwd.setOnFocusChangeListener { _, _ -> updatePwdEyeVisibility() }
        etPwd.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (s.isNullOrEmpty()) {
                    // 清空后复位为密文，与 SmsForwarder 一致
                    pwdVisible = false
                    etPwd.transformationMethod = pwdHiddenMethod
                    ivPwdEye.setImageResource(R.drawable.ic_eye_off)
                    ivPwdEye.contentDescription = "显示密码"
                }
                updatePwdEyeVisibility()
            }
        })
        val pwdRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        pwdRow.addView(etPwd, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        pwdRow.addView(ivPwdEye, LinearLayout.LayoutParams(dpv(40), dpv(40)))
        val etNick = EditText(this).apply {
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setText(SettingsStore.getEmailNickname(this@MainActivity))
            setSelection(text.length)
        }

        // 服务器信息（仅「其他邮箱」显示）
        val etHost = EditText(this).apply {
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setText(SettingsStore.getEmailHost(this@MainActivity))
            setSelection(text.length)
            hint = bigSpan("主机", 14)
        }
        val etPort = EditText(this).apply {
            textSize = 16f
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            setText(SettingsStore.getEmailPortText(this@MainActivity))
            setSelection(text.length)
            hint = bigSpan("端口", 14)
        }
        val swSsl = SwitchCompat(this).apply {
            text = "开启 SSL"
            textSize = 15f
            setTextColor(0xFF212121.toInt())
            isChecked = SettingsStore.getEmailSsl(this@MainActivity)
        }
        val swStartTls = SwitchCompat(this).apply {
            text = "开启 StartTLS"
            textSize = 15f
            setTextColor(0xFF212121.toInt())
            isChecked = SettingsStore.getEmailStartTls(this@MainActivity)
        }
        // SSL 与 StartTLS 互斥：打开一个会自动关掉另一个
        swSsl.setOnCheckedChangeListener { _, checked ->
            if (checked && swStartTls.isChecked) swStartTls.isChecked = false
        }
        swStartTls.setOnCheckedChangeListener { _, checked ->
            if (checked && swSsl.isChecked) swSsl.isChecked = false
        }
        val serverBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (isOther) View.VISIBLE else View.GONE
            addView(fieldLabel("服务器信息", 12))
            val hostRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            hostRow.addView(etHost, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            hostRow.addView(etPort, LinearLayout.LayoutParams(dpv(92), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpv(12)
            })
            addView(hostRow)
            val switchRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dpv(8), 0, 0)
            }
            switchRow.addView(swSsl)
            switchRow.addView(swStartTls, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dpv(20) })
            addView(switchRow)
        }

        // 域名下拉：预设域名 + 其他邮箱
        val domainOptions = EmailSender.DOMAINS + "其他邮箱"
        tvDomain.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("发件邮箱域名")
                .setItems(domainOptions.toTypedArray()) { d, which ->
                    d.dismiss()
                    if (which < EmailSender.DOMAINS.size) {
                        selectedDomain = EmailSender.DOMAINS[which]
                        isOther = false
                        tvDomain.text = selectedDomain
                        etFrom.hint = bigSpan("填写 @ 前面", 14)
                        serverBox.visibility = View.GONE
                    } else {
                        selectedDomain = EmailSender.OTHER
                        isOther = true
                        tvDomain.text = "其他邮箱"
                        etFrom.hint = bigSpan("填写完整地址", 14)
                        serverBox.visibility = View.VISIBLE
                    }
                }
                .show()
        }

        // 收件人：每位收件人两行 —— 邮箱地址行（右侧红色 ✕ 删除）+ 下方自己的「收件人昵称」输入行；
        // 只剩一位时清空内容不清行，昵称行跟着一起清空
        val recipientRows = ArrayList<EditText>()
        val recipientNickRows = ArrayList<EditText>()
        val tosBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun addRecipientRow(initial: String = "", initialNick: String = ""): EditText {
            val et = EditText(this).apply {
                textSize = 16f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                setSingleLine()
                setText(initial)
                setSelection(length())
                hint = bigSpan("收件人邮箱地址", 14)
            }
            val etToNick = EditText(this).apply {
                textSize = 15f
                inputType = InputType.TYPE_CLASS_TEXT
                setSingleLine()
                setText(initialNick)
                setSelection(length())
                hint = bigSpan("收件人昵称", 14)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val del = TextView(this).apply {
                text = "✕"
                textSize = 20f
                setTextColor(0xFFE5484D.toInt())
                setPadding(dpv(8), dpv(4), dpv(4), dpv(4))
                setOnClickListener {
                    if (recipientRows.size > 1) {
                        tosBox.removeView(row)
                        tosBox.removeView(etToNick)
                        recipientRows.remove(et)
                        recipientNickRows.remove(etToNick)
                    } else {
                        et.setText("")
                        etToNick.setText("")
                    }
                }
            }
            row.addView(et, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(del, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            tosBox.addView(row)
            tosBox.addView(etToNick)
            recipientRows.add(et)
            recipientNickRows.add(etToNick)
            return et
        }
        val savedTos = SettingsStore.getEmailRecipients(this)
        val savedToNicks = SettingsStore.getEmailRecipientNicknames(this)
        if (savedTos.isEmpty()) addRecipientRow("") else savedTos.forEachIndexed { i, t ->
            addRecipientRow(t, savedToNicks.getOrElse(i) { "" })
        }

        val tvAddTo = TextView(this).apply {
            text = "＋ 添加收件人"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF1E88E5.toInt())
            background = rounded(0xFFF2F8FF.toInt(), 0xFFBCD8F5.toInt(), 1f, 16f)
            setPadding(dpv(12), dpv(4), dpv(12), dpv(4))
            setOnClickListener { addRecipientRow("").requestFocus() }
        }
        val toHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        toHeader.addView(fieldLabel("收件人邮箱"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        toHeader.addView(tvAddTo)

        val etSubject = EditText(this).apply {
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setText(SettingsStore.getEmailSubject(this@MainActivity))
            setSelection(text.length)
        }

        // 底部按钮：取消 / 测试 / 保存
        val tvCancel = TextView(this).apply {
            text = "取消"
            textSize = 18f
            setTextColor(0xFF1E88E5.toInt())
            setPadding(dpv(8), dpv(6), dpv(8), dpv(6))
        }
        val tvTest = TextView(this).apply {
            text = "测试"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF1E88E5.toInt())
            background = rounded(0xFFFFFFFF.toInt(), 0xFF1E88E5.toInt(), 1f, 20f)
            setPadding(dpv(16), dpv(5), dpv(16), dpv(5))
        }
        val tvSave = TextView(this).apply {
            text = "保存"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF1E88E5.toInt())
            setPadding(dpv(8), dpv(6), dpv(8), dpv(6))
        }
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dpv(12), 0, dpv(2))
        }
        buttonRow.addView(tvCancel)
        buttonRow.addView(tvTest, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dpv(10) })
        buttonRow.addView(tvSave, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dpv(10) })

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dpv(6), pad, dpv(10))
            addView(TextView(this@MainActivity).apply {
                text = "邮箱设置"
                textSize = 22f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFF212121.toInt())
                gravity = android.view.Gravity.CENTER
                setPadding(0, 0, 0, dpv(6))
            })
            addView(swSendOnShare)
            addView(swAutoShareOnLaunch)
            addView(fieldLabel("发件邮箱", 4))
            addView(fromRow)
            addView(fieldLabel("登录密码"))
            addView(pwdRow)
            addView(fieldLabel("发件人昵称"))
            addView(etNick)
            addView(serverBox)
            addView(toHeader)
            addView(tosBox)
            addView(fieldLabel("邮件主题"))
            addView(etSubject)
            addView(buttonRow)
        }

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .create()
        tvCancel.setOnClickListener { dialog.dismiss() }

        // 校验并生成配置；失败时标红对应输入框并返回 null
        fun buildConfig(): EmailSender.Config? {
            etFrom.error = null; etPwd.error = null
            etHost.error = null; etPort.error = null
            recipientRows.forEach { it.error = null }

            val fromText = etFrom.text.toString().trim()
            val email: String
            val server: EmailSender.Server
            if (isOther) {
                if (!isValidEmail(fromText)) {
                    etFrom.error = "请填写完整的发件邮箱地址"
                    return null
                }
                email = fromText
                val host = etHost.text.toString().trim()
                if (host.isEmpty()) {
                    etHost.error = "请填写主机"
                    return null
                }
                val port = etPort.text.toString().trim().toIntOrNull()
                if (port == null || port !in 1..65535) {
                    etPort.error = "端口请填 1~65535"
                    return null
                }
                server = EmailSender.Server(host, port, swSsl.isChecked, swStartTls.isChecked)
            } else {
                if (fromText.isEmpty() || fromText.contains('@')) {
                    etFrom.error = "请填写 @ 前面的内容"
                    return null
                }
                email = fromText + selectedDomain
                if (!isValidEmail(email)) {
                    etFrom.error = "发件邮箱格式不正确"
                    return null
                }
                val preset = EmailSender.presetServer(selectedDomain)
                if (preset == null) {
                    etFrom.error = "该域名不支持，请选择其他邮箱手动填写服务器"
                    return null
                }
                server = preset
            }
            val pwd = etPwd.text.toString().trim()
            if (pwd.isEmpty()) {
                etPwd.error = "请填写登录密码 或 授权码"
                return null
            }
            val tos = ArrayList<String>()
            val toNicks = ArrayList<String>()
            for ((i, et) in recipientRows.withIndex()) {
                val s = et.text.toString().trim()
                if (s.isEmpty()) continue
                if (!isValidEmail(s)) {
                    et.error = "邮箱格式不正确"
                    return null
                }
                tos.add(s)
                toNicks.add(recipientNickRows[i].text.toString().trim())
            }
            if (tos.isEmpty()) {
                recipientRows.firstOrNull()?.error = "请至少填写一个收件人邮箱"
                return null
            }
            return EmailSender.Config(
                email = email,
                password = pwd,
                nickname = etNick.text.toString().trim(),
                server = server,
                recipients = tos,
                subject = etSubject.text.toString().trim(),
                recipientNicknames = toNicks
            )
        }

        fun persist(cfg: EmailSender.Config) {
            SettingsStore.setEmailDomain(this, selectedDomain)
            SettingsStore.setEmailPrefix(this, etFrom.text.toString().trim())
            SettingsStore.setEmailPassword(this, cfg.password)
            SettingsStore.setEmailNickname(this, cfg.nickname)
            SettingsStore.setEmailSubject(this, cfg.subject)
            SettingsStore.setEmailRecipients(this, cfg.recipients)
            SettingsStore.setEmailRecipientNicknames(this, cfg.recipientNicknames)
            SettingsStore.setEmailHost(this, etHost.text.toString().trim())
            SettingsStore.setEmailPortText(this, etPort.text.toString().trim())
            SettingsStore.setEmailSsl(this, swSsl.isChecked)
            SettingsStore.setEmailStartTls(this, swStartTls.isChecked)
            SettingsStore.setEmailSendOnShare(this, swSendOnShare.isChecked)
            SettingsStore.setEmailAutoShareOnLaunch(this, swAutoShareOnLaunch.isChecked)
        }

        var sending = false
        tvSave.setOnClickListener {
            if (sending) return@setOnClickListener
            val cfg = buildConfig() ?: return@setOnClickListener
            persist(cfg)
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        tvTest.setOnClickListener {
            if (sending) return@setOnClickListener
            if (!hasFix) {
                bigToast("还没有定位成功，请稍后再试")
                return@setOnClickListener
            }
            val cfg = buildConfig() ?: return@setOnClickListener
            persist(cfg)
            // 测试邮件正文与「分享位置 → 发微信」一致（locationText 默认带地标 name），末尾直接追加「测试」区分
            val body = locationText(true) + "测试"
            sending = true
            tvTest.isEnabled = false
            tvTest.text = "正在发送…"
            Thread {
                val err = try {
                    EmailSender.send(cfg, body)
                    null
                } catch (e: Exception) {
                    e.message ?: "未知错误"
                }
                runOnUiThread {
                    sending = false
                    tvTest.isEnabled = true
                    tvTest.text = "测试"
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val b = androidx.appcompat.app.AlertDialog.Builder(this)
                    if (err == null) {
                        b.setTitle("测试成功")
                            .setMessage("测试邮件已发送，请到收件箱查看。")
                    } else {
                        b.setTitle("测试失败")
                            .setMessage(err)
                    }
                    b.setPositiveButton(bigSpan("知道了", 18), null).show()
                }
            }.start()
        }
        dialog.show()
    }

    /** 地图 Key 设置：填入高德/腾讯 Key 保存到本机，位置采集读取这里的值 */
    private fun showMapKeySetting() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        // 输入框回显已保存的 Key，方便查看/修改；留空 = 清空该家的 Key（见 checkAndSaveKeys）。
        // 未保存过（空）时，灰色 hint 给出各自的申请网址。
        val etAmap = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 15f
            setText(SettingsStore.getAmapKey(this@MainActivity))
            setSelection(text.length)
            // hint 用带字号的 span 单独设成 14sp，输入进去的字是 15sp
            hint = bigSpan("申请网址:console.amap.com", 14)
        }
        val etTencent = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 15f
            setText(SettingsStore.getTencentKey(this@MainActivity))
            setSelection(text.length)
            hint = bigSpan("申请网址:lbs.qq.com", 14)
        }
        val etInterval = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 15f
            setText(SettingsStore.getLocIntervalText(this@MainActivity))
            setSelection(text.length)
        }
        val etDistance = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 15f
            setText(SettingsStore.getMinDistanceText(this@MainActivity))
            setSelection(text.length)
        }
        val etTimeout = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 15f
            setText(SettingsStore.getLocTimeoutText(this@MainActivity))
            setSelection(text.length)
        }
        // 超时框的灰色提示跟着「定位间隔」联动：
        // 间隔留空（手动模式）→ 留空则自动 15 秒；间隔有值 → 留空则自动间隔+5秒
        fun refreshTimeoutHint(intervalText: String) {
            val hasInterval = intervalText.trim().toLongOrNull()?.let { it >= 5L } == true
            etTimeout.hint = bigSpan(
                if (hasInterval) "留空则自动间隔+5秒" else "留空则自动 15 秒", 14
            )
        }
        refreshTimeoutHint(SettingsStore.getLocIntervalText(this@MainActivity))
        // 输入框下方只留三个定位参数的说明（仅删掉用户指定的「XX：单位X」前缀，其余原样保留）
        val intervalTip = TextView(this).apply {
            text = "默认 15；留空则手动——只在点「重新定位」或回到前台时定位一次。"
            textSize = 14f
            setTextColor(android.graphics.Color.GRAY)
            setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        val distanceTip = TextView(this).apply {
            text = "默认 5；指移动满该距离才刷新位置，配合间隔一起生效。留空按 5 米。"
            textSize = 14f
            setTextColor(android.graphics.Color.GRAY)
            setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        // 超时说明统一成一句，不再随间隔分两套说法
        val timeoutTip = TextView(this).apply {
            text = "超过这个时间还没定位成功，会出失败原因；填太短可能会误报。"
            textSize = 14f
            setTextColor(android.graphics.Color.GRAY)
            setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        etInterval.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                // 间隔变化只影响超时框的灰色提示（自动 15 秒 / 间隔+5 秒）
                refreshTimeoutHint(s?.toString() ?: "")
            }
        })
        // 标题统一黑色、括号前加粗、括号及括号内不加粗（复用 labelWithNote）
        fun fieldLabel(main: String, note: String, topDp: Int = 0): TextView =
            TextView(this@MainActivity).apply {
                text = labelWithNote(main, note)
                textSize = 16f
                setTextColor(0xFF000000.toInt())
                setPadding(0, (topDp * resources.displayMetrics.density).toInt(), 0, 0)
            }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(fieldLabel("高德Key", "（Web服务）"))
            addView(etAmap)
            addView(fieldLabel("腾讯Key", "（WebService）", 12))
            addView(etTencent)
            addView(fieldLabel("定位间隔", "（秒）", 8))
            addView(etInterval)
            addView(intervalTip)
            addView(fieldLabel("定位距离", "（米）", 8))
            addView(etDistance)
            addView(distanceTip)
            addView(fieldLabel("定位超时", "（秒）", 8))
            addView(etTimeout)
            addView(timeoutTip)
        }
        val settingDialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("地图 Key 与定位设置")
            .setView(box)
            // 先设 null，校验逻辑放到 OnShowListener 里，失败时可保留弹窗让用户直接改
            .setPositiveButton(bigSpan("保存", 16), null)
            .setNegativeButton(bigSpan("取消", 16), null)
            .create()
        settingDialog.setOnShowListener {
            settingDialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener {
                    val amap = etAmap.text.toString().trim()
                    val tencent = etTencent.text.toString().trim()
                    val interval = etInterval.text.toString().trim()
                    val distance = etDistance.text.toString().trim()
                    val timeout = etTimeout.text.toString().trim()
                    // 定位间隔：留空=手动模式；填了必须是 5~600 秒的整数
                    if (interval.isNotEmpty()) {
                        val sec = interval.toLongOrNull()
                        if (sec == null || sec < 5L || sec > 600L) {
                            etInterval.error = "定位间隔请填 5~600 秒，或留空手动定位"
                            Toast.makeText(
                                this@MainActivity,
                                "定位间隔请填 5~600 秒，或留空手动定位",
                                Toast.LENGTH_SHORT
                            ).show()
                            return@setOnClickListener  // 校验失败：不关闭弹窗，让用户直接改
                        }
                    }
                    // 定位距离：填了必须是 1~1000 米；留空按默认 5 米
                    if (distance.isNotEmpty()) {
                        val meters = distance.toFloatOrNull()
                        if (meters == null || meters < 1f || meters > 1000f) {
                            etDistance.error = "定位距离请填 1~1000 米，或留空按 5 米"
                            Toast.makeText(
                                this@MainActivity,
                                "定位距离请填 1~1000 米，或留空按 5 米",
                                Toast.LENGTH_SHORT
                            ).show()
                            return@setOnClickListener
                        }
                    }
                    // 定位超时：留空=自动（间隔+5秒）；填了必须 5~180 秒，太短会误报失败
                    if (timeout.isNotEmpty()) {
                        val sec = timeout.toLongOrNull()
                        if (sec == null || sec < 5L || sec > 180L) {
                            etTimeout.error = "请填 5~180 秒，或留空自动"
                            Toast.makeText(
                                this@MainActivity,
                                "定位超时请填 5~180 秒，或留空自动",
                                Toast.LENGTH_SHORT
                            ).show()
                            return@setOnClickListener
                        }
                    }
                    settingDialog.dismiss()
                    checkAndSaveKeys(amap, tencent, interval, distance, timeout)
                }
        }
        settingDialog.show()
        addMaintenanceLinks(settingDialog)
    }

    /**
     * 在弹窗按钮栏「取消」左边插入两个小灰字入口：备份 / 导出日志。
     *
     * 这两项不是给老人用的：放在这里不占主菜单，也不会像放在内容区那样被滚动区挡住。
     * 做法是取「取消」按钮的父容器（按钮栏 LinearLayout），把自己的行插到它前面，
     * 这样不管主题里按钮怎么排，位置都在「取消」左侧。
     */
    private fun addMaintenanceLinks(dialog: androidx.appcompat.app.AlertDialog) {
        val negative = try {
            dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)
        } catch (_: IllegalStateException) {
            null
        }
        val panel = negative?.parent as? android.view.ViewGroup
        if (negative == null || panel == null) {
            return
        }
        val dp = resources.displayMetrics.density
        fun link(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(0xFF000000.toInt())
            gravity = android.view.Gravity.CENTER
            // 文字小灰字不显眼，但点击区域给足，免得手指按不准
            setPadding((10f * dp).toInt(), (10f * dp).toInt(), (10f * dp).toInt(), (10f * dp).toInt())
            setOnClickListener { onClick() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(link("备份") {
                showBackupMenu()
            })
            addView(link("导出日志") {
                showLogExport()
            })
        }
        // 插到按钮栏最前面（第一个是占位 Space，靠它把按钮推到右边）：
        // 这样两个入口贴在左边，右侧仍是「取消 保存」，与按钮同一行的垂直中线上。
        panel.addView(
            row, 0,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        )
    }

    /**
     * 保存地图 Key 前先联网校验可用性：用固定坐标真实请求一次对应服务，
     * 按返回码判断 Key 是否有效。网络请求放后台线程，避免卡住界面。
     * 输入框留空 = 清空该家的 Key；填入新值才更新并校验。
     */
    private fun checkAndSaveKeys(
        amap: String, tencent: String, interval: String, distance: String, timeout: String
    ) {
        // 定位间隔/距离/超时是本地设置，无需联网校验，先存下来
        // （间隔空=手动；距离空回退默认5米；超时空=自动取「间隔+5秒」）
        SettingsStore.setLocIntervalText(this, interval)
        SettingsStore.setMinDistanceText(this, distance)
        SettingsStore.setLocTimeoutText(this, timeout)
        failureGuideShown = false   // 设置变更后给一次新的失败引导机会

        // 输入框留空即清空对应 Key
        if (amap.isEmpty() && tencent.isEmpty()) {
            doSaveKeys(amap, tencent)
            return
        }
        // 校验中进度框：不可点外部取消，避免校验结果回来时界面状态混乱
        val waiting = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("正在校验 Key")
            .setMessage("正在联网测试填写的 Key，请稍候…")
            .setCancelable(false)
            .show()
        // 复用 poiExecutor（单线程，与地址解析分离），网络请求不占主线程
        poiExecutor.execute {
            val amapResult = if (amap.isNotEmpty()) ReverseGeocoder.checkKey("amap", amap) else null
            val tencentResult = if (tencent.isNotEmpty()) ReverseGeocoder.checkKey("tencent", tencent) else null
            runOnUiThread {
                try { waiting.dismiss() } catch (_: Exception) { }
                if (isFinishing || isDestroyed) return@runOnUiThread

                val lines = mutableListOf<String>()
                var allOk = true
                if (amapResult != null) {
                    lines.add("高德：${amapResult.message}")
                    if (!amapResult.ok) allOk = false
                }
                if (tencentResult != null) {
                    lines.add("腾讯：${tencentResult.message}")
                    if (!tencentResult.ok) allOk = false
                }
                if (allOk) {
                    doSaveKeys(amap, tencent)
                    Toast.makeText(this, "校验通过，已保存并重新定位", Toast.LENGTH_SHORT).show()
                } else {
                    // 有 Key 不可用：把每家结果列出来提示，由用户决定是否仍保存
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("Key 校验结果")
                        .setMessage(lines.joinToString("\n") + "\n\n校验不通过将无法使用该家的地址解析，是否仍要保存？")
                        .setPositiveButton("仍然保存") { _, _ ->
                            doSaveKeys(amap, tencent)
                            Toast.makeText(this, "已保存并重新定位", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("返回修改", null)
                        .show()
                }
            }
        }
    }

    /** 真正写入 Key 并用新 Key 重新定位 */
    private fun doSaveKeys(amap: String, tencent: String) {
        SettingsStore.setAmapKey(this, amap)
        SettingsStore.setTencentKey(this, tencent)
        // 用新 Key 重新取地址：重置解析坐标记录，重新走一次定位
        lastGeoAt = 0L
        requestLocation()
    }

    /** 运行日志：不显示全文，只保留「清空」与「导出到下载目录」两个操作，左下角带测试开关 */
    @SuppressLint("InflateParams")
    private fun showLogExport() {
        val view = layoutInflater.inflate(R.layout.view_net_only_switch, null)
        val sw = view.findViewById<SwitchCompat>(R.id.swNetOnly)
        sw.isChecked = netOnlyTest
        sw.setOnCheckedChangeListener { _, checked ->
            netOnlyTest = checked
            AppLogger.log("LOC", "测试开关：仅用网络定位 " + if (checked) "已打开" else "已关闭")
            // 立刻按新的 provider 重新注册监听，不用等下一次刷新
            requestLocation()
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("运行日志")
            .setMessage("日志已自动记录在本机，导出为 txt 后可在「下载」目录查看。")
            .setView(view)
            .setPositiveButton("导出到下载目录") { _, _ -> exportLogToDownloads() }
            .setNegativeButton("清空") { _, _ -> AppLogger.clear() }
            .show()
    }

    /**
     * 把文本写进公共「下载」目录：日志导出与备份导出共用。
     *
     * @return true=已写入；false=Android 9 及以下缺存储权限，已发起申请，需在权限回调里重试
     * @throws Exception 写入失败（创建文件失败、磁盘不可写等）
     */
    private fun saveToDownloads(
        fileName: String,
        mime: String,
        content: String,
        permRequestCode: Int
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+：MediaStore 写入 Download 集合，无需存储权限
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw Exception("创建文件失败")
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
            } ?: throw Exception("写入文件失败")
            return true
        }
        // Android 9 及以下：需要 WRITE_EXTERNAL_STORAGE 权限
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), permRequestCode
            )
            return false
        }
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        java.io.File(dir, fileName).writeText(content, Charsets.UTF_8)
        return true
    }

    /** 导出日志为 txt 到公共「下载」目录：Android 10+ 用 MediaStore 免权限，旧版走存储权限 */
    private fun exportLogToDownloads() {
        val content = AppLogger.getLogText()
        if (content.isBlank()) {
            Toast.makeText(this, "暂无日志可导出", Toast.LENGTH_SHORT).show()
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        val fileName = "我在哪-运行日志-$stamp.txt"
        try {
            if (!saveToDownloads(fileName, "text/plain", content, 200)) return
            Toast.makeText(this, "日志已导出到「下载/$fileName」", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * 备份：导出/导入地图 Key、联系人、常用位置（导航地址）、邮箱设置。
     * 这项不是给老人用的功能，全部用正常字号，不做老人大字适配。
     */
    private fun showBackupMenu() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("备份")
            .setMessage(
                "备份内容：地图 Key、联系人姓名和号码、常用位置（导航地址）、邮箱设置。\n\n" +
                    "导出：存成一个备份文件到「下载」目录，换手机时可以拷过去。\n" +
                    "导入：从备份文件恢复，会覆盖当前已填的内容。"
            )
            .setPositiveButton("导出备份") { _, _ -> exportBackup() }
            .setNeutralButton("导入备份") { _, _ -> importBackup() }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 邮箱设置里是否填过内容（不含两个发送开关），用于导出前的空内容检查与「备份已导出」提示 */
    private fun hasEmailSetting(): Boolean =
        SettingsStore.getEmailPrefix(this).isNotEmpty() ||
            SettingsStore.getEmailPassword(this).isNotEmpty() ||
            SettingsStore.getEmailNickname(this).isNotEmpty() ||
            SettingsStore.getEmailSubject(this).isNotEmpty() ||
            SettingsStore.getEmailRecipients(this).isNotEmpty() ||
            SettingsStore.getEmailHost(this).isNotEmpty() ||
            SettingsStore.getEmailPortText(this).isNotEmpty()

    /** 导出备份到「下载」目录；Android 9 及以下缺存储权限时先申请，回调里重试 */
    private fun exportBackup() {
        val amap = SettingsStore.getAmapKey(this)
        val tencent = SettingsStore.getTencentKey(this)
        val name = SettingsStore.getSmsName(this)
        val number = SettingsStore.getSmsTo(this)
        val places = PlacesStore.all(this).filterNotNull()
        val hasEmail = hasEmailSetting()
        if (amap.isEmpty() && tencent.isEmpty() && name.isEmpty() &&
            number.isEmpty() && places.isEmpty() && !hasEmail
        ) {
            Toast.makeText(this, "现在什么都还没填，没有可备份的内容", Toast.LENGTH_LONG).show()
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        val fileName = "我在哪-备份-$stamp.json"
        try {
            val json = Backup.buildJson(this)
            if (!saveToDownloads(fileName, "application/json", json, 201)) return
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("备份已导出")
                .setMessage(
                    "文件在「下载」目录，名字是：\n$fileName\n\n" +
                        "换手机时把这个文件拷到新手机上，用「导入备份」恢复即可。"
                )
                .setPositiveButton("知道了", null)
                .show()
        } catch (e: Exception) {
            Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** 选备份文件（系统文件选择器，无需存储权限） */
    private fun importBackup() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            // 不同文件管理器对 .json 的识别不一样，多列几个类型提高可选中率
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/json", "text/plain", "application/octet-stream")
            )
        }
        try {
            startActivityForResult(intent, 400)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "没找到文件管理器，无法选择备份文件", Toast.LENGTH_LONG).show()
        }
    }

    /** 读到备份文件后先解析并让用户确认，再覆盖当前设置 */
    private fun onBackupFilePicked(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (e: Exception) {
            Toast.makeText(this, "读取备份文件失败：${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        if (text.isNullOrBlank()) {
            Toast.makeText(this, "这个文件是空的，读不到备份内容", Toast.LENGTH_LONG).show()
            return
        }
        val data = try {
            Backup.parse(text)
        } catch (e: Exception) {
            Toast.makeText(this, "导入失败：${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        // 确认弹窗里显示完整内容，不打码：用户要看着原文核对「是不是我要恢复的那份」，
        // 打码后 Key 只剩前后几位反而没法判断。日志里仍然打码（日志会被导出、外发）。
        val amapText = data.amapKey.ifEmpty { "空" }
        val tencentText = data.tencentKey.ifEmpty { "空" }
        val contactText = when {
            data.smsName.isEmpty() && data.smsNumber.isEmpty() -> "空"
            data.smsNumber.isEmpty() -> data.smsName
            data.smsName.isEmpty() -> data.smsNumber
            else -> "${data.smsName}  ${data.smsNumber}"
        }
        val placesText = if (data.places.isEmpty()) {
            "空"
        } else {
            data.places.joinToString("\n") { p ->
                val poi = if (p.poiName.isEmpty()) "" else "（${p.poiName}）"
                "${p.slot}. ${p.name}$poi"
            }
        }
        val emailBlock = if (data.email == null) {
            "邮箱设置：无"
        } else {
            val e = data.email
            val fromFull = if (e.domain == EmailSender.OTHER) e.from else e.from + e.domain
            val sb = StringBuilder()
            sb.append("邮箱设置：\n")
            sb.append("发件邮箱：").append(fromFull.ifEmpty { "空" }).append("\n")
            sb.append("登录密码：").append(if (e.password.isEmpty()) "空" else "已填").append("\n")
            sb.append("发件人昵称：").append(e.nickname.ifEmpty { "空" }).append("\n")
            if (e.recipients.isEmpty()) {
                sb.append("收件人：空\n")
            } else {
                sb.append("收件人：\n")
                e.recipients.forEachIndexed { i, addr ->
                    val nick = e.nicknames.getOrElse(i) { "" }
                    sb.append("  ").append(if (nick.isEmpty()) addr else "$nick <$addr>").append("\n")
                }
            }
            sb.append("邮件主题：").append(e.subject.ifEmpty { "空（默认：我在哪APP）" })
            if (e.domain == EmailSender.OTHER) {
                sb.append("\n其他邮箱服务器：")
                    .append(e.host.ifEmpty { "空" }).append(":").append(e.port.ifEmpty { "空" })
                    .append("  SSL ").append(if (e.ssl) "开" else "关")
                    .append("  StartTLS ").append(if (e.startTls) "开" else "关")
            }
            sb.toString()
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("确认导入")
            .setMessage(
                "备份文件里的内容：\n\n" +
                    "高德 Key：$amapText\n" +
                    "腾讯 Key：$tencentText\n" +
                    "联系人：$contactText\n" +
                    "常用位置：$placesText\n\n" +
                    emailBlock + "\n\n" +
                    "导入后会覆盖现在填的内容。"
            )
            .setPositiveButton("导入") { _, _ -> applyBackup(data) }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 写入备份内容：Key 变了就重新取地址，立刻能看到效果 */
    private fun applyBackup(data: Backup.Data) {
        Backup.apply(this, data)
        Toast.makeText(
            this,
            "备份已导入，常用位置 ${data.places.size} 个，正在重新定位…",
            Toast.LENGTH_LONG
        ).show()
        // 用恢复后的 Key 重新解析当前地址
        lastGeoAt = 0L
        requestLocation()
    }

    /** 设置发短信时的默认收件人（姓名 + 号码），只保存在本机 */
    private fun showSmsNumberSetting() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val savedName = SettingsStore.getSmsName(this)
        val savedNumber = SettingsStore.getSmsTo(this)
        val etName = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 22f
            setText(savedName)
            setSelection(text.length)
            hint = "收件人姓名（选填）"
        }
        val etNumber = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 22f
            setText(savedNumber)
            setSelection(text.length)
            hint = "收件人号码"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(etName)
            addView(etNumber)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(bigBoldSpan("短信默认号码", 26))
            .setView(box)
            .setPositiveButton(bigSpan("保存", 22)) { _, _ ->
                val name = etName.text.toString().trim()
                val number = etNumber.text.toString().trim()
                    .replace(Regex("[\\s-]"), "")
                if (number.isNotBlank() && !number.matches(Regex("\\+?\\d{5,20}"))) {
                    bigToast("号码格式不对，请重新输入")
                    return@setPositiveButton
                }
                SettingsStore.setSmsTo(this, number)
                // 号码清空时姓名也没意义，一并清掉
                SettingsStore.setSmsName(this, if (number.isBlank()) "" else name)
                Toast.makeText(
                    this,
                    when {
                        number.isBlank() -> "已清空，发短信时自己选联系人"
                        name.isNotBlank() -> "已保存：$name $number"
                        else -> "已保存默认号码"
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(bigSpan("取消", 22), null)
            .show()
    }

    /** 常用位置管理：列出 5 个槽位，未设置的显示「未设置」 */
    private fun showPlacesManager() {
        val places = PlacesStore.all(this)
        val dp = resources.displayMetrics.density
        // 系统列表 setItems 的字号改不了，这里自己拼一份大字列表：
        // 老人从「导航 → 去设置」进来时能看清，已设项深色、未设项浅灰。
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (6 * dp).toInt(), (20 * dp).toInt(), (2 * dp).toInt())
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(bigSpan("常用位置", 24))
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setPositiveButton(bigSpan("关闭", 22), null)
            .create()

        places.forEachIndexed { i, p ->
            val color = if (p == null) 0xFF9E9E9E.toInt() else 0xFF212121.toInt()
            // 编号单独占一列（38dp 固定宽），名称统一从同一位置开始：
            // 原来把「1.」和名称拼成一个字符串，1~5 的字宽不同会左右错位。
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setPadding(0, (16 * dp).toInt(), 0, (16 * dp).toInt())
                setOnClickListener {
                    dialog.dismiss()
                    showPlaceEditor(i + 1, p)
                }
            }
            row.addView(TextView(this).apply {
                text = "${i + 1}."
                textSize = 22f
                setTextColor(color)
                minWidth = (38 * dp).toInt()
            })
            row.addView(TextView(this).apply {
                text = p?.name ?: "未设置"
                textSize = 22f
                setTextColor(color)
            })
            list.addView(row)
        }
        dialog.show()
    }

    /** 编辑单个槽位：改名（选填）/ 用当前位置设定 / 手输经纬度 / 手动输入地址 / 清空 */
    private fun showPlaceEditor(index: Int, place: PlacesStore.Place?) {
        val view = layoutInflater.inflate(R.layout.dialog_place_editor, null)
        val etName = view.findViewById<android.widget.EditText>(R.id.etPlaceName)
        val tvCoord = view.findViewById<TextView>(R.id.tvPlaceCoord)
        val tvPreview = view.findViewById<TextView>(R.id.tvPoiPreview)
        // 两行输入框右侧有按钮，提示语按 0.9 倍字号显示：小屏也能整句露出、不被截断
        shrinkHint(view.findViewById(R.id.etCoord))
        shrinkHint(view.findViewById(R.id.etAddress))
        // 名称框正文 22sp，提示语缩到 17sp，和上面两行搜索框的提示一样大
        shrinkHint(etName, 17f / 22f)
        // 两行分组标题：只有主文案加粗，括号里的说明保持常规字重
        view.findViewById<TextView>(R.id.tvNameLabel).text = labelWithNote("名称", "（只在列表显示）")
        view.findViewById<TextView>(R.id.tvSearchLabel).text = labelWithNote("地址或坐标搜索", "（二选一）")
        etName.setText(place?.name.orEmpty())
        etName.setSelection(etName.text.length)

        // 编辑中的临时坐标（WGS-84）和地图实际名称；初始用已存的值
        var lat = place?.lat ?: 0.0
        var lng = place?.lng ?: 0.0
        var mapName = place?.poiName.orEmpty()
        fun refreshCoord() {
            tvCoord.text = if (lat != 0.0 && lng != 0.0)
                "坐标：${formatCoord(lat)}, ${formatCoord(lng)}"
            else "坐标：未设置"
        }
        refreshCoord()
        if (mapName.isNotBlank()) {
            tvPreview.visibility = android.view.View.VISIBLE
            tvPreview.text = "当前地图名称：$mapName\n导航将按此名称显示"
        }

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(bigSpan("位置 $index", 24))
            .setView(view)
            .setNegativeButton(bigSpan("取消", 22), null)
            .setPositiveButton(bigSpan("保存", 22), { _, _ ->
                if (lat == 0.0 || lng == 0.0) {
                    bigToast("请先设定坐标：用当前位置、按地址，或直接输经纬度")
                    return@setPositiveButton
                }
                // 名称选填：不填就用地图实际名称；再没有就用坐标本身当名字，
                // 这样列表里仍然看得见是哪个点，不必强制老人想名字。
                val name = etName.text.toString().trim().ifBlank {
                    mapName.ifBlank { String.format(Locale.CHINA, "%.3f,%.3f", lat, lng) }
                }
                PlacesStore.set(this, index, name, lat, lng, mapName)
                bigToast("已保存")
            })
            .create()

        // 按坐标反查地图名称：手输坐标和「用当前位置」都走这一条，行为才一致。
        // POI 名优先（小区/园区/楼宇），只有详细地址时 found 仍是地址，但 mapName 不填，
        // 免得导航里出现一整串地址当地标。名称框已经自己写过就不覆盖。
        fun lookupMapName(pLat: Double, pLng: Double, onResult: (String?, Boolean) -> Unit) {
            poiExecutor.execute {
                val r = ReverseGeocoder.resolveFull(this, pLat, pLng)
                val poi = r.placeName?.takeIf { it.isNotBlank() }
                val found = poi ?: r.address?.takeIf { it.isNotBlank() }
                runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (found == null) {
                        onResult(null, false)
                        return@runOnUiThread
                    }
                    mapName = poi.orEmpty()
                    val autoFilled = etName.text.toString().isBlank()
                    if (autoFilled) {
                        etName.setText(found)
                        etName.setSelection(etName.text.length)
                    }
                    onResult(found, autoFilled)
                }
            }
        }

        // 用当前位置设定：坐标取当前定位，再反查一次地图名称自动填进「名称」
        view.findViewById<android.view.View>(R.id.btnUseCurrent).setOnClickListener {
            if (!hasFix) {
                bigToast("还没有定位到位置")
            } else {
                lat = currentLat
                lng = currentLng
                mapName = ""
                refreshCoord()
                tvPreview.visibility = android.view.View.VISIBLE
                tvPreview.text = "已按当前位置设定坐标\n正在查地图名称…"
                bigToast("已填入当前位置")
                lookupMapName(lat, lng) { found, autoFilled ->
                    tvPreview.text = buildString {
                        append("已按当前位置设定坐标\n")
                        if (found == null) {
                            append("没查到地图名称，可自己写名称或留空")
                        } else {
                            append("地图名称：$found")
                            if (!autoFilled) append("\n（名称已自己填过，没有覆盖）")
                        }
                        append("\n确认无误后点右下角「保存」")
                    }
                }
            }
        }

        // 直接手输经纬度：只有坐标、不知道地址名时用（比如别人发来的一串坐标）。
        // 坐标设好后再反查一次地图名称，自动填进「名称」，省得老人自己想名字。
        val etCoord = view.findViewById<android.widget.EditText>(R.id.etCoord)
        val btnFromCoord = view.findViewById<android.view.View>(R.id.btnFromCoord)
        // 长按坐标搜索：直接拿输入框里的经纬度打开高德指定点，不设定、不保存、不反查
        btnFromCoord.setOnLongClickListener {
            val parsed = parseCoordInput(etCoord.text.toString())
            if (parsed == null) {
                bigToast("请按「纬度, 经度」写，例如 39.90800, 116.39700")
            } else {
                openCoordInGaode(parsed.first, parsed.second)
            }
            true // 吃掉长按，避免同时触发普通「坐标搜索」点击
        }
        btnFromCoord.setOnClickListener {
            val parsed = parseCoordInput(etCoord.text.toString())
            if (parsed == null) {
                bigToast("请按「纬度, 经度」写，例如 39.90800, 116.39700")
                return@setOnClickListener
            }
            val pLat = parsed.first
            val pLng = parsed.second
            lat = pLat
            lng = pLng
            mapName = ""
            refreshCoord()
            tvPreview.visibility = android.view.View.VISIBLE
            // 坐标统一只在下面那行显示一次，这里只说「选了什么、要不要保存」
            tvPreview.text = "已按经纬度设定坐标\n正在查地图名称…"
            bigToast("已按经纬度设定坐标")

            lookupMapName(pLat, pLng) { found, autoFilled ->
                tvPreview.text = buildString {
                    append("已按经纬度设定坐标\n")
                    if (found == null) {
                        append("没查到地图名称，可自己写名称或留空")
                    } else {
                        append("地图名称：$found")
                        // 名称框已经自己写过就不覆盖，免得冲掉「家」「医院」这种自己起的名
                        if (!autoFilled) append("\n（名称已自己填过，没有覆盖）")
                    }
                    append("\n确认无误后点右下角「保存」")
                }
                if (found != null) bigToast(if (autoFilled) "已填入地图名称" else "已查到地图名称")
            }
        }

        // 按名称搜索 POI（高德主腾讯备）→ 列候选 → 选中后预览确认
        val etAddress = view.findViewById<android.widget.EditText>(R.id.etAddress)
        view.findViewById<android.view.View>(R.id.btnFromAddress).setOnClickListener {
            val kw = etAddress.text.toString().trim()
            if (kw.isEmpty()) {
                bigToast("请先填入地址")
                return@setOnClickListener
            }
            // 只认第一个明确写出的「××市」：成都市南充 → 在成都搜「南充」，
            // 南充市成都 → 在南充搜「成都」。没写「市」（如北京朝阳区）不认，
            // 仍走老逻辑：优先搜当前定位所在城市，宽松优先不锁死。
            val parsedCity = ReverseGeocoder.parseCity(kw)
            val searchKw = parsedCity?.keyword ?: kw
            val cLat = currentLat
            val cLng = currentLng
            val fixOk = hasFix
            bigToast("正在搜索地点…")
            poiExecutor.execute {
                val city = parsedCity?.city
                    ?: if (fixOk) ReverseGeocoder.cityName(this, cLat, cLng) else ""
                val strict = parsedCity != null
                val outcome = ReverseGeocoder.searchPoi(this, searchKw, city, strict)
                val pois = outcome.list
                runOnUiThread {
                    if (pois.isEmpty()) {
                        // 空列表的原因不一样，提示要分开：没填 Key 时改写法、查网络都是白费劲
                        bigToast(
                            when (outcome.fail) {
                                ReverseGeocoder.PoiFail.NO_KEY ->
                                    "还没填地图 Key，地址搜索用不了\n可改用坐标搜索，或到设置里填写 Key"
                                ReverseGeocoder.PoiFail.BAD_KEY ->
                                    "地图 Key 无效或已过期，请到设置里检查"
                                ReverseGeocoder.PoiFail.NETWORK ->
                                    "网络不通，地址搜索要联网，请检查网络"
                                else ->
                                    if (strict) "在$city 没搜到「$searchKw」，请确认城市是否写对"
                                    else "没搜到「$searchKw」\n可在前面加上城市再试，如「杭州市 $searchKw」"
                            }
                        )
                        return@runOnUiThread
                    }
                    val labels = pois.map { p ->
                        if (p.address.isNotBlank()) "${p.name}\n    ${p.address}" else p.name
                    }.toTypedArray()
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        // 只在用户明确写了「××市」（严格限定）时标题才带城市；
                        // 没写城市时虽然优先当前城市，但结果是全国范围，标题就不带括号，
                        // 免得写着成都市却列一堆南充、北京的地点，让人看不懂
                        .setTitle(if (strict) "选择搜索到的地点（$city）" else "选择搜索到的地点")
                        .setItems(labels) { _, which ->
                            val p = pois[which]
                            lat = p.lat
                            lng = p.lng
                            mapName = p.name   // 导航目的地名用地图实际名称，不用上面填的本地名称
                            refreshCoord()
                            tvPreview.visibility = android.view.View.VISIBLE
                            // 坐标只在下面「坐标：」那一行显示，这里不重复，免得两处都写一遍
                            val lines = mutableListOf("已选：${p.name}")
                            if (p.address.isNotBlank()) lines.add(p.address)
                            lines.add("导航将按此地图名称显示，确认无误后点右下角「保存」")
                            tvPreview.text = lines.joinToString("\n")
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }

        // 清空槽位
        view.findViewById<android.view.View>(R.id.btnClearPlace).setOnClickListener {
            PlacesStore.clear(this, index)
            dialog.dismiss()
            bigToast("已清空位置 $index")
        }

        dialog.show()
    }

    /**
     * 把输入框的提示语按比例缩小显示（默认 0.9 倍），正文输入仍是原字号。
     * 提示语不参与输入，宁可小一点也要整句看得完，不被右侧按钮挤成半截。
     */
    private fun shrinkHint(et: EditText, scale: Float = 0.9f) {
        val hint = et.hint ?: return
        et.hint = SpannableString(hint.toString()).apply {
            setSpan(RelativeSizeSpan(scale), 0, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /**
     * 分组标题 + 括号说明：只有前面的标题加粗，括号里的补充说明保持常规字重，
     * 免得整行都粗、看不出哪个是重点。
     */
    private fun labelWithNote(main: String, note: String): CharSequence {
        return SpannableStringBuilder(main + note).apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, main.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /**
     * 解析手输的经纬度。整串必须正好是「纬度, 经度」两个数，
     * 分隔符支持中英文逗号、分号、斜杠、顿号、空格；
     * 有人习惯写成「经度, 纬度」，第一个数超过 ±90 时自动调换回来。
     * 小数部分允许 1~10 位；数量不对、越界、或正好落在 (0,0) 都返回 null
     * （(0,0) 是空值哨兵，存进去会被当成未设置）。
     */
    private fun parseCoordInput(raw: String): Pair<Double, Double>? {
        val pattern = Regex(
            """^\s*(-?\d{1,3}(?:\.\d{1,10})?)\s*[,，;；/|、\s]\s*(-?\d{1,3}(?:\.\d{1,10})?)\s*[,，;；/|、\s]*$"""
        )
        val m = pattern.find(raw) ?: return null
        var a = m.groupValues[1].toDoubleOrNull() ?: return null
        var b = m.groupValues[2].toDoubleOrNull() ?: return null
        if (kotlin.math.abs(a) > 90.0 && kotlin.math.abs(b) <= 90.0) {
            val t = a
            a = b
            b = t
        }
        if (kotlin.math.abs(a) > 90.0 || kotlin.math.abs(b) > 180.0) return null
        if (a == 0.0 || b == 0.0) return null
        return a to b
    }

    /**
     * 坐标显示：按实际数值输出、去掉末尾多余的 0，最多保留 10 位小数。
     * 输入几位就显示几位（整数则不带小数点），不再写死 %.5f 把精度截掉。
     * BigDecimal.valueOf 走 Double.toString 的最短表示，不会带出二进制浮点尾数。
     */
    private fun formatCoord(v: Double): String =
        java.math.BigDecimal.valueOf(v)
            .setScale(10, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toPlainString()

    /** 分享弹窗里点「导航到常用位置」：只列出已设置的槽位，点名称直接步行导航 */
    private fun showNavigatePicker() {
        val places = PlacesStore.all(this)
        val setIndices = places.mapIndexed { i, p -> i to p }.filter { it.second != null }
        if (setIndices.isEmpty()) {
            // 一个都没设：不要只提示「去别处设置」让老人自己找路，
            // 直接给一个「去设置」按钮，点了就进常用位置管理，设好回来即可导航。
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(bigSpan("还没有常用位置", 24))
                .setMessage(
                    bigSpan(
                        "先设好至少一个常用位置，以后点一下就能导航。",
                        20
                    )
                )
                .setPositiveButton(bigSpan("去设置", 22)) { _, _ ->
                    AppLogger.log("NAV", "常用位置为空，从导航弹窗跳转去设置")
                    showPlacesManager()
                }
                .setNegativeButton(bigSpan("取消", 22), null)
                .show()
            return
        }
        // 自定义大字布局（老人用）：标题醒目，每个位置做成一个大按钮
        val view = layoutInflater.inflate(R.layout.dialog_navigate_picker, null)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(view)
            .create()
        val container = view.findViewById<android.widget.LinearLayout>(R.id.navPlacesContainer)
        val amapIcon = amapAppIcon()
        setIndices.forEach { entry ->
            val item = layoutInflater.inflate(R.layout.item_nav_place, container, false)
            val name = "${entry.second!!.name}（${entry.first + 1}）"
            item.findViewById<android.widget.TextView>(R.id.navItemName).text = name
            amapIcon?.let { item.findViewById<android.widget.ImageView>(R.id.navItemIcon).setImageDrawable(it) }
            item.setOnClickListener {
                dialog.dismiss()
                showTravelModePicker(entry.second!!)
            }
            container.addView(item)
        }
        view.findViewById<android.view.View>(R.id.btnCancelNav).setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    /** 选完常用位置后，再选步行 / 骑行，然后调高德导航 */
    private fun showTravelModePicker(place: PlacesStore.Place) {
        if (isFinishing || isDestroyed) return
        val view = layoutInflater.inflate(R.layout.dialog_navigate_picker, null)
        // 复用列表弹窗布局，改成方式选择：标题、副标题、两个大按钮、取消
        view.findViewById<android.widget.TextView>(R.id.navTitle)?.text = "怎么去？"
        view.findViewById<android.widget.TextView>(R.id.navHint)?.text =
            "要去：${place.name.ifBlank { place.poiName.ifBlank { "目的地" } }}"
        val container = view.findViewById<android.widget.LinearLayout>(R.id.navPlacesContainer)
        container.removeAllViews()
        // 方式按钮：蓝底 + 图标与文字整体居中（图标无底板）
        val modes = listOf(
            Triple("走路", R.drawable.ic_walk, 2),
            Triple("骑车", R.drawable.ic_bike, 3),
            Triple("公交", R.drawable.ic_bus, 1)
        )
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(view)
            .create()
        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        modes.forEach { (label, iconRes, tCode) ->
            val btn = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER
                background = androidx.core.content.ContextCompat.getDrawable(this@MainActivity, R.drawable.btn_blue)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(76)
                ).apply { bottomMargin = dp(14) }
                setOnClickListener {
                    dialog.dismiss()
                    navigateTo(place, tCode)
                }
            }
            val icon = android.widget.ImageView(this).apply {
                setImageResource(iconRes)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                layoutParams = android.widget.LinearLayout.LayoutParams(dp(56), dp(56)).apply { rightMargin = dp(16) }
            }
            val labelView = android.widget.TextView(this).apply {
                text = label
                textSize = 30f
                isAllCaps = false
                setTextColor(0xFFFFFFFF.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            btn.addView(icon)
            btn.addView(labelView)
            container.addView(btn)
        }
        view.findViewById<android.view.View>(R.id.btnCancelNav).setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    /** 直接调起高德地图 App 导航到目标；起点为当前位置。travelT：1=公交 2=步行 3=骑行。只调 App，不打开网页。 */
    private fun navigateTo(place: PlacesStore.Place, travelT: Int = 2) {
        if (!hasFix) {
            bigToast("还没有定位到位置，请稍等")
            return
        }
        // 高德 App 内部 URI：坐标用已加密的 GCJ-02（dev=0）；t=1 公交，t=2 步行，t=3 骑行（普通自行车）
        val (fromLat, fromLng) = GeoUtils.wgs84ToGcj02(currentLat, currentLng)
        val (toLat, toLng) = GeoUtils.wgs84ToGcj02(place.lat, place.lng)
        // 目的地名用 POI 的地图实际名称；用当前位置设定或旧数据时给通用名称
        val toName = android.net.Uri.encode(place.poiName.ifBlank { "目的地" })
        val url = "amapuri://route/plan/?" +
                "sourceApplication=wozaina" +
                "&slat=${GeoUtils.coord10(fromLat)}" +
                "&slon=${GeoUtils.coord10(fromLng)}" +
                "&sname=${android.net.Uri.encode("当前位置")}" +
                "&dlat=${GeoUtils.coord10(toLat)}" +
                "&dlon=${GeoUtils.coord10(toLng)}" +
                "&dname=$toName" +
                "&dev=0&t=$travelT"
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage("com.autonavi.minimap")
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            // 同时指定包名，未安装高德时直接抛异常，给明确提示，不退回网页
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
            } else {
                bigToast("请先安装高德地图 App")
            }
        } catch (e: ActivityNotFoundException) {
            bigToast("请先安装高德地图 App")
        }
    }

    private fun showThreeGeocode() {
        if (!hasFix) {
            bigToast("还没有定位到位置，请稍等")
            return
        }
        val lat = currentLat
        val lng = currentLng

        // 自定义标题：默认标题字号小、位置也偏内缩，这里统一成 24sp 加粗靠左，
        // 和内容左边对齐，老人一眼就能看出这是弹窗的标题。
        val tvTitle = TextView(this).apply {
            text = "当前位置对比"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF212121.toInt())
            gravity = android.view.Gravity.START
            setPadding(8, 8, 8, 0)
        }
        // 自定义内容视图：先显示「查询中…」，结果回来后原地更新，不另弹窗
        val tvResult = TextView(this).apply {
            text = threeSourceText("查询中…", "查询中…", "查询中…")
            textSize = 18f
            setTextColor(0xFF222222.toInt())
            setPadding(8, 8, 8, 8)
        }
        var resultText = tvResult.text.toString()
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setCustomTitle(tvTitle)
            .setView(tvResult)
            .setPositiveButton("复制", { _, _ ->
                val cb = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cb.setPrimaryClip(android.content.ClipData.newPlainText("三地图地址", resultText))
                bigToast("已复制")
            })
            .setNegativeButton("关闭", null)
            .show()

        poiExecutor.execute {
            val (amapRes, tencentRes) = ReverseGeocoder.resolveBothDetail(this, lat, lng)
            val systemAddr = systemGeocode(lat, lng)
            runOnUiThread {
                // 失败时把原因写出来（没配 Key、Key 无效、次数用完…），
                // 只写「获取失败」的话，用户不知道该去设置里填 Key 还是该等网络
                val amap = amapRes.address ?: amapRes.reason
                val tencent = tencentRes.address ?: tencentRes.reason
                // 三个来源之间空一行，老人一眼能分出哪句是哪个地图给的
                resultText = "高德：$amap\n\n腾讯：$tencent\n\n系统：$systemAddr"
                // 用户若已关闭弹窗就不必再更新；复制按钮用的 resultText 仍保留最新值
                if (dialog.isShowing) tvResult.text = threeSourceText(amap, tencent, systemAddr)
            }
        }
    }

    /**
     * 三来源对比文本：只把「高德 / 腾讯 / 系统」三个来源名加粗，
     * 地址本身保持常规字重，长地址不至于糊成一片。
     */
    private fun threeSourceText(amap: String, tencent: String, system: String): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        listOf("高德" to amap, "腾讯" to tencent, "系统" to system)
            .forEachIndexed { i, (label, body) ->
                if (i > 0) sb.append("\n\n")
                sb.append(label)
                sb.setSpan(
                    StyleSpan(Typeface.BOLD), sb.length - label.length, sb.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.append("：").append(body)
            }
        return sb
    }

    @SuppressLint("MissingPermission")
    private fun startSystemLocation() {
        try {
            val enabledProviders = listOf(
                LocationManager.GPS_PROVIDER,       // 卫星定位：户外最准
                LocationManager.NETWORK_PROVIDER    // 基站 / WiFi 定位：室内可用
            ).filter { locationManager.isProviderEnabled(it) }

            // 测试开关打开时只用网络定位：不请求 GPS，用来验证「只有基站/Wi-Fi」时的表现。
            // 开关只存在内存里，退出 App 自然恢复，不会留在手机设置里。
            val providers = if (netOnlyTest) {
                enabledProviders.filter { it == LocationManager.NETWORK_PROVIDER }
            } else {
                enabledProviders
            }

            if (providers.isEmpty()) {
                if (netOnlyTest && enabledProviders.isNotEmpty()) {
                    // 开了测试开关但网络定位不可用：说清原因，别让老人以为是开关没开
                    setStatus("仅用网络定位（测试）已打开，但网络定位不可用")
                    if (::tvAddress.isInitialized) tvAddress.text = "网络定位不可用"
                    bigToast("网络定位不可用，请关掉“仅用网络定位（测试）”")
                    return
                }
                setStatus("请打开手机设置“定位服务”开关")
                // 地址栏不能一直挂着「获取中…」，否则看着像还在等结果；
                // 直接给结论，和上面那行状态说的是同一件事
                if (::tvAddress.isInitialized) tvAddress.text = noServiceText
                bigToast("请到设置里打开“定位服务”开关")
                return
            }

            // 刚从设置里把开关打开又返回：地址栏恢复成「获取中…」，等定位结果来覆盖
            if (::tvAddress.isInitialized && tvAddress.text.toString() == noServiceText) {
                tvAddress.text = "获取中…"
            }

            tvStatus.removeCallbacks(noFixChecker)
            // 超时时间用户在「地图 Key 设置」里可改；留空自动按「定位间隔+5秒」，
            // 手动模式 15 秒。超时到点才诊断原因、弹失败引导，不打断正常的首次定位。
            val timeoutMs = SettingsStore.getLocTimeoutMillis(this)
            tvStatus.postDelayed(noFixChecker, timeoutMs)

            if (!isListening) {
                // 定位间隔由用户在「地图 Key 设置」里填写（单位秒），默认 15 秒；
                // 留空/0 为手动模式：设一个很大的 minTime，拿到第一个实时 fix 后即注销，
                // 之后只在点「重新定位」或回到前台时才再定位一次，不周期刷新。
                val intervalMs = SettingsStore.getLocIntervalMillis(this)
                manualLocMode = intervalMs == 0L
                val minTime = if (manualLocMode) 60 * 60 * 1000L else intervalMs
                // 定位距离由用户在「地图 Key 设置」里填写（单位米），默认 5 米、不允许 0
                val minDistance = SettingsStore.getMinDistanceMeters(this)
                providers.forEach { provider ->
                    locationManager.requestLocationUpdates(
                        provider, minTime, minDistance, locationListener, mainLooper
                    )
                }
                isListening = true
                AppLogger.log("LOC", "注册定位监听 间隔=${if (manualLocMode) "手动" else "${intervalMs / 1000}秒"} 距离=${minDistance}米 超时=${timeoutMs / 1000}秒 providers=${providers}${if (netOnlyTest) "（测试：仅网络）" else ""}")
            }
            // 还没有任何位置时，先用系统缓存的最近位置占位，界面立刻有内容。
            // 注意这个缓存由系统定位服务维护，任何 App 定位都会更新它，并不属于本 App 的数据，
            // 所以清空数据、重装之后照样读得到，不代表 App 没清干净。
            // 太旧的（超过 2 小时）不再拿来显示，免得把几天前的坐标当成本次结果。
            if (!hasFix) {
                val freshEnough = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
                var best: android.location.Location? = null
                for (provider in providers) {
                    val known = locationManager.getLastKnownLocation(provider) ?: continue
                    if (known.time < freshEnough) continue
                    if (best == null || known.time > best!!.time) best = known
                }
                best?.let {
                    lastAccuracy = if (it.hasAccuracy()) it.accuracy else -1f
                    lastAltitude = if (it.hasAltitude()) it.altitude else Double.NaN
                    lastSpeed = if (it.hasSpeed()) it.speed else Float.NaN
                    lastProvider = it.provider ?: ""
                    showLocation(it.latitude, it.longitude, fromCache = true)
                }
            }
        } catch (e: SecurityException) {
            setStatus("未获得定位权限，请点击“重新定位”再试")
        } catch (e: Exception) {
            setStatus("定位服务不可用，请检查系统设置")
        }
    }

    /** 注销定位监听并取消超时提示：切到后台 / 销毁时调用，避免后台耗电 */
    private fun stopSystemLocation() {
        if (!isListening) return
        try {
            locationManager.removeUpdates(locationListener)
        } catch (_: Exception) { }
        isListening = false
        if (::tvStatus.isInitialized) tvStatus.removeCallbacks(noFixChecker)
    }

    /**
     * 定位超时后诊断具体原因，给老人明确文案 + 可点击的操作引导。
     * 优先级：没授权 → 位置总开关关闭 → 没联网 → 有定位条件但没拿到结果（信号弱）。
     * 弹窗本次会话只弹一次，避免反复打扰；但状态栏文案每次都会更新到最贴切的一句。
     */
    private fun diagnoseAndGuide() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        val noPermission = fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED

        // 位置总开关：GPS 与网络定位都关闭才视为「位置没开」
        val gpsOn = try { locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }
        val netOn = try { locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }

        val (title, detail, settingsAction) = when {
            noPermission -> {
                setStatus("未获得定位权限", R.color.status_cache)
                GuideData(
                    "定位失败：没有定位权限",
                    "App 还没有获得定位权限，所以拿不到位置。\n\n怎么操作：\n点下方「去设置」→ 权限 → 允许「位置信息」，返回后点「重新定位」。",
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                )
            }
            !gpsOn && !netOn -> {
                setStatus("手机位置开关没打开", R.color.status_cache)
                GuideData(
                    "定位失败：位置开关没打开",
                    "手机的位置信息总开关是关闭的，定位功能用不了。\n\n怎么操作：\n点下方「去设置」打开位置信息（建议选「高精度」），返回后点「重新定位」。",
                    Settings.ACTION_LOCATION_SOURCE_SETTINGS
                )
            }
            !isOnline() -> {
                setStatus("网络未连接，地址解析受影响", R.color.status_cache)
                GuideData(
                    "当前没有网络",
                    "没联网时，室内基站/WiFi 定位和详细地址都拿不到。\n\n怎么操作：\n点下方「去设置」打开 WiFi 或移动数据；在户外即使没网，卫星定位通常仍可拿到经纬度。",
                    Settings.ACTION_WIRELESS_SETTINGS
                )
            }
            else -> {
                setStatus("定位有点慢，请到窗边或室外", R.color.status_cache)
                GuideData(
                    "暂时没定位成功",
                    "已发出定位请求，但还没拿到结果。通常是环境信号弱导致的。\n\n怎么操作：\n走到窗边或室外，确认已打开「高精度定位」，稍等几秒；仍不行可点「重新定位」。",
                    null
                )
            }
        }

        if (isFinishing || isDestroyed) return
        val builder = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(detail)
            .setNegativeButton("知道了", null)
        if (settingsAction != null) {
            builder.setPositiveButton("去设置") { _, _ ->
                try {
                    if (settingsAction == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                        val uri = android.net.Uri.fromParts("package", packageName, null)
                        startActivity(Intent(settingsAction, uri))
                    } else {
                        startActivity(Intent(settingsAction))
                    }
                } catch (e: Exception) {
                    bigToast("打不开设置，请手动到系统设置里操作")
                }
            }
        }
        if (!failureGuideShown) {
            builder.show()
            failureGuideShown = true
            AppLogger.log("LOC", "定位失败引导：${title}")
        }
    }

    /** 定位失败引导弹窗所需的数据 */
    private data class GuideData(
        val title: String,
        val detail: String,
        val settingsAction: String?
    )

    /**
     * 当前是否有可用网络。
     * 基站/WiFi 定位与地址解析都依赖联网，断网时室内基本等不到结果，
     * 需要据此给出明确提示，而不是让界面一直停在「正在定位」。
     */
    private fun isOnline(): Boolean = try {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork
        if (network == null) {
            false
        } else {
            cm.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false
        }
    } catch (e: Exception) {
        true    // 判断不出来就当有网，宁可多等一会也不误报
    }

    /** 定位中的点数循环：让老人一眼看出 App 还在干活，不是卡住。
     *  文字始终以「正在定位」开头，保证 12 秒超时诊断与网络角标判断不受影响。 */
    private var locDots = 0
    private val locProgressTick = object : Runnable {
        override fun run() {
            if (!::tvStatus.isInitialized) return
            // 朗读期间状态文字冻结：点数动画原地暂停，读完自动接上
            if (isSpeaking) {
                tvStatus.postDelayed(this, 500L)
                return
            }
            // 状态已被别处改掉（如「○ 已定位…」）就自动停，不覆盖新文字
            if (!tvStatus.text.toString().startsWith("正在定位")) return
            val dots = when (locDots % 4) {
                0 -> ""
                1 -> "·"
                2 -> "··"
                else -> "···"
            }
            tvStatus.text = if (dots.isEmpty()) "正在定位 请稍等几秒" else "正在定位 $dots 请稍等几秒"
            locDots++
            tvStatus.postDelayed(this, 500L)
        }
    }

    /** 统一设置状态文字与颜色，避免各处只改文字漏改颜色 */
    private fun setStatus(text: String, colorRes: Int = R.color.status_normal) {
        if (!::tvStatus.isInitialized) return
        // 朗读期间状态栏冻结：先暂存，读完补刷，避免读到一半提示变成「正在获取地址…」
        if (isSpeaking) {
            pendingStatusText = text
            pendingStatusColorRes = colorRes
            return
        }
        tvStatus.removeCallbacks(locProgressTick)   // 任何新状态都先停掉点数动画
        locDots = 0
        tvStatus.text = text
        tvStatus.setTextColor(ContextCompat.getColor(this, colorRes))
        applyNetBadge(text)
        if (text == "正在定位…请稍等几秒") {
            tvStatus.postDelayed(locProgressTick, 500L)
        }
    }

    /**
     * 状态行右侧的网络定位角标。
     *  - 测试开关打开：琥珀色「（仅网络）测试」，说明现在是被强制只用网络定位；
     *  - 测试开关关闭、但这次结果来自网络（没搜到卫星）：灰色「（仅网络）」；
     *  - 卫星参与定位、或还在定位/取地址的中间状态：不显示，避免来回闪。
     */
    private fun applyNetBadge(statusText: String) {
        if (!::tvNetBadge.isInitialized) return
        // 中间态不给角标：结论还没出来，挂个角标只会看着乱
        if (statusText.contains("正在定位") || statusText.contains("获取地址")) {
            tvNetBadge.visibility = View.GONE
            return
        }
        when {
            // 还没定位成功（报错、权限、等结果）：不挂角标
            !hasFix -> tvNetBadge.visibility = View.GONE
            netOnlyTest -> {
                tvNetBadge.text = "（仅网络）测试"
                tvNetBadge.setTextColor(0xFF854F0B.toInt())
                tvNetBadge.setBackgroundResource(R.drawable.bg_net_badge_amber)
                tvNetBadge.visibility = View.VISIBLE
            }
            hasFix && lastProvider == LocationManager.NETWORK_PROVIDER -> {
                tvNetBadge.text = "（仅网络）"
                tvNetBadge.setTextColor(0xFF5F5E5A.toInt())
                tvNetBadge.setBackgroundResource(R.drawable.bg_net_badge_gray)
                tvNetBadge.visibility = View.VISIBLE
            }
            else -> tvNetBadge.visibility = View.GONE
        }
    }

    /** 记录本次真实定位时刻：只更新内存并刷新时间显示，不落盘（重启后不复用旧值） */
    private fun recordFixTime() {
        if (isSpeaking) {
            // 朗读期间冻结：先记下最新定位时刻，读完补刷
            pendingFixTime = System.currentTimeMillis()
            return
        }
        lastFixTime = System.currentTimeMillis()
        updateFixTimeText()
    }

    /** 地址下方显示最后定位时间（带来源前缀）；本机还没定位过时留空。
     *  前缀「高德定位：」用常规字重，时间数字加粗，让时间一眼能看清，
     *  又不靠加深颜色去抢地址的注意力。 */
    private fun updateFixTimeText() {
        if (!::tvFixTime.isInitialized) return
        if (lastFixTime <= 0) {
            tvFixTime.text = ""
            return
        }
        val label = fixTimeLabel()
        val time = formatFixTime(lastFixTime)
        val styled = SpannableStringBuilder(label + time)
        styled.setSpan(
            StyleSpan(Typeface.BOLD),
            label.length,
            styled.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        tvFixTime.text = styled
        fitFixTimeText()
    }

    /** 定位标签：带来源前缀，如「高德定位: 」「系统定位: 」；无来源时退回「定位: 」
     *  冒号统一用英文半角 + 一个空格，和运营商、基站那两行保持同一种标点风格。 */
    private fun fixTimeLabel(): String = "${addressSource}定位: "

    /** 最后定位时间的统一格式，地址下方与分享文字共用，保证两处完全一致 */
    private fun formatFixTime(timeMillis: Long): String = fixTimeFormat.format(Date(timeMillis))

    /** 记录地址来源（高德/腾讯/系统）：只更新内存并刷新时间显示，不落盘（重启后不复用旧值） */
    private fun recordAddressSource(source: String) {
        if (source.isEmpty()) return
        if (isSpeaking) {
            pendingAddressSource = source
            return
        }
        addressSource = source
        updateFixTimeText()
    }

    /**
     * 显示位置。
     * @param fromCache true 表示这是系统缓存的上次位置，只用于让界面先有内容，
     *                  不能算「定位成功」，否则老人会误以为这就是此刻的位置
     */
    private fun showLocation(lat: Double, lng: Double, fromCache: Boolean = false) {
        hasFix = true

        tvStatus.removeCallbacks(noFixChecker)

        if (fromCache && !hasRealFix) {
            // 这个坐标来自系统定位缓存（任何 App 定位都会更新它），不是本 App 的历史，
            // 首次安装、清空数据后同样会有，所以措辞不说「上次」，避免误以为没清干净
            setStatus("○ 正在定位，先显示最近位置…", R.color.status_cache)
            // 缓存位置不算定位成功：重新开始计时，超时后要能给出提示
            // （前面刚 removeCallbacks 过，不补这一句超时提示就永远不会出现）
            tvStatus.postDelayed(noFixChecker, 12000L)
        } else {
            hasRealFix = true
            // 记录这次真实定位的时刻，地址下方与分享文字共用它（缓存位置不算真实定位）
            recordFixTime()
            // 坐标已拿到，但地址还要联网解析。先如实说明在取地址，避免
            // 「定位成功」和「正在获取地址…」同时出现造成矛盾；地址回来后
            // 由 startGeocode 改回「✔ 定位成功」（取地址失败也会改回，不留半成品状态）。
            setStatus("○ 已定位，正在获取地址…", R.color.status_ok)
        }

        updateCellInfo()

        // 逆地理去重：GPS 与网络定位会在毫秒内各回调一次、坐标几乎相同；
        // 若本次与上次成功解析的坐标相差不足 10 米且间隔不足 3 秒，就复用上次结果，
        // 不再重复请求高德/腾讯，省额度也省流量。缓存定位(fromCache)同样参与判断。
        if (shouldSkipGeocode(lat, lng)) {
            // 与长地址同源：地址复用上次结果时，经纬度也原地不动，不刷新末位数字。
            if (hasRealFix) {
                setStatus("✔ 定位成功", R.color.status_ok)
                maybeAutoShareOnLaunch()
            }
        } else {
            lastGeoLat = lat
            lastGeoLng = lng
            lastGeoAt = System.currentTimeMillis()
            // 经纬度与地址同一次判定一起刷新：分享、朗读读的都是 currentLat/currentLng，
            // 所以界面显示 = 分享 = 朗读，不会出现两套坐标。
            applyCoord(lat, lng)
            startGeocode(lat, lng)
        }
    }

    /** 刷新界面与内部使用的坐标（与详细地址共用同一次去重判定） */
    private fun applyCoord(lat: Double, lng: Double) {
        if (isFinishing || isDestroyed) return
        // 朗读期间经纬度冻结：只记下最新坐标，读完补刷（朗读/高亮/分享读的仍是朗读开始时那份）
        if (isSpeaking) {
            pendingLat = lat
            pendingLng = lng
            return
        }
        currentLat = lat
        currentLng = lng
        if (::tvLat.isInitialized) tvLat.text = String.format(Locale.CHINA, "纬度: %.6f", lat)
        if (::tvLng.isInitialized) tvLng.text = String.format(Locale.CHINA, "经度: %.6f", lng)
    }

    /**
     * 是否需要跳过本次逆地理解析。
     * 条件：上次解析距今不足 3 秒，且新旧坐标距离不足 10 米。
     * 首次解析（lastGeoAt==0）从不跳过。
     */
    private fun shouldSkipGeocode(lat: Double, lng: Double): Boolean {
        if (lastGeoAt == 0L) return false
        if (System.currentTimeMillis() - lastGeoAt >= 3000L) return false
        // 经纬度近似换算成米：纬度 1°≈111320m，经度按当前纬度做余弦修正
        val dLat = (lat - lastGeoLat) * 111320.0
        val dLng = (lng - lastGeoLng) * 111320.0 * Math.cos(Math.toRadians(lat))
        return dLat * dLat + dLng * dLng < 10.0 * 10.0
    }

    /**
     * 反地理编码：后台线程执行，避免阻塞界面。
     * 顺序：高德 → 腾讯 → 系统 Geocoder → 提示无法获取。
     */
    private fun startGeocode(lat: Double, lng: Double) {
        // 系统定位短地址（只留路名+门牌）：独立线程并行查，不占高德/腾讯主地址解析的时间。
        // 每次先把旧值清成 --，再用序号校验，避免上一轮慢查询回填到新坐标上。
        val shortSeq = ++systemShortSeq
        showShort("--")
        shortAddrExecutor.execute {
            val short = systemGeocodeShort(lat, lng)
            runOnUiThread {
                if (shortSeq == systemShortSeq) showShort(short)
            }
        }

        // 地址栏只显示「本次定位实时解析出来的地址」，不再用任何历史地址兜底：
        // 旧地址对应的坐标可能已经和当前坐标不同，拿它冒充当前位置会误导。
        // 断网时联网解析必然超时（高德、腾讯各等 6 秒），只试系统 Geocoder
        // （部分机型带离线地址库，失败也很快），拿不到就如实显示失败文案。
        if (!isOnline()) {
            val seqNoNet = ++geocodeSeq
            showAddress("正在获取地址…")
            geocodeExecutor.execute {
                val addr = systemGeocode(lat, lng)
                runOnUiThread {
                    if (seqNoNet == geocodeSeq) {
                        showAddress(withoutProvince(addr))
                        if (isRealAddress(addr)) recordAddressSource("系统")
                        if (hasRealFix) {
                            setStatus("✔ 定位成功", R.color.status_ok)
                            maybeAutoShareOnLaunch()
                        }
                    }
                }
            }
            return
        }

        val seq = ++geocodeSeq
        showAddress("正在获取地址…")

        geocodeExecutor.execute {
            // 地址 + 地标名一次请求拿全（高德 extensions=all，失败再腾讯），
            // 超时 3s，最坏也只要几秒，不会再出现长时间卡住。
            val result = ReverseGeocoder.resolveFull(this, lat, lng)
            AppLogger.log("GEO", "解析结果 address=${result.address} placeName=${result.placeName} source=${result.source}")
            // 实际来源：高德/腾讯给出地址就用它；否则系统 Geocoder 兜底记为「系统」
            val effectiveSource = if (!result.address.isNullOrEmpty()) result.source else "系统"
            val addressText = result.address ?: systemGeocode(lat, lng)

            runOnUiThread {
                // 只显示最新一次请求的结果，避免地址错位；解析失败就如实显示失败文案，
                // 绝不回退到历史地址。
                if (seq == geocodeSeq) {
                    if (isRealAddress(addressText)) recordAddressSource(effectiveSource)
                    showAddress(withoutProvince(addressText))
                    if (!result.placeName.isNullOrEmpty()) {
                        // 地标名只留本次会话，用于当前这一次分享链接的 name；不落盘、重启即弃。
                        // 朗读期间冻结：先暂存，读完补刷
                        if (isSpeaking) pendingPlaceName = result.placeName else currentPlaceName = result.placeName
                    }
                    // 地址这一环结束了（成功或失败），状态收尾为定位成功
                    if (hasRealFix) {
                        setStatus("✔ 定位成功", R.color.status_ok)
                        maybeAutoShareOnLaunch()
                    }
                }
            }
        }
    }

    /**
     * 省级行政区全称，按长度倒序匹配，避免「广西壮族自治区」被短名截断。
     * 只去掉地址开头的省级一段，市、区、街道照常显示；直辖市本来就只有市级，不动。
     */
    private val provinceNames = listOf(
        "新疆维吾尔自治区", "广西壮族自治区", "宁夏回族自治区", "内蒙古自治区",
        "香港特别行政区", "澳门特别行政区", "西藏自治区",
        "黑龙江省", "河北省", "山西省", "辽宁省", "吉林省", "江苏省", "浙江省",
        "安徽省", "福建省", "江西省", "山东省", "河南省", "湖北省", "湖南省",
        "广东省", "海南省", "四川省", "贵州省", "云南省", "陕西省", "甘肃省",
        "青海省", "台湾省"
    ).sortedByDescending { it.length }

    /** 去掉地址开头的省份，只影响屏幕显示；朗读和分享都取 tvAddress，会跟着一起变 */
    private fun withoutProvince(address: String): String {
        val t = address.trim()
        for (p in provinceNames) {
            if (t.startsWith(p)) {
                val rest = t.substring(p.length).trimStart(' ', '\u3000')
                // 只剩省名时不截，免得显示成空
                if (rest.isNotEmpty()) return rest
            }
        }
        return t
    }

    /** 是否真正解析出地址：过滤掉「获取中」「正在获取」「暂无法获取」这类占位与失败文案 */
    private fun isRealAddress(s: String?): Boolean {
        val t = s?.trim().orEmpty()
        if (t.isEmpty()) return false
        return !t.contains("获取中") && !t.contains("正在获取") && !t.contains("暂无法获取")
    }

    /** 系统自带 Geocoder（免费兜底，无需 Key） */
    private fun systemGeocode(lat: Double, lng: Double): String = try {
        val geocoder = Geocoder(this, Locale.CHINA)
        @Suppress("DEPRECATION")
        val list = geocoder.getFromLocation(lat, lng, 1)
        val addr = list?.firstOrNull()
        if (addr == null) {
            "暂无法获取地址（经纬度已显示）"
        } else {
            val parts = mutableListOf<String>()
            addr.adminArea?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            addr.locality?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            addr.subLocality?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            addr.thoroughfare?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            addr.subThoroughfare?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            if (parts.isEmpty()) {
                addr.getAddressLine(0)?.takeIf { it.isNotBlank() }
                    ?: "暂无法获取地址（经纬度已显示）"
            } else {
                parts.joinToString("")
            }
        }
    } catch (e: Exception) {
        "暂无法获取地址（经纬度已显示）"
    }

    /**
     * 主界面「系统定位」短地址：只留路名 + 门牌，去掉省 / 市 / 区县。
     * 优先用 Geocoder 的结构化字段拼，不做整串正则硬切；字段缺失时按省市区字段值剥前缀，
     * 再不行才用保守的前缀正则（最多三段、每段 ≤8 字，以省/市/区/县结尾）。
     * 对比弹窗仍用 systemGeocode() 的完整地址；这一行不进朗读、分享、复制文本。
     */
    private fun systemGeocodeShort(lat: Double, lng: Double): String {
        return try {
            val geocoder = Geocoder(this, Locale.CHINA)
            @Suppress("DEPRECATION")
            val addr = geocoder.getFromLocation(lat, lng, 1)?.firstOrNull()
            if (addr == null) {
                "--"
            } else {
                val road = addr.thoroughfare?.trim().orEmpty()
                val number = addr.subThoroughfare?.trim().orEmpty()
                val short = (road + number).trim()
                if (short.isNotEmpty()) {
                    short
                } else {
                    val full = systemGeocode(lat, lng).trim()
                    var rest = full
                    listOfNotNull(addr.adminArea, addr.locality, addr.subLocality).forEach { part ->
                        val p = part.trim()
                        if (p.isNotEmpty() && rest.startsWith(p)) {
                            rest = rest.substring(p.length).trimStart(' ', '\u3000')
                        }
                    }
                    if (rest == full || rest.isEmpty()) {
                        rest = Regex("^(?:[^\\s]{1,8}省)?(?:[^\\s]{1,8}市)?(?:[^\\s]{1,8}[区县])?")
                            .replace(rest, "").trim()
                    }
                    if (rest.isNotEmpty() && isRealAddress(rest)) rest else "--"
                }
            }
        } catch (e: Exception) {
            "--"
        }
    }

    /** 读取并显示当前网络信息（运营商 / 制式 / 小区标识） */
    private fun updateCellInfo() {
        // 朗读期间基站信息也一起冻结：只打标记，读完补读一次
        if (isSpeaking) {
            pendingCellDirty = true
            return
        }
        val snapshot = CellInfoReader.read(this)
        if (snapshot == null) {
            AppLogger.log("CELL", "读不到基站信息")
            tvCell.text = "暂时读不到基站信息"
            lastCell = null
            fitCellText()
            return
        }
        lastCell = snapshot
        tvCell.text = buildString {
            append("运营商: ${snapshot.operator}${snapshot.rat}")
            append("\n基站: ${snapshot.cidWithBreakdown()}")
        }
        fitCellText()
    }

    /**
     * 让一行文字在任何屏幕宽度、任何系统字体倍率下都保持单行：
     * 按父容器的实际可用宽度量一次最长的那一行，放不下就按像素把字号压到刚好放下。
     * 用像素（COMPLEX_UNIT_PX）而不是 sp 设置，是因为系统字体放大后 sp 会跟着再乘一次倍率，
     * 光靠「从 20sp 往下降」永远追不上（之前基站那行就是这么折成两行的）。
     */
    private fun fitOneLine(tv: TextView, baseSp: Float, retry: Int = 0) {
        tv.post {
            // 宽度基准取父容器的内容宽：tv 自身多是 wrap_content，
            // 用它自己的宽度会越量越窄、把字越缩越小。
            val parent = tv.parent as? android.view.View
            val avail = if (parent != null) {
                parent.width - parent.paddingStart - parent.paddingEnd
            } else {
                tv.width - tv.paddingStart - tv.paddingEnd
            }
            val text = tv.text?.toString().orEmpty()
            // 首次调用可能还没完成布局（宽度为 0），隔 150ms 重试，最多 3 次
            if (avail <= 0 || text.isEmpty()) {
                if (retry < 3) tv.postDelayed({ fitOneLine(tv, baseSp, retry + 1) }, 150L)
                return@post
            }
            val unit = resources.displayMetrics.scaledDensity
            val basePx = baseSp * unit
            val paint = TextPaint(tv.paint)
            var px = basePx
            // 每次都从基准字号开始量，避免上一次缩过之后越缩越小
            while (px > basePx * 0.5f) {
                paint.textSize = px
                // 粗体、字体差异会让实际排版比测量略宽，留 2% 余量
                val widest = (text.split('\n').maxOfOrNull { paint.measureText(it) } ?: 0f) * 1.02f
                if (widest <= avail) break
                px -= 0.5f
            }
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        }
    }

    /** 定位时间行：系统字体调大后原本会折成两行，这里保持单行、字号自适应 */
    private fun fitFixTimeText() {
        if (!::tvFixTime.isInitialized) return
        fitOneLine(tvFixTime, 20f)
    }

    /** 运营商 / 基站两行：各自保持一行，内容最长的基站行决定字号 */
    private fun fitCellText() {
        if (!::tvCell.isInitialized) return
        fitOneLine(tvCell, 20f)
    }

    /** 分享/复制共用的位置文本；includeName 决定地图链接是否带 name（微信带，短信不带） */
    private fun locationText(includeName: Boolean = true): String {
        val lat = String.format(Locale.CHINA, "%.6f", currentLat)
        val lng = String.format(Locale.CHINA, "%.6f", currentLng)
        // 时间取「最后定位时间」，与地址下方显示完全一致；极端情况（尚未定位成功）用当前时刻
        val timeSource = if (lastFixTime > 0) lastFixTime else System.currentTimeMillis()
        // 与界面「定位时间」行共用同一标签（含高德/腾讯/系统来源前缀），两处保持一致
        val timeLine = "${fixTimeLabel()}${formatFixTime(timeSource)}"
        // 直接发位置，不再加「我的位置：」前缀
        val base = "${tvAddress.text}\n纬度: $lat\n经度: $lng\n$timeLine"
        val cellText = lastCell?.let { "\n\n${it.detailText()}" } ?: ""
        // 末尾附一条高德地图链接：对方点开即可看到标注了当前位置的地图。
        // 微信带 name（网页显示实际地名）；短信不带 name（链接短，避免中文编码后占用多条短信）。
        val mapLine = "\n\n地图： ${mapLink(includeName)}"
        return "$base$cellText$mapLine\n（来自我在哪 App）"
    }

    /**
     * 高德地图单点标注链接（Web URI API，无需 key）。
     * includeName=true 且本次解析到地标名（小区/园区/POI）时才带 name，网页显示这个实际地名；
     * 本次没解析到地名就不带 name，网页显示高德默认名，不再用「我的位置」兜底。
     * includeName=false 时同样不带 name，链接更短。
     * coordinate=gaode 要求 GCJ-02，先把 GPS 的 WGS-84 转成 GCJ-02，避免图钉偏移。
     */
    private fun mapLink(includeName: Boolean): String {
        val (gcjLat, gcjLng) = GeoUtils.wgs84ToGcj02(currentLat, currentLng)
        val pos = "${GeoUtils.coord10(gcjLng)},${GeoUtils.coord10(gcjLat)}"
        val namePart = if (includeName && currentPlaceName.isNotBlank()) {
            "&name=" + android.net.Uri.encode(currentPlaceName)
        } else ""
        return "https://uri.amap.com/marker?position=$pos$namePart&src=wozaina&coordinate=gaode&callnative=1"
    }

    /** 从已保存的本机配置还原邮箱发信配置；缺项或格式不对返回 null */
    private fun savedEmailConfig(): EmailSender.Config? {
        val domain = SettingsStore.getEmailDomain(this)
        val prefix = SettingsStore.getEmailPrefix(this).trim()
        val password = SettingsStore.getEmailPassword(this).trim()
        val recipients = SettingsStore.getEmailRecipients(this)
        if (prefix.isEmpty() || password.isEmpty() || recipients.isEmpty()) return null
        val email: String
        val server: EmailSender.Server
        if (domain == EmailSender.OTHER) {
            val host = SettingsStore.getEmailHost(this).trim()
            val port = SettingsStore.getEmailPortText(this).toIntOrNull()
            if (host.isEmpty() || port == null || port !in 1..65535) return null
            email = prefix
            server = EmailSender.Server(host, port, SettingsStore.getEmailSsl(this), SettingsStore.getEmailStartTls(this))
        } else {
            email = prefix + domain
            server = EmailSender.presetServer(domain) ?: return null
        }
        if (!isValidEmail(email) || recipients.any { !isValidEmail(it) }) return null
        return EmailSender.Config(
            email = email,
            password = password,
            nickname = SettingsStore.getEmailNickname(this),
            server = server,
            recipients = recipients,
            subject = SettingsStore.getEmailSubject(this),
            recipientNicknames = SettingsStore.getEmailRecipientNicknames(this).let { nicks ->
                recipients.indices.map { i -> nicks.getOrElse(i) { "" } }
            }
        )
    }

    /** 当前屏幕上的地址是否已真正解析成功（「正在获取地址…」等占位/失败文案不算） */
    private fun hasRealAddressForShare(): Boolean =
        ::tvAddress.isInitialized && isRealAddress(tvAddress.text?.toString())

    /** APP 启动后首次真实定位成功且地址解析成功：若开启「APP首次启动时发送邮件」，静默发一封位置邮件；每次启动只发一次 */
    private fun maybeAutoShareOnLaunch() {
        if (autoSharedThisLaunch || !hasRealFix) return
        if (!SettingsStore.getEmailAutoShareOnLaunch(this)) return
        // 地址没真正解析成功不分享、也不占本次启动的名额：等后续解析成功再发，正文里不会出现「正在获取地址…」
        if (!hasRealAddressForShare()) return
        autoSharedThisLaunch = true
        sendShareEmailSilently("首次启动")
    }

    /** 后台静默发一封位置邮件：不提示成功/失败、不写日志；发送中不重复发。suffix 直接接在正文末尾区分类型（首次启动/分享位置） */
    private fun sendShareEmailSilently(suffix: String) {
        if (shareEmailSending) return
        // 地址未解析成功不发，避免把「正在获取地址…」/失败占位发出去
        if (!hasRealAddressForShare()) return
        val cfg = savedEmailConfig() ?: return
        val body = locationText(true) + suffix
        shareEmailSending = true
        Thread {
            try {
                EmailSender.send(cfg, body)
            } catch (_: Exception) {
                // 静默发送：失败不提示
            } finally {
                shareEmailSending = false
            }
        }.start()
    }

    /** 点"分享位置"先弹窗二选一：发微信 / 发短信（自定义大字布局 + 真实 App 图标） */
    private fun showShareChooser() {
        if (!hasFix) {
            bigToast("还没有定位成功，请稍后再试")
            return
        }
        if (SettingsStore.getEmailSendOnShare(this)) {
            sendShareEmailSilently("分享位置")
        }
        val view = layoutInflater.inflate(R.layout.dialog_share_chooser, null)
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(view)
            .create()

        // 图标取本机真实 App 图标：短信=系统默认短信 App（小米最新样式），微信=微信，导航=高德地图
        view.findViewById<android.widget.ImageView>(R.id.iconSms).setImageDrawable(smsAppIcon())
        view.findViewById<android.widget.ImageView>(R.id.iconWechat).setImageDrawable(wechatAppIcon())
        amapAppIcon()?.let { view.findViewById<android.widget.ImageView>(R.id.iconNavigate).setImageDrawable(it) }

        view.findViewById<android.view.View>(R.id.rowWechat).setOnClickListener {
            dialog.dismiss()
            shareToWechat()
        }
        view.findViewById<android.view.View>(R.id.rowSms).setOnClickListener {
            dialog.dismiss()
            shareToSms()
        }
        view.findViewById<android.view.View>(R.id.rowNavigate).setOnClickListener {
            dialog.dismiss()
            showNavigatePicker()
        }
        view.findViewById<android.view.View>(R.id.btnCancelShare).setOnClickListener { dialog.dismiss() }

        dialog.show()
    }

    /** 系统默认短信 App 的图标 */
    private fun smsAppIcon(): Drawable? = try {
        val sendTo = Intent(Intent.ACTION_SENDTO).apply { data = Uri.parse("smsto:") }
        val info = packageManager.resolveActivity(sendTo, PackageManager.MATCH_DEFAULT_ONLY)
        val pkg = info?.activityInfo?.packageName
        if (pkg != null) packageManager.getApplicationIcon(pkg) else null
    } catch (_: Exception) {
        null
    }

    /** 微信图标 */
    private fun wechatAppIcon(): Drawable? = try {
        packageManager.getApplicationIcon("com.tencent.mm")
    } catch (_: Exception) {
        null
    }

    /** 高德地图图标（未安装时保留布局里的系统地图图标兜底） */
    private fun amapAppIcon(): Drawable? = try {
        packageManager.getApplicationIcon("com.autonavi.minimap")
    } catch (_: Exception) {
        null
    }

    /**
     * 分享到微信：先自动复制到剪贴板，再跳转微信。
     * 进入微信聊天框长按粘贴即可发送；未安装微信时退回系统分享面板。
     */
    private fun shareToWechat() {
        if (!hasFix) {
            bigToast("还没有定位成功，请稍后再试")
            return
        }
        val text = locationText()

        // 第一步：自动复制位置信息
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("位置", text))
        bigToast("位置已复制，正在打开微信…")

        // 第二步：直接打开微信"选朋友"界面（跳过系统/微信的中间选择面板）
        // ShareImgUI 是微信接收文字分享、进入选联系人页的入口，长期使用且稳定。
        fun openWechat() {
            val direct = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra(Intent.EXTRA_TITLE, "我的实时位置")
                component = ComponentName("com.tencent.mm", "com.tencent.mm.ui.tools.ShareImgUI")
            }
            try {
                startActivity(direct)
                return
            } catch (_: Exception) {
                // 微信版本变化导致直接入口失效时，退回通用分享（仍会弹选择面板，但不至于用不了）
            }

            try {
                val fallback = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    setPackage("com.tencent.mm")
                }
                startActivity(fallback)
            } catch (e: ActivityNotFoundException) {
                bigToast("未找到微信，位置已复制，可粘贴发送")
            }
        }

        // 复制完立即唤起微信，不做停留。提示能看到就算，看不到也没关系（切后台后
        // 自定义提示可能被系统拦掉，这是已知限制，优先保证跳转利落）。
        openWechat()
    }

    /**
     * 发短信：点击即发，不再跳转系统短信 App 二次确认。
     * 默认用当前上网卡（默认数据卡的 subscriptionId）发送；无 SEND_SMS 权限时先申请。
     */
    private fun shareToSms() {
        if (!hasFix) {
            bigToast("还没有定位成功，请稍后再试")
            return
        }
        // 短信不带 name：中文经 URL 编码后每个字占 9 字符，去掉后链接更短、少占短信条数
        pendingSmsText = locationText(includeName = false)
        if (!hasSmsPermission()) {
            requestSmsPermissionOrGuide()
            return
        }
        sendSmsNow()
    }

    private fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 没有短信权限时的处理：
     * - 从没申请过，或拒绝过但系统还允许再问 → 弹系统权限框；
     * - 已被「拒绝且不再询问」永久拒绝 → 系统框不会再弹，只能大字引导去系统设置里打开。
     */
    private fun requestSmsPermissionOrGuide() {
        val asked = SettingsStore.hasAskedSmsPermission(this)
        val canAskAgain = !asked ||
            ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.SEND_SMS)
        if (canAskAgain) {
            SettingsStore.setAskedSmsPermission(this, true)
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.SEND_SMS), 300
            )
            return
        }
        AppLogger.log("SMS", "SEND_SMS 已被永久拒绝，引导去系统设置")
        showSmsPermissionGuide()
    }

    /** 大字引导：短信权限被永久拒绝后，带老人去系统设置里打开 */
    private fun showSmsPermissionGuide() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(bigSpan("需要短信权限", 24))
            .setMessage(
                bigSpan(
                    "发位置短信需要「短信」权限。\n\n" +
                        "请点「去设置」，在权限里把「短信」打开，以后就能一键发送。\n" +
                        "也可以点「直接发短信」，在短信里自己点发送。",
                    20
                )
            )
            .setPositiveButton(bigSpan("去设置", 22)) { _, _ -> openAppPermissionSettings() }
            .setNegativeButton(bigSpan("直接发短信", 22)) { _, _ -> shareToSmsViaApp() }
            .show()
    }

    /** 跳到本应用的系统设置页，老人可在「权限」里手动打开短信 */
    private fun openAppPermissionSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            AppLogger.log("SMS", "打开应用设置失败 ${e.javaClass.simpleName}: ${e.message}")
            bigToast("请手动到 设置 → 应用 → 我在哪 → 权限 里打开短信")
        }
    }

    /**
     * 真正发送短信：收件人取默认号码（设置里存的），没设则弹输入框让用户填本次号码；
     * 卡默认走上网卡，拿不到 subId 时回退到系统默认短信卡。
     */
    private fun sendSmsNow() {
        val text = pendingSmsText ?: locationText(includeName = false)
        val number = SettingsStore.getSmsTo(this)
            .replace(Regex("[\\s-]"), "")
        if (number.isBlank()) {
            // 没设默认号码：弹输入框；用户可勾选「存为默认」，下次即一键发送不再弹窗
            promptSmsNumber { num, name, saveAsDefault ->
                if (saveAsDefault) {
                    SettingsStore.setSmsTo(this, num)
                    SettingsStore.setSmsName(this, name)
                }
                if (num.isNotBlank()) doSendSms(num, name, text)
            }
            return
        }
        // 已设默认号码：直接发送，不弹收件人输入框
        doSendSms(number, SettingsStore.getSmsName(this), text)
    }

    /** 生成放大后的文字，供 AlertDialog 的标题/正文/按钮做老人大字适配（跟随系统字号） */
    private fun bigSpan(text: String, sp: Int): android.text.SpannableString {
        val ss = android.text.SpannableString(text)
        val px = (sp * resources.displayMetrics.scaledDensity).toInt()
        ss.setSpan(
            android.text.style.AbsoluteSizeSpan(px),
            0, text.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return ss
    }

    /** 大字 + 加粗的 span，用于弹窗标题 */
    private fun bigBoldSpan(text: String, sp: Int): android.text.SpannableString {
        val ss = bigSpan(text, sp)
        ss.setSpan(
            android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
            0, text.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return ss
    }

    /** 大字提示：系统 Toast 的字号改不了，这里用自定义视图放大，方便老人看清 */
    private fun bigToast(message: String) {
        val pad = (22 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            text = message
            textSize = 22f
            setTextColor(android.graphics.Color.WHITE)
            setPadding(pad, pad / 2, pad, pad / 2)
            // 长句子限制宽度，避免超出屏幕被裁掉；超出后自动换行
            maxWidth = (resources.displayMetrics.widthPixels * 0.86f).toInt()
        }
        val container = LinearLayout(this).apply {
            setBackgroundColor(android.graphics.Color.parseColor("#D9000000"))
            addView(tv)
        }
        Toast(this).apply {
            duration = Toast.LENGTH_LONG
            view = container
        }.show()
    }

    /** 没设置默认号码时，输入本次收件人姓名与号码；可勾选存为默认 */
    private fun promptSmsNumber(onEntered: (String, String, Boolean) -> Unit) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val etName = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 22f
            hint = "收件人姓名（选填）"
        }
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 22f
            hint = "收件人号码"
        }
        val cbSaveDefault = CheckBox(this).apply {
            text = "存为默认，下次一键发送"
            textSize = 22f
            isChecked = false // 默认不勾选，老人在本次特殊收件人时不会误存
            // 系统默认的勾选框只有 20dp 左右，配 22sp 文字显得又小又难认；
            // 换成自绘的 34dp 方框（未选：灰边白底；已选：蓝底白勾），并把和文字的间距拉到 10dp。
            setButtonDrawable(R.drawable.checkbox_big)
            compoundDrawablePadding = (10 * resources.displayMetrics.density).toInt()
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(bigBoldSpan("短信收件人", 26))
            .setMessage(bigSpan("请填写收件人信息。\n勾选后可存为默认，下次发短信不用再输入。", 22))
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
                addView(etName)
                addView(et)
                addView(cbSaveDefault)
            })
            .setPositiveButton(bigSpan("发送", 22)) { _, _ ->
                val name = etName.text.toString().trim()
                val num = et.text.toString().trim().replace(Regex("[\\s-]"), "")
                if (!num.matches(Regex("\\+?\\d{5,20}"))) {
                    bigToast("号码格式不对，请重新输入")
                    return@setPositiveButton
                }
                onEntered(num, name, cbSaveDefault.isChecked)
            }
            .setNegativeButton(bigSpan("取消", 22), null)
            .show()
    }

    /** 收件人的显示文字：有姓名显示「姓名 号码」，没姓名只显示号码 */
    private fun smsTargetLabel(): String =
        if (smsTargetName.isBlank()) smsTargetNumber else "$smsTargetName $smsTargetNumber"

    /** 用上网卡实际发送短信（长文本自动分段），成功/失败由 smsSentReceiver 回执提示 */
    @SuppressLint("MissingPermission") // SEND_SMS 与 READ_PHONE_STATE 已在调用前检查/申请
    private fun doSendSms(number: String, name: String, text: String) {
        smsTargetNumber = number
        smsTargetName = name.trim()
        val smsManager = smsManagerForDataCard()
        val parts = smsManager.divideMessage(text)
        smsExpectedSegments = parts.size
        smsOkSegments = 0
        // 每段都带一个回执；用请求码区分不同分段，避免 PendingIntent 被复用覆盖
        val baseCode = (System.currentTimeMillis() and 0x7fffffffL).toInt()
        val sentIntents = ArrayList<PendingIntent>()
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        for (i in parts.indices) {
            val pi = PendingIntent.getBroadcast(
                this, baseCode + i,
                Intent(smsSentAction).setPackage(packageName),
                flags
            )
            sentIntents.add(pi)
        }
        try {
            if (parts.size == 1) {
                smsManager.sendTextMessage(number, null, parts[0], sentIntents[0], null)
            } else {
                smsManager.sendMultipartTextMessage(number, null, ArrayList(parts), sentIntents, null)
            }
            AppLogger.log("SMS", "提交发送 姓名=${Mask.name(name)} 号码=${Mask.phone(number)} 分段=${parts.size} 卡=${smsCardDesc()}")
            bigToast("正在发送位置短信给 ${smsTargetLabel()}…")
        } catch (e: Exception) {
            AppLogger.log("SMS", "发送异常 ${e.javaClass.simpleName}: ${e.message}")
            bigToast("发送失败：${e.message}")
        } finally {
            pendingSmsText = null
        }
    }

    /** 取当前上网卡（默认数据卡）的 SmsManager；拿不到就回退系统默认短信卡 */
    private fun smsManagerForDataCard(): SmsManager = try {
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID ||
            subId == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID
        ) {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        } else {
            SmsManager.getSmsManagerForSubscriptionId(subId)
        }
    } catch (e: Exception) {
        AppLogger.log("SMS", "取上网卡失败，回退默认卡 ${e.message}")
        @Suppress("DEPRECATION")
        SmsManager.getDefault()
    }

    /** 日志里用的上网卡描述 */
    private fun smsCardDesc(): String = try {
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID ||
            subId == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID
        ) "默认卡" else "上网卡(subId=$subId)"
    } catch (_: Exception) {
        "默认卡"
    }

    /** 系统文件选择器返回：requestCode 400 = 选备份文件 */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 400) return
        if (resultCode != Activity.RESULT_OK) {
            return
        }
        val uri = data?.data
        if (uri == null) {
            bigToast("没有选到文件")
            return
        }
        onBackupFilePicked(uri)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        AppLogger.log("PERM", "requestCode=$requestCode results=${grantResults.joinToString()}")
        if (requestCode == 100) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startSystemLocation()
            } else {
                SettingsStore.setAskedLocPermission(this, true)
                val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                    this, Manifest.permission.ACCESS_FINE_LOCATION
                )
                AppLogger.log("PERM", "定位权限被拒绝 可再询问=$canAskAgain")
                if (canAskAgain) {
                    // 还能再问：提示一下，下次点「重新定位」会再弹系统框
                    setStatus("未获得定位权限，请点击“重新定位”再试")
                    bigToast("未获得定位权限，请点「重新定位」再允许一次")
                } else {
                    // 勾了「不再询问」：系统框以后不会再弹，只能带老人去设置
                    showLocPermissionGuide()
                }
            }
        } else if (requestCode == 101) {
            // 拿到 READ_PHONE_STATE 后立刻重读一次基站信息（不影响定位）
            updateCellInfo()
        } else if (requestCode == 200) {
            // Android 9 及以下：拿到存储权限后重试导出日志
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                exportLogToDownloads()
            } else {
                bigToast("未获得存储权限，无法导出到下载目录")
            }
        } else if (requestCode == 201) {
            // Android 9 及以下：拿到存储权限后重试导出备份
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                exportBackup()
            } else {
                bigToast("未获得存储权限，无法导出备份到下载目录")
            }
        } else if (requestCode == 300) {
            // 发短信权限
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                sendSmsNow()
            } else {
                SettingsStore.setAskedSmsPermission(this, true)
                // 还能再问 vs 已被「拒绝且不再询问」永久拒绝，提示不同
                val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                    this, Manifest.permission.SEND_SMS
                )
                AppLogger.log("SMS", "SEND_SMS 被拒绝 可再询问=$canAskAgain，降级为跳转短信 App")
                if (canAskAgain) {
                    bigToast("未获得短信权限，已打开短信，请手动点发送")
                } else {
                    bigToast(
                        "短信权限已被拒绝，已打开短信，请手动点发送。\n" +
                            "想一键发送：设置 → 应用 → 我在哪 → 权限 → 短信"
                    )
                }
                shareToSmsViaApp()
            }
        }
    }

    /** 降级路径：跳转系统短信 App，收件人和内容预填（仅在无 SEND_SMS 权限时用） */
    private fun shareToSmsViaApp() {
        val text = pendingSmsText ?: locationText(includeName = false)
        val number = SettingsStore.getSmsTo(this).replace(Regex("[\\s-]"), "")
        pendingSmsText = null
        val toUri = Uri.parse(if (number.isBlank()) "smsto:" else "smsto:$number")
        val viewUri = Uri.parse(if (number.isBlank()) "sms:" else "sms:$number")
        // 不同 ROM 的短信 App 认的字段不一样：sms_body 最常见，EXTRA_TEXT 兜住部分机型
        val candidates = listOf(
            Intent(Intent.ACTION_SENDTO, toUri).apply {
                putExtra("sms_body", text)
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra("exit_on_sent", true)
            },
            Intent(Intent.ACTION_VIEW, viewUri).apply {
                putExtra("sms_body", text)
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra("exit_on_sent", true)
            }
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                AppLogger.log("SMS", "降级跳转短信 App action=${intent.action} 预填号码=${Mask.phone(number)}")
                return
            } catch (_: ActivityNotFoundException) {
                // 换下一种方式再试
            } catch (e: Exception) {
                AppLogger.log("SMS", "跳转短信 App 异常 ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        AppLogger.log("SMS", "未找到可用的短信 App")
        bigToast("未找到短信应用，请检查系统是否安装短信 App")
    }

    override fun onResume() {
        super.onResume()
        // 回到前台恢复屏幕常亮
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 语音引擎放久可能被系统回收（对象还在但已失联）：隔超过 60 秒就静默重建一次，
        // 用户切回来第一次点朗读就能用，不必等点击后再自愈。
        if (tts != null && !ttsInitInFlight && !isSpeaking &&
            System.currentTimeMillis() - ttsLastActiveAt > 60_000L) {
            try { tts?.shutdown() } catch (_: Exception) { }
            tts = null
            ttsReady = false
            initTts(force = true)
        }
        // App 回到前台：已有权限时恢复定位监听（首次进入由 onCreate 的 requestLocation 负责）
        if (::tvStatus.isInitialized) {
            val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
            if (fine == PackageManager.PERMISSION_GRANTED && coarse == PackageManager.PERMISSION_GRANTED) {
                // 回到前台时，界面上的位置可能已经过期：先标记为定位中，
                // 等实时结果回来再显示“定位成功”，避免把旧坐标当成本刻位置。
                // 仅在「之前确实实时定位过」时重置，否则首次启动会把“上次位置”的提示冲掉
                if (hasFix && hasRealFix) {
                    hasRealFix = false
                    setStatus("正在定位…请稍等几秒")
                }
                startSystemLocation()
                // ②③ 走独立一路 2 秒快刷；①④ 仍由上面那路按 Key 间隔驱动
                startFastLocation()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // App 切到后台：清除屏幕常亮，恢复系统自动熄屏
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 切后台停掉定位点数的定时刷新，避免后台空转
        if (::tvStatus.isInitialized) tvStatus.removeCallbacks(locProgressTick)
        // 注销定位监听，停止耗电；同时停止朗读
        stopSystemLocation()
        stopFastLocation()
        // 卫星信息 / 基站信息已改为独立页面：它们的回调各自在 onPause 里注销，
        // 这里只负责主界面自己的定位与快刷，不再关闭任何面板
        if (isSpeaking) {
            stopSynthPlayback()
            tts?.stop()
            resetSpeakButton()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopSystemLocation()
        stopFastLocation()
        if (smsReceiverRegistered) {
            try { unregisterReceiver(smsSentReceiver) } catch (_: Exception) { }
            smsReceiverRegistered = false
        }
        btnSpeak.removeCallbacks(speakTimeout)
        btnSpeak.removeCallbacks(ttsAliveWatch)
        btnSpeak.removeCallbacks(ttsInitTimeout)
        try { ttsPendingEngine?.shutdown() } catch (_: Exception) { }
        ttsPendingEngine = null
        pendingSpeak = null
        stopSynthPlayback()
        if (isSpeaking) try { tts?.stop() } catch (_: Exception) { }
        tts?.shutdown()
        geocodeExecutor.shutdownNow()
        poiExecutor.shutdownNow()
        shortAddrExecutor.shutdownNow()
        // 退出 App 自动恢复成正常定位：测试开关不落盘、不留成常开
        netOnlyTest = false
    }

    private companion object {
        /** 主界面「短地址 / 经纬度」的刷新节拍：每 2 秒一次，不受 Key 里的定位间隔限制 */
        const val FAST_REFRESH_MS = 2_000L

        /**
         * 测试开关：只用网络定位（基站 / Wi-Fi），不请求 GPS。
         * 只放内存里，不写设置 —— 退出 App（Activity 销毁 / 进程结束）自动恢复成 false。
         */
        @Volatile
        var netOnlyTest = false

        /** 本次启动是否已自动分享过位置邮件：只在内存里，每次冷启动 APP 重置一次 */
        @Volatile
        var autoSharedThisLaunch = false
    }
}
