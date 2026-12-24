package com.wozai.app

import android.util.Base64
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 邮箱发信：按设置里的发件邮箱/授权码/服务器信息，通过 SMTP 发一封纯文本邮件。
 * 目前只用于设置里的「测试」按钮；后续位置邮件发送复用 send()。
 * 不引第三方库：直接用系统 SSL/SSLSocket 实现，支持 SSL 直连（465）与 STARTTLS（587）。
 */
object EmailSender {

    /**
     * 预设域名（下拉里除「其他邮箱」外的选项）：
     * qq / foxmail / yeah.net / 163 / 126 / sina.com / sina.cn / 139 / 189 / icloud
     * （按用户要求去掉了 @exmail.qq.com、@gmail.com，需要时可选「其他邮箱」手动填服务器；
     *   presetServer 里仍保留这两条映射，保证旧配置仍能发信）
     */
    val DOMAINS = listOf(
        "@qq.com", "@foxmail.com", "@yeah.net", "@163.com", "@126.com",
        "@sina.com", "@sina.cn", "@139.com", "@189.cn", "@icloud.com"
    )
    const val OTHER = "other"

    data class Server(val host: String, val port: Int, val ssl: Boolean, val startTls: Boolean)

    /**
     * 按域名返回预设服务器，规则照 SmsForwarder 的 EmailUtils.sendMsg：
     * qq/foxmail → smtp.qq.com:465 SSL；exmail.qq.com → smtp.exmail.qq.com:465 SSL；
     * gmail → smtp.gmail.com:465 SSL；yeah.net → smtp.yeah.net:465 SSL；
     * 163 → smtp.163.com:465 SSL；126 → smtp.126.com:465 SSL；
     * sina.com → smtp.sina.com:465 SSL；sina.cn → smtp.sina.cn:465 SSL；
     * 139 → smtp.139.com:465 SSL；189 → smtp.189.cn:465 SSL；
     * icloud → smtp.mail.me.com:587 StartTLS（非 SSL）。
     * 不认识的域名返回 null（走「其他邮箱」手动填写主机、端口与 SSL/StartTLS 开关）。
     */
    fun presetServer(domain: String): Server? {
        val d = domain.trim().removePrefix("@").lowercase(Locale.US)
        return when (d) {
            "qq.com", "foxmail.com" -> Server("smtp.qq.com", 465, ssl = true, startTls = false)
            "exmail.qq.com" -> Server("smtp.exmail.qq.com", 465, ssl = true, startTls = false)
            "gmail.com" -> Server("smtp.gmail.com", 465, ssl = true, startTls = false)
            "yeah.net" -> Server("smtp.yeah.net", 465, ssl = true, startTls = false)
            "163.com" -> Server("smtp.163.com", 465, ssl = true, startTls = false)
            "126.com" -> Server("smtp.126.com", 465, ssl = true, startTls = false)
            "sina.com" -> Server("smtp.sina.com", 465, ssl = true, startTls = false)
            "sina.cn" -> Server("smtp.sina.cn", 465, ssl = true, startTls = false)
            "139.com" -> Server("smtp.139.com", 465, ssl = true, startTls = false)
            "189.cn" -> Server("smtp.189.cn", 465, ssl = true, startTls = false)
            "icloud.com" -> Server("smtp.mail.me.com", 587, ssl = false, startTls = true)
            else -> null
        }
    }

    data class Config(
        val email: String,
        val password: String,
        val nickname: String,
        val server: Server,
        val recipients: List<String>,
        val subject: String,
        /** 收件人昵称：与 recipients 按下标一一对应，作为 To 里的收件人显示名；缺省或空串则只显示邮箱地址 */
        val recipientNicknames: List<String> = emptyList()
    )

    /**
     * 发送一封纯文本邮件。成功返回 Unit，失败抛 Exception（message 已是可显示的中文原因）。
     */
    fun send(cfg: Config, body: String) {
        val timeoutMs = 15000
        val toClose = ArrayList<Socket>()
        try {
            val base = Socket()
            toClose.add(base)
            base.connect(InetSocketAddress(cfg.server.host, cfg.server.port), timeoutMs)
            base.soTimeout = 20000
            var sock: Socket = base
            if (cfg.server.ssl) {
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val s = sslFactory.createSocket(base, cfg.server.host, cfg.server.port, true) as SSLSocket
                val params = s.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                s.sslParameters = params
                s.startHandshake()
                sock = s
                toClose.add(s)
            }

            var reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            fun readReply(): Pair<Int, String> {
                val lines = ArrayList<String>()
                var code = 0
                while (true) {
                    val line = reader.readLine() ?: throw RuntimeException("服务器提前断开连接")
                    if (line.length >= 3) code = line.substring(0, 3).toIntOrNull() ?: 0
                    lines.add(line)
                    if (line.length < 4 || line[3] != '-') break
                }
                return code to lines.joinToString("\n")
            }
            fun sendRaw(cmd: String) {
                sock.getOutputStream().write((cmd + "\r\n").toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
            }
            fun expect(ok: Int, stage: String, cmd: String? = null) {
                val (code, text) = readReply()
                if (code != ok) throw RuntimeException("$stage 失败：${friendly(text)}")
            }
            fun ehlo() {
                sendRaw("EHLO wozai")
                val (code, text) = readReply()
                if (code != 250) throw RuntimeException("服务器握手失败：${friendly(text)}")
            }

            // 1. 服务器问候
            expect(220, "连接服务器")
            // 2. EHLO
            ehlo()
            // 3. STARTTLS（非 SSL 直连时）
            if (cfg.server.startTls) {
                sendRaw("STARTTLS")
                expect(220, "开启 StartTLS")
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val s = sslFactory.createSocket(sock, cfg.server.host, cfg.server.port, true) as SSLSocket
                val params = s.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                s.sslParameters = params
                s.startHandshake()
                sock = s
                toClose.add(s)
                // 升级 TLS 后输入流换了，重新建 reader
                reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                ehlo()
            }
            // 4. 登录 AUTH LOGIN
            sendRaw("AUTH LOGIN")
            expect(334, "发起登录")
            sendRaw(b64(cfg.email))
            expect(334, "提交账号")
            sendRaw(b64(cfg.password))
            val (authCode, authText) = readReply()
            if (authCode != 235) {
                throw RuntimeException("登录被拒绝，请检查发件邮箱和授权码（或登录密码）：${friendly(authText)}")
            }
            // 5. 信封
            sendRaw("MAIL FROM:<${cfg.email}>")
            expect(250, "设置发件人")
            for (rcpt in cfg.recipients) {
                sendRaw("RCPT TO:<$rcpt>")
                val (code, text) = readReply()
                if (code != 250 && code != 251) {
                    throw RuntimeException("收件人不被接受（$rcpt）：${friendly(text)}")
                }
            }
            sendRaw("DATA")
            expect(354, "准备发送正文")

            // 邮件头 + 正文（UTF-8 Base64，避免中文乱码）
            // From 地址即发件邮箱本身（已取消别名）；昵称作为发件人显示名
            val fromAddr = cfg.email
            val fromName = cfg.nickname.trim()
            val fromHeader = if (fromName.isEmpty()) "<$fromAddr>"
            else "=?UTF-8?B?${b64(fromName)}?= <$fromAddr>"
            val subject = cfg.subject.trim().ifEmpty { "我在哪APP" }
            val toHeader = cfg.recipients.mapIndexed { i, addr ->
                val toName = cfg.recipientNicknames.getOrNull(i)?.trim().orEmpty()
                if (toName.isEmpty()) "<$addr>" else "=?UTF-8?B?${b64(toName)}?= <$addr>"
            }.joinToString(", ")
            val sb = StringBuilder()
            sb.append("Date: ").append(rfc2822Date()).append("\r\n")
            sb.append("From: ").append(fromHeader).append("\r\n")
            sb.append("To: ").append(toHeader).append("\r\n")
            sb.append("Subject: =?UTF-8?B?").append(b64(subject)).append("?=\r\n")
            sb.append("MIME-Version: 1.0\r\n")
            sb.append("Content-Type: text/plain; charset=UTF-8\r\n")
            sb.append("Content-Transfer-Encoding: base64\r\n")
            sb.append("\r\n")
            val bodyB64 = b64(body)
            var i = 0
            while (i < bodyB64.length) {
                val end = minOf(i + 76, bodyB64.length)
                sb.append(bodyB64, i, end).append("\r\n")
                i = end
            }
            sendRaw(sb.toString() + ".")
            expect(250, "发送邮件")
            sendRaw("QUIT")
            // 不强制等 QUIT 回复；已收到 250 即视为成功
        } catch (e: SocketTimeoutException) {
            throw RuntimeException("连接超时，请检查主机、端口和网络")
        } catch (e: UnknownHostException) {
            throw RuntimeException("找不到服务器：${cfg.server.host}")
        } catch (e: SSLException) {
            throw RuntimeException("加密连接失败，请检查端口与 SSL/StartTLS 是否匹配（${e.message ?: e.javaClass.simpleName}）")
        } catch (e: RuntimeException) {
            throw e
        } catch (e: Exception) {
            throw RuntimeException("发送失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            for (s in toClose) {
                try { s.close() } catch (_: Exception) {}
            }
        }
    }

    private fun b64(s: String): String =
        Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private fun rfc2822Date(): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).format(Date())

    /** 把 SMTP 回复折成一行好读的中文提示 */
    private fun friendly(text: String): String =
        text.replace(Regex("\\s+"), " ").trim().take(160)
}
