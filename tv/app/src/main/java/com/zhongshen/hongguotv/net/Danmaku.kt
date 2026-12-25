package com.zhongshen.hongguotv.net

import com.zhongshen.hongguotv.core.Bytes
import com.zhongshen.hongguotv.core.DanmakuSign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 一条弹幕。 */
data class DanmakuItem(
    val time: Double,
    val text: String,
    val color: String,
    val mode: String, // scroll / top / bottom
)

/** 弹幕拉取结果（对齐 PC 版 fetchDanmaku 返回结构）。 */
data class DanmakuResult(
    val ok: Boolean,
    val items: List<DanmakuItem>,
    val truncated: Boolean = false,
    val partial: Boolean = false,
    val error: String = "",
) {
    val total: Int get() = items.size
}

/**
 * 弹幕分页拉取与归一化。移植自 PC 版 src/main/core/danmaku.js。
 * 弹幕接口用 danmaku-sign.js 的专用变体签名（与主站六头签名不同）。
 */
object Danmaku {
    private const val BASE_URL = "https://api5-normal-sinfonlineb.fqnovel.com"

    private const val USER_AGENT =
        "com.phoenix.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; " +
            "Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"

    private const val PAGE_COUNT = 90
    private const val MAX_PAGES = 20
    private const val MAX_ITEMS = 3000
    private const val MAX_TEXT_LEN = 200
    private const val MAX_TIME_SECONDS = 604800.0
    private const val MAX_EMPTY_PAGES = 2
    private const val PAGE_GAP_MS = 150L
    private const val EFFECTIVE_DURATION_MS = 3600000L
    private const val MAX_DURATION_MS = 24 * 60 * 60 * 1000L
    private const val REQUEST_TIMEOUT = 20000

    private data class CommentIdentity(val deviceId: String, val installId: String)

    private fun ensureIdentity(deviceId: String?, installId: String?): CommentIdentity {
        fun valid(v: String?) = v != null && Regex("^\\d{19}$").matches(v)
        return if (valid(deviceId) && valid(installId)) CommentIdentity(deviceId!!, installId!!)
        else CommentIdentity(DanmakuSign.newDeviceId(), DanmakuSign.newDeviceId())
    }

    private fun asText(value: Any?): String = when (value) {
        null -> ""
        is Boolean -> if (value) "1" else "0"
        else -> value.toString()
    }

    private fun normalizeColor(value: Any?): String {
        when (value) {
            is Number -> {
                val d = value.toDouble()
                if (d.isFinite()) {
                    if (d < 0) return "#FFFFFF"
                    return "#%06X".format(value.toLong() and 0xFFFFFF)
                }
            }
            is String -> {
                val text = value.trim()
                if (text.isEmpty()) return "#FFFFFF"
                if (Regex("^#[0-9a-f]{6}$", RegexOption.IGNORE_CASE).matches(text)) return text.uppercase()
                if (Regex("^#[0-9a-f]{3}$", RegexOption.IGNORE_CASE).matches(text)) {
                    return "#" + text.substring(1).map { "$it$it" }.joinToString("").uppercase()
                }
                if (!Regex("^(?:0x[0-9a-f]+|[0-9]+)$", RegexOption.IGNORE_CASE).matches(text)) return "#FFFFFF"
                val parsed = text.removePrefix("0x").toLongOrNull(16) ?: text.toLongOrNull(10)
                if (parsed != null && parsed >= 0) return "#%06X".format(parsed and 0xFFFFFF)
            }
        }
        return "#FFFFFF"
    }

    private fun normalizeMode(vararg holders: JSONObject?): String {
        for (holder in holders) {
            if (holder == null) continue
            for (key in listOf("mode", "danmaku_type", "position", "fix_type", "danmaku_position")) {
                if (!holder.has(key) || holder.isNull(key)) continue
                val token = asText(holder.opt(key)).trim().lowercase()
                if (token in listOf("top", "2", "fix_top", "顶部")) return "top"
                if (token in listOf("bottom", "3", "fix_bottom", "底部")) return "bottom"
            }
        }
        return "scroll"
    }

    private fun cleanControl(text: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val code = text.codePointAt(i)
            val ch = String(Character.toChars(code))
            sb.append(if (code < 0x20 || code == 0x7F || code == 0x2028 || code == 0x2029) ' ' else ch)
            i += ch.length
        }
        return sb.toString().trim()
    }

    /** JS 的毫秒时间戳归一化：非法/越界返回 null。 */
    private fun toSeconds(value: Any?): Double? {
        val num: Double = when (value) {
            is Number -> value.toDouble()
            is String -> if (Regex("^\\d+(?:\\.\\d+)?$").matches(value)) value.toDoubleOrNull() ?: return null else return null
            else -> return null
        }
        if (!num.isFinite()) return null
        val seconds = num / 1000.0
        return if (seconds < 0 || seconds > MAX_TIME_SECONDS) null else seconds
    }

    private data class RawDanmaku(val text: String, val timeRaw: Any?, val color: String, val mode: String)

    private data class ParsedPage(
        val items: List<RawDanmaku>,
        val nextMs: Long?,
        val hasMore: Boolean?,
    )

    private fun parsePage(payload: JSONObject?, vid: String): ParsedPage {
        val data = payload?.optJSONObject("data")
        if (data == null) return ParsedPage(emptyList(), null, null)
        val rows = data.optJSONArray("data_list") ?: JSONArray()

        var nextMs: Long? = null
        var hasMore: Boolean? = null

        data.optJSONObject("extra")?.let { extra ->
            val raw = asText(extra.opt("next_query_danmaku_list_time")).trim()
            if (raw.isNotEmpty()) raw.toLongOrNull()?.let { nextMs = it }
        }

        data.optJSONObject("common_list_info")?.let { info ->
            val flag = info.opt("has_more")
            hasMore = when (flag) {
                is Boolean -> flag
                is String -> flag.trim().lowercase() in listOf("1", "true", "yes")
                else -> if (asText(flag).isNotEmpty()) asText(flag) !in listOf("0", "false", "no") else null
            }
            var cursor = info.opt("cursor")
            if (cursor is String && cursor.trim().startsWith("{")) cursor = try {
                JSONObject(cursor.trim())
            } catch (_: Exception) {
                null
            }
            if (cursor is JSONObject) {
                for (key in listOf("end_offset_time", "next_offset_time", "offset")) {
                    if (!cursor.has(key)) continue
                    val candidate = asText(cursor.opt(key)).trim().toLongOrNull() ?: continue
                    if (nextMs == null || candidate > nextMs) nextMs = candidate
                    break
                }
            }
        }

        if (hasMore == false) nextMs = null

        val items = mutableListOf<RawDanmaku>()
        for (i in 0 until rows.length()) {
            val raw = rows.optJSONObject(i) ?: continue
            val comment = raw.optJSONObject("comment") ?: continue
            val common = comment.optJSONObject("common") ?: JSONObject()

            val groupId = asText(common.opt("group_id"))
            if (groupId.isNotEmpty() && groupId != vid) continue
            if (asText(common.opt("status")) != "1") continue

            val content = common.optJSONObject("content")
            val text = asText(content?.opt("text"))

            val expand = comment.optJSONObject("expand") ?: JSONObject()
            var timeRaw: Any? = if (expand.has("offset_time") && !expand.isNull("offset_time")) expand.opt("offset_time") else comment.opt("offset_time")

            var colorRaw: Any? = null
            var colorFound = false
            for (holder in listOfNotNull(content, common, expand, comment)) {
                for (key in listOf("color", "font_color", "text_color", "col")) {
                    if (holder.has(key)) {
                        colorRaw = holder.opt(key) // 与 JS 一致：值为 null 也算命中并跳出
                        colorFound = true
                        break
                    }
                }
                if (colorFound) break
            }

            items.add(RawDanmaku(text, timeRaw, normalizeColor(colorRaw), normalizeMode(raw, comment)))
        }

        if (nextMs != null && nextMs <= 0) nextMs = null
        return ParsedPage(items, nextMs, hasMore)
    }

    private fun buildBody(vid: String, bookId: String, start: Long, duration: Long): JSONObject = JSONObject().apply {
        put("comment_source", 601); put("server_channel", 1000)
        put("group_id", vid); put("group_type", 30); put("comment_type", 20)
        put("sort", 1); put("count", PAGE_COUNT); put("cursor", "")
        put("aid", 8662); put("compliance_status", 0)
        put(
            "business_param", JSONObject().apply {
                put("book_id", bookId)
                put("start_offset_time", start)
                put("playlet_item_duration", duration)
                put("need_danmaku_guide_type", JSONArray().put(1).put(3).put(4).put(2))
            },
        )
    }

    private suspend fun requestWindow(vid: String, bookId: String, start: Long, duration: Long, identity: CommentIdentity): JSONObject =
        withContext(Dispatchers.IO) {
            val stampMs = System.currentTimeMillis()
            val stamp = stampMs / 1000
            val nonce = Bytes.randomBytes(DanmakuSign.NONCE_BYTES)
            val rawQuery = DanmakuSign.buildQuery(stampMs, identity.deviceId, identity.installId)

            val headers = LinkedHashMap(
                DanmakuSign.signCommentHeaders(rawQuery, stamp, nonce),
            )
            headers["User-Agent"] = USER_AGENT
            headers["Accept"] = "application/json"
            headers["X-XS-From-Web"] = "0"
            headers["Sdk-Version"] = "2"
            headers["Content-Type"] = "application/json; charset=utf-8"
            headers["Comment-Source"] = "601"
            headers["Server-Channel"] = "1000"

            val url = "$BASE_URL/novel/commentapi/comment/list/$vid/v1/?$rawQuery"
            val response = HttpClient.execute(HttpRequest(url, "POST", headers, Bytes.utf8(buildBody(vid, bookId, start, duration).toString())), REQUEST_TIMEOUT)
            val text = response.text()
            if (text.isBlank()) throw IllegalStateException("弹幕接口空响应（HTTP ${response.status}）")
            val payload = try {
                JSONObject(text)
            } catch (_: Exception) {
                throw IllegalStateException("弹幕接口返回非 JSON")
            }
            val code = payload.optInt("code", payload.optInt("Code", 0))
            if (code != 0 || payload.optJSONObject("data")?.optJSONArray("data_list") == null) {
                val message = payload.optString("message", "")
                throw IllegalStateException("弹幕接口拒绝（$code${if (message.isNotEmpty()) " $message" else ""}）")
            }
            payload
        }

    /** 同文本短时间窗去重（移植自 ass.js dedupeDanmaku）。 */
    private fun dedupe(items: List<DanmakuItem>, windowSeconds: Double = 1.0): List<DanmakuItem> {
        val last = HashMap<String, Double>()
        val out = mutableListOf<DanmakuItem>()
        for (item in items) {
            val prev = last[item.text]
            if (prev != null && item.time - prev <= windowSeconds) continue
            last[item.text] = item.time
            out.add(item)
        }
        return out
    }

    /** 拉一集的全部弹幕。仅红果数字来源 vid 支持。 */
    suspend fun fetch(seriesId: String, vid: String, savedDeviceId: String? = null, savedInstallId: String?): DanmakuResult =
        withContext(Dispatchers.IO) {
            if (!Regex("^\\d{6,30}$").matches(seriesId.trim()) || !Regex("^\\d{6,30}$").matches(vid.trim())) {
                return@withContext DanmakuResult(ok = false, items = emptyList(), error = "仅红果来源的剧集支持弹幕")
            }
            val identity = ensureIdentity(savedDeviceId, savedInstallId)

            val collected = mutableListOf<DanmakuItem>()
            val seen = HashSet<String>()
            var start = 0L
            var duration = EFFECTIVE_DURATION_MS
            var emptyPages = 0
            var failure = ""
            var truncated = false

            try {
                for (page in 0 until MAX_PAGES) {
                    if (page > 0) delay(PAGE_GAP_MS)

                    val payload = try {
                        requestWindow(vid.trim(), seriesId.trim(), start, duration, identity)
                    } catch (error: Exception) {
                        failure = if (collected.isNotEmpty()) "后续弹幕加载中断，已保留已获取的部分" else (error.message ?: "弹幕接口不可用")
                        break
                    }

                    val parsed = parsePage(payload, vid.trim())
                    emptyPages = if (parsed.items.isNotEmpty()) 0 else emptyPages + 1

                    for (raw in parsed.items) {
                        val seconds = toSeconds(raw.timeRaw) ?: continue
                        val text = cleanControl(raw.text)
                        if (text.isEmpty() || text.length > MAX_TEXT_LEN) continue
                        val key = String.format("%.3f|", seconds) + text
                        if (!seen.add(key)) continue
                        collected.add(DanmakuItem(seconds, text, raw.color, raw.mode))
                        if (collected.size >= MAX_ITEMS) break
                    }

                    if (collected.size >= MAX_ITEMS) { truncated = true; break }
                    val nextMs = parsed.nextMs
                    if (nextMs == null) {
                        if (parsed.hasMore == true) truncated = true
                        break
                    }
                    if (nextMs <= start || nextMs > (MAX_TIME_SECONDS * 1000).toLong() || emptyPages >= MAX_EMPTY_PAGES || page == MAX_PAGES - 1) {
                        truncated = true
                        if (collected.isEmpty()) failure = "弹幕接口未返回有效数据"
                        break
                    }
                    start = nextMs
                    duration = maxOf(duration, start + EFFECTIVE_DURATION_MS).coerceAtMost(MAX_DURATION_MS)
                }
            } catch (_: Exception) {
                failure = "弹幕处理失败"
            }

            val items = dedupe(collected.sortedBy { it.time })
            DanmakuResult(
                ok = failure.isEmpty() || items.isNotEmpty(),
                items = items,
                truncated = truncated,
                partial = failure.isNotEmpty() && items.isNotEmpty(),
                error = if (items.isNotEmpty()) "" else failure,
            )
        }
}