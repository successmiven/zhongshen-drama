package com.zhongshen.hongguotv.net

import com.zhongshen.hongguotv.core.Bytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** 扫码登录会话状态。 */
enum class QrStatus { PENDING, SIGNED_IN, EXPIRED, CANCELLED }

/** 二维码会话信息。 */
data class QrSession(val loginId: String, val image: String, val expiresInSec: Int)

/** 轮询结果。 */
data class QrPollResult(val status: QrStatus, val cookie: String = "")

/** 已登录账号的基础身份（仅用于资料读取，不用作会话有效性的唯一依据）。 */
data class WebAccount(val userId: String, val name: String, val avatar: String)

/** 极简 cookie jar：只管写回与拼接（对齐 account.js CookieJar）。 */
class CookieJar(seed: String = "") {
    private val map = LinkedHashMap<String, String>()

    init {
        if (seed.isNotEmpty()) {
            for (piece in seed.split(";")) {
                val index = piece.indexOf('=')
                if (index > 0) map[piece.substring(0, index).trim()] = piece.substring(index + 1).trim()
            }
        }
    }

    /** 吸收 Set-Cookie 头（只取 name=value 段）。 */
    fun absorb(setCookieHeaders: List<String>) {
        for (line in setCookieHeaders) {
            val first = line.split(";")[0]
            val index = first.indexOf('=')
            if (index <= 0) continue
            val name = first.substring(0, index).trim()
            val value = first.substring(index + 1).trim()
            if (name.isNotEmpty()) map[name] = value
        }
    }

    fun header(): String = map.entries.joinToString("; ") { (k, v) -> "$k=$v" }

    fun hasSession(): Boolean = SESSION_COOKIE_NAMES.any { map[it]?.isNotEmpty() == true }

    companion object {
        private val SESSION_COOKIE_NAMES = listOf("sessionid", "sessionid_ss")
    }
}

/**
 * 扫码登录（红果 passport 二维码接口）。移植自 PC 版 src/main/account.js。
 *
 * 流程：
 *   GET /passport/web/get_qrcode/      → token + base64 二维码
 *   GET /passport/web/check_qrconnect/ → 扫码状态；confirmed 时给 redirect_url
 *   跟随 redirect_url 拿到 sessionid / sessionid_ss，即为登录态。
 */
object QrLogin {
    private const val WEB_BASE = "https://hongguoduanju.com"
    private const val WEB_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
    private val WEB_QUERY = linkedMapOf(
        "aid" to "513755",
        "passport_jssdk_version" to "3.4.10",
        "passport_jssdk_type" to "normal",
        "account_sdk_source" to "web",
        "is_from_ttaccountsdk" to "1",
        "language" to "zh",
    )
    private const val QR_TTL_MS = 3 * 60 * 1000L

    private data class QrEntry(val token: String, val jar: CookieJar, val expiresAt: Long)

    private val sessions = HashMap<String, QrEntry>()

    /** JS new URL 的 searchParams.set 语义：按插入序拼接已有参数再覆盖同名键。 */
    private fun mergeQuery(base: LinkedHashMap<String, String>, override: Map<String, String>): String {
        val merged = LinkedHashMap(base)
        for ((k, v) in override) merged[k] = v
        return merged.entries.joinToString("&") { (k, v) ->
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }
    }

    private suspend fun webGet(pathname: String, params: Map<String, String>, jar: CookieJar): JSONObject =
        withContext(Dispatchers.IO) {
            val url = "$WEB_BASE$pathname?${mergeQuery(WEB_QUERY as LinkedHashMap<String, String>, params)}"
            val cookie = jar.header()
            android.util.Log.i(LOG_TAG, "QR webGet $pathname cookie=${if (cookie.isEmpty()) "-" else cookie.take(60)}")
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", WEB_UA)
                conn.setRequestProperty("Referer", "$WEB_BASE/")
                conn.setRequestProperty("Origin", WEB_BASE)
                conn.setRequestProperty("Accept", "application/json, text/javascript")
                if (cookie.isNotEmpty()) conn.setRequestProperty("Cookie", cookie)
                val status = conn.responseCode
                val stream = if (status in 200..399) conn.inputStream else conn.errorStream
                val raw = stream?.readBytes() ?: ByteArray(0)
                val text = String(com.zhongshen.hongguotv.core.Bytes.gunzipOrRaw(raw), Charsets.UTF_8)
                jar.absorb(collectSetCookies(conn))
                android.util.Log.i(LOG_TAG, "QR webGet -> $pathname HTTP $status rawLen=${raw.size} textLen=${text.length} encoding=${conn.contentEncoding ?: "-"} type=${conn.contentType ?: "-"}")
                if (status !in 200..399) {
                    android.util.Log.e(LOG_TAG, "QR webGet HTTP $status body=${text.take(200)}")
                    throw IllegalStateException("登录接口 HTTP $status")
                }
                if (text.isBlank()) throw IllegalStateException("登录接口空响应（HTTP $status）")
                try {
                    JSONObject(text)
                } catch (_: Exception) {
                    android.util.Log.e(LOG_TAG, "QR webGet 非 JSON body=${text.take(200)}")
                    throw IllegalStateException("登录接口返回非 JSON")
                }
            } finally {
                conn.disconnect()
            }
        }

    private fun collectSetCookies(conn: java.net.HttpURLConnection): List<String> {
        val out = mutableListOf<String>()
        for ((key, values) in conn.headerFields) {
            if (key != null && key.equals("Set-Cookie", true)) out.addAll(values)
        }
        return out
    }

    private fun dataOf(payload: JSONObject): JSONObject =
        payload.optJSONObject("data") ?: payload

    /** 取一张登录二维码。 */
    suspend fun startQrLogin(): QrSession = withContext(Dispatchers.IO) {
        val jar = CookieJar()
        val payload = webGet("/passport/web/get_qrcode/", mapOf("next" to "$WEB_BASE/"), jar)
        val data = dataOf(payload)
        val token = data.optString("token", "").trim()
        val source = data.optString("qrcode", "").trim()
        android.util.Log.i(
            LOG_TAG,
            "QR get_qrcode payloadKeys=${payload.keys().asSequence().toList()} dataKeys=${data.keys().asSequence().toList()} " +
                "tokenLen=${token.length} sourceLen=${source.length} sourceHead=${source.take(100).replace('\n', ' ')} sourceTail=${source.takeLast(24)}",
        )
        if (token.isEmpty() || source.isEmpty()) {
            val message = payload.optString("message", "").ifEmpty { data.optString("description", "") }
                .ifEmpty { "二维码接口返回异常" }
            android.util.Log.e(LOG_TAG, "QR 取码失败 payload=${payload.toString().take(300)}")
            throw IllegalStateException("获取二维码失败：$message")
        }
        val image = if (Regex("^data:image/", RegexOption.IGNORE_CASE).matches(source)) source
        else "data:image/png;base64,${source.substringAfterLast("base64,")}"
        val expire = data.optLong("expire_time", 0)
        val expiresIn = if (expire > 1_000_000_000L) {
            ((expire - System.currentTimeMillis() / 1000).toInt()).coerceIn(0, 600)
        } else {
            (if (expire <= 0) 180 else expire.toInt()).coerceIn(60, 600)
        }
        val loginId = UUID.randomUUID().toString()
        sessions[loginId] = QrEntry(token, jar, System.currentTimeMillis() + minOf(QR_TTL_MS, expiresIn * 1000L))
        QrSession(loginId, image, expiresIn)
    }

    /** 跟随 redirect_url 把会话 cookie 收全（最多 5 跳，只允许 hongguoduanju.com）。 */
    private fun finishRedirect(value: String, jar: CookieJar) {
        var url = java.net.URL(java.net.URL(WEB_BASE), value)
        for (hop in 0 until 5) {
            if (url.protocol != "https" || !(url.host == "hongguoduanju.com" || url.host.endsWith(".hongguoduanju.com"))) {
                throw IllegalStateException("登录确认跳转到了不支持的站点")
            }
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", WEB_UA)
            conn.setRequestProperty("Referer", "$WEB_BASE/")
            conn.setRequestProperty("Cookie", jar.header())
            conn.responseCode
            jar.absorb(collectSetCookies(conn))
            val location = conn.getHeaderField("Location")
            val status = conn.responseCode
            conn.disconnect()
            if (status in listOf(301, 302, 303, 307, 308) && !location.isNullOrEmpty()) {
                url = java.net.URL(url, location)
                continue
            }
            break
        }
    }

    /** 读取已登录网页账号的基础资料，同时供扫码登录校验与首页 UID/昵称兜底使用。 */
    suspend fun fetchWebAccount(cookie: String): WebAccount? = withContext(Dispatchers.IO) {
        if (cookie.isEmpty()) return@withContext null
        try {
            val conn = java.net.URL("$WEB_BASE/passport/account/info/v2/").openConnection() as java.net.HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 12000
                conn.readTimeout = 12000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", WEB_UA)
                conn.setRequestProperty("Referer", "$WEB_BASE/")
                conn.setRequestProperty("Accept", "application/json, text/javascript")
                conn.setRequestProperty("Cookie", cookie)
                if (conn.responseCode !in 200..299) return@withContext null
                val stream = conn.inputStream
                val text = stream.readBytes().let { String(Bytes.gunzipOrRaw(it), Charsets.UTF_8) }
                if (text.isBlank()) return@withContext null
                val data = dataOf(JSONObject(text))
                val uid = data.optString("user_id_str", "").trim().ifEmpty {
                    data.opt("user_id")?.toString()?.takeIf { regexUid.matches(it) }.orEmpty()
                }
                val rawName = listOf("nickname", "screen_name", "user_name", "name").firstNotNullOfOrNull { key ->
                    data.optString(key, "").trim().takeIf { it.isNotEmpty() }
                }.orEmpty().filter { !it.isISOControl() }.take(128)
                val rawAvatar = listOf("avatar_url", "avatar_thumb", "avatar_medium", "avatar_larger", "avatar", "user_avatar")
                    .firstNotNullOfOrNull { key -> data.optString(key, "").trim().takeIf { it.startsWith("https://") && it.length <= 4096 } }
                    .orEmpty()
                if (uid.isNotEmpty() || rawName.isNotEmpty()) WebAccount(uid, rawName, rawAvatar) else null
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private val regexUid = Regex("^[0-9]{6,30}$")

    /** 用 Cookie 调账号信息接口，确认会话有效。 */
    suspend fun verifySession(cookie: String): Boolean = fetchWebAccount(cookie) != null

    /** 轮询扫码状态。 */
    suspend fun pollQrLogin(loginId: String): QrPollResult = withContext(Dispatchers.IO) {
        val session = sessions[loginId] ?: return@withContext QrPollResult(QrStatus.EXPIRED)
        if (System.currentTimeMillis() > session.expiresAt) {
            sessions.remove(loginId)
            return@withContext QrPollResult(QrStatus.EXPIRED)
        }
        val data = dataOf(
            webGet("/passport/web/check_qrconnect/", mapOf("next" to "$WEB_BASE/", "token" to session.token), session.jar),
        )
        val status = data.optString("status", "")
        if (status in listOf("5", "expired")) {
            sessions.remove(loginId)
            return@withContext QrPollResult(QrStatus.EXPIRED)
        }
        if (status !in listOf("3", "confirmed")) return@withContext QrPollResult(QrStatus.PENDING)

        if (data.has("redirect_url") && !data.isNull("redirect_url")) finishRedirect(data.optString("redirect_url"), session.jar)
        if (!session.jar.hasSession()) return@withContext QrPollResult(QrStatus.PENDING)

        val cookie = session.jar.header()
        if (!verifySession(cookie)) return@withContext QrPollResult(QrStatus.PENDING)
        sessions.remove(loginId)
        QrPollResult(QrStatus.SIGNED_IN, cookie)
    }

    fun cancelQrLogin(loginId: String): Boolean {
        sessions.remove(loginId)
        return true
    }
}