package com.wozai.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 备份文件：把地图 Key、联系人姓名与号码、常用位置（导航地址）、邮箱设置导出成一个 JSON 文本，
 * 换机或重装后可导入恢复。
 *
 * 只备份「填了要重填很麻烦」的设置，不含运行日志和历史位置。
 * 文件里带 app/type 标记，导入时先校验，避免把别的 txt/json 误当备份。
 *
 * 格式版本：
 * - 1：Key + 联系人
 * - 2：在 1 的基础上增加 places（常用位置，最多 5 个槽位）
 * - 3：在 2 的基础上增加 email（邮箱设置，不含两个发送开关）
 * 导入兼容旧版：没有 places 字段就当作空列表；没有 email 字段（或不是对象）视为旧备份，
 * 不动本机邮箱设置。两个发送开关（分享位置时发送邮件 / APP首次启动时发送邮件）始终不备份、不改动。
 */
object Backup {

    /** 文件标记：不是这两个值的文件一律拒绝导入 */
    private const val APP_TAG = "wo-zai-na"
    private const val TYPE_TAG = "backup"
    private const val FORMAT = 3

    /** 备份里的一个常用位置（slot 为 1..5 的槽位号，保持导入后顺序不变） */
    data class SlotPlace(
        val slot: Int,
        val name: String,
        val lat: Double,
        val lng: Double,
        val poiName: String
    )

    /** 备份里的邮箱设置（不含「分享位置时发送邮件」「APP首次启动时发送邮件」两个开关） */
    data class EmailData(
        val domain: String,
        val from: String,
        val password: String,
        val nickname: String,
        val subject: String,
        val recipients: List<String>,
        val nicknames: List<String>,
        val host: String,
        val port: String,
        val ssl: Boolean,
        val startTls: Boolean
    )

    /** 备份内容 */
    data class Data(
        val amapKey: String,
        val tencentKey: String,
        val smsName: String,
        val smsNumber: String,
        val places: List<SlotPlace> = emptyList(),
        val email: EmailData? = null
    )

    /** 从当前设置生成备份文本（缩进 2 空格，方便用户自己打开看） */
    fun buildJson(context: Context): String {
        val o = JSONObject()
        o.put("app", APP_TAG)
        o.put("type", TYPE_TAG)
        o.put("format", FORMAT)
        o.put("exportedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
        o.put("amapKey", SettingsStore.getAmapKey(context))
        o.put("tencentKey", SettingsStore.getTencentKey(context))
        o.put("smsName", SettingsStore.getSmsName(context))
        o.put("smsNumber", SettingsStore.getSmsTo(context))
        val arr = JSONArray()
        PlacesStore.all(context).forEachIndexed { i, place ->
            if (place != null) {
                arr.put(
                    JSONObject().apply {
                        put("slot", i + 1)
                        put("name", place.name)
                        put("lat", place.lat)
                        put("lng", place.lng)
                        put("poiName", place.poiName)
                    }
                )
            }
        }
        o.put("places", arr)
        o.put(
            "email",
            JSONObject().apply {
                put("domain", SettingsStore.getEmailDomain(context))
                put("from", SettingsStore.getEmailPrefix(context))
                put("password", SettingsStore.getEmailPassword(context))
                put("nickname", SettingsStore.getEmailNickname(context))
                put("subject", SettingsStore.getEmailSubject(context))
                put("recipients", JSONArray(SettingsStore.getEmailRecipients(context)))
                put("recipientNicknames", JSONArray(SettingsStore.getEmailRecipientNicknames(context)))
                put("host", SettingsStore.getEmailHost(context))
                put("port", SettingsStore.getEmailPortText(context))
                put("ssl", SettingsStore.getEmailSsl(context))
                put("startTls", SettingsStore.getEmailStartTls(context))
            }
        )
        return o.toString(2)
    }

    /**
     * 解析备份文本；格式不对或不是本 App 的备份就抛异常，由调用方提示用户。
     * 号码为空允许（用户可能只设了 Key），非空则校格式，与界面填写规则一致。
     * 位置里非法/越界的条目跳过，不让一处坏数据毁掉整份备份。
     */
    fun parse(text: String): Data {
        val o = try {
            JSONObject(text)
        } catch (_: Exception) {
            throw Exception("不是 JSON 格式")
        }
        if (o.optString("app") != APP_TAG || o.optString("type") != TYPE_TAG) {
            throw Exception("不是「我在哪」的备份文件")
        }
        val number = o.optString("smsNumber").trim().replace(Regex("[\\s-]"), "")
        if (number.isNotEmpty() && !number.matches(Regex("\\+?\\d{5,20}"))) {
            throw Exception("备份里的手机号格式不对")
        }
        return Data(
            amapKey = o.optString("amapKey").trim(),
            tencentKey = o.optString("tencentKey").trim(),
            smsName = o.optString("smsName").trim(),
            smsNumber = number,
            places = parsePlaces(o.optJSONArray("places")),
            email = parseEmail(o.optJSONObject("email"))
        )
    }

    private fun parseEmail(o: JSONObject?): EmailData? {
        if (o == null) return null
        val recipients = ArrayList<String>()
        val nicknames = ArrayList<String>()
        val tosArr = o.optJSONArray("recipients")
        val nicksArr = o.optJSONArray("recipientNicknames")
        if (tosArr != null) {
            for (i in 0 until tosArr.length()) {
                val addr = tosArr.optString(i).trim()
                if (addr.isEmpty()) continue
                recipients.add(addr)
                nicknames.add(nicksArr?.optString(i, "")?.trim() ?: "")
            }
        }
        return EmailData(
            domain = o.optString("domain").trim().ifEmpty { EmailSender.DOMAINS[0] },
            from = o.optString("from").trim(),
            password = o.optString("password").trim(),
            nickname = o.optString("nickname").trim(),
            subject = o.optString("subject").trim(),
            recipients = recipients,
            nicknames = nicknames,
            host = o.optString("host").trim(),
            port = o.optString("port").trim(),
            ssl = o.optBoolean("ssl", true),
            startTls = o.optBoolean("startTls", false)
        )
    }

    private fun parsePlaces(arr: JSONArray?): List<SlotPlace> {
        if (arr == null) return emptyList()
        val out = ArrayList<SlotPlace>()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val slot = p.optInt("slot", 0)
            val name = p.optString("name").trim()
            val lat = p.optDouble("lat", Double.NaN)
            val lng = p.optDouble("lng", Double.NaN)
            if (slot !in 1..PlacesStore.SLOT_COUNT) continue
            if (name.isEmpty()) continue
            if (lat.isNaN() || lng.isNaN()) continue
            if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) continue
            if (lat == 0.0 && lng == 0.0) continue
            out.add(SlotPlace(slot, name, lat, lng, p.optString("poiName").trim()))
        }
        return out
    }

    /**
     * 写入设置：整体覆盖当前值。
     * 常用位置先清空 5 个槽位再写入备份里的，保证导入后与备份完全一致（不会残留旧地址）。
     */
    fun apply(context: Context, data: Data) {
        SettingsStore.setAmapKey(context, data.amapKey)
        SettingsStore.setTencentKey(context, data.tencentKey)
        SettingsStore.setSmsName(context, data.smsName)
        SettingsStore.setSmsTo(context, data.smsNumber)
        for (slot in 1..PlacesStore.SLOT_COUNT) PlacesStore.clear(context, slot)
        for (p in data.places) {
            PlacesStore.set(context, p.slot, p.name, p.lat, p.lng, p.poiName)
        }
        // 邮箱设置：备份里有 email 段就整体覆盖；旧版备份没有 email 段时不动本机邮箱。
        // 两个发送开关不在这里设置，导入时保持本机原值。
        val e = data.email
        if (e != null) {
            SettingsStore.setEmailDomain(context, e.domain)
            SettingsStore.setEmailPrefix(context, e.from)
            SettingsStore.setEmailPassword(context, e.password)
            SettingsStore.setEmailNickname(context, e.nickname)
            SettingsStore.setEmailSubject(context, e.subject)
            SettingsStore.setEmailRecipients(context, e.recipients)
            SettingsStore.setEmailRecipientNicknames(context, e.nicknames)
            SettingsStore.setEmailHost(context, e.host)
            SettingsStore.setEmailPortText(context, e.port)
            SettingsStore.setEmailSsl(context, e.ssl)
            SettingsStore.setEmailStartTls(context, e.startTls)
        }
    }
}
