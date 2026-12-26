package com.zhongshen.hongguotv.net

import com.zhongshen.hongguotv.core.Bytes
import com.zhongshen.hongguotv.core.Identity
import com.zhongshen.hongguotv.core.PureSign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 推荐流条目。 */
data class FeedItem(
    val seriesId: String,
    val vid: String,
    val title: String,
    val cover: String,
    /** 总时长（秒）。 */
    val duration: Int,
    val episodes: Int,
    val plays: Long,
    val tags: List<String>,
)

/**
 * 红果「推荐」信息流。移植自 PC 版 src/main/feed.js + app-api.js 的 signedPost：
 * POST /reading/distribution/category/landpage/v/，六头签名 + branchOf 抖动。
 */
object Feed {
    const val HOST = "api5-normal-sinfonlineb.fqnovel.com"
    const val PLAYBACK_UA = "com.phoenix.read/74332 (Linux; U; Android 9; SM-N9860; Build/PQ3A.190705.10241111;tt-ok/3.12.13.20)"

    /** JS pyEncode：只转 !'()，星号原样保留（resolution=1280*2772）。 */
    fun pyEncode(value: String): String {
        val sb = StringBuilder()
        for (b in Bytes.utf8(value)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            val keep = (c in 0x41..0x5A) || (c in 0x61..0x7A) || (c in 0x30..0x39) ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~' || ch == '*'
            if (keep) sb.append(ch)
            else if (ch == ' ') sb.append("%20")
            else sb.append('%').append("%02X".format(c))
        }
        return sb.toString()
    }

    /** 播放请求基础设备参数（插入序即 query 顺序，与 PC 版一致）。 */
    private val playbackDevice = LinkedHashMap<String, String>().apply {
        put("ac", "wifi"); put("channel", "update_64"); put("aid", "8662")
        put("app_name", "novelread"); put("version_code", "74332"); put("version_name", "7.4.3.32")
        put("device_platform", "android"); put("os", "android"); put("ssmix", "a")
        put("device_type", "25053RT47C"); put("device_brand", "Redmi"); put("language", "zh")
        put("os_api", "36"); put("os_version", "16"); put("manifest_version_code", "74332")
        put("resolution", "1280*2772"); put("dpi", "520"); put("update_version_code", "74332")
        put("host_abi", "arm64-v8a"); put("dragon_device_type", "phone"); put("pv_player", "74332")
        put("compliance_status", "0"); put("need_personal_recommend", "1")
        put("player_so_load", "1"); put("is_android_pad_screen", "0")
    }

    /** 通用签名 POST：六头签名 + branchOf 抖动到分支 0。带一次身份轮换重试。 */
    suspend fun signedPost(
        path: String,
        payload: JSONObject,
        identity: Identity,
        cookie: String = "",
        onRotateIdentity: (suspend () -> Identity)? = null,
    ): JSONObject {
        var current = identity
        var lastError: Exception? = null
        for (attempt in 0 until 2) {
            try {
                return doSignedPost(path, payload, current, cookie)
            } catch (e: Exception) {
                lastError = e
                android.util.Log.w(LOG_TAG, "signedPost 失败（第${attempt + 1}次）：${e.message}")
                val next = onRotateIdentity?.invoke() ?: break
                if (next.deviceId == current.deviceId) break
                current = next
            }
        }
        throw lastError ?: IllegalStateException("签名请求失败")
    }

    private suspend fun doSignedPost(path: String, payload: JSONObject, identity: Identity, cookie: String): JSONObject =
        withContext(Dispatchers.IO) {
            val bodyText = payload.toString()
            val bodyBuffer = Bytes.utf8(bodyText)
            val khronos = (System.currentTimeMillis() / 1000).toInt()
            val ticketBase = System.currentTimeMillis()
            var url = ""
            var ticket = ticketBase
            var branch = -1
            for (n in 0 until 256) {
                ticket = ticketBase + n
                val query = LinkedHashMap(playbackDevice)
                query["device_id"] = identity.deviceId
                query["iid"] = identity.iid
                query["ts"] = khronos.toString()
                query["_rticket"] = ticket.toString()
                val qs = query.entries.joinToString("&") { (k, v) -> "${pyEncode(k)}=${pyEncode(v)}" }
                url = "https://$HOST$path?$qs"
                branch = PureSign.branchOf(url, bodyBuffer, khronos)
                if (branch == 0) break
            }
            if (branch != 0) throw IllegalStateException("签名抖动 256 次未命中分支 0")

            val headers = LinkedHashMap(PureSign.sign(url, bodyBuffer, khronos))
            headers["User-Agent"] = PLAYBACK_UA
            headers["Accept"] = "application/json"
            headers["Content-Type"] = "application/json; charset=UTF-8"
            headers["x-ss-req-ticket"] = ticket.toString()
            headers["sdk-version"] = "2"
            headers["x-xs-from-web"] = "0"
            headers["x-tt-dt"] = ""
            headers["x-tt-store-region"] = "cn"
            headers["x-tt-store-region-src"] = "did"

            val response = HttpClient.execute(HttpRequest(url, "POST", headers, bodyBuffer, cookie))
            val text = response.text()
            android.util.Log.i(LOG_TAG, "签名POST响应 status=${response.status} bodyLen=${response.body.size} contentEncoding=${response.header("Content-Encoding")} contentType=${response.header("Content-Type")} x-tt-logid=${response.header("x-tt-logid")} 前80字=${text.take(80)}")
            if (response.status !in 200..299) {
                android.util.Log.e(LOG_TAG, "签名 POST HTTP ${response.status}: ${text.take(200)}")
                throw IllegalStateException("接口 HTTP ${response.status}")
            }
            if (text.isBlank()) throw IllegalStateException("接口返回空响应")
            val json = JSONObject(text)
            val code = json.optInt("Code", json.optInt("code", 0))
            if (code != 0) {
                android.util.Log.e(LOG_TAG, "签名 POST 业务错误 Code=$code ${json.toString().take(200)}")
                throw IllegalStateException("接口错误 Code $code ${json.optString("Message", json.optString("message", ""))}".trim())
            }
            json
        }

    const val MOVIE_GENRE = "film"
    val GENRES = listOf(
        Triple("short_play", "真人", "default"),
        Triple("comic_series", "漫剧", "comic_series"),
        Triple("ai_series", "AI剧", "ai_series"),
        Triple(MOVIE_GENRE, "电影", "movie"),
    )

    /** 拉一页推荐。seen 为已展示过的 seriesId，避免重复。真人/漫剧走 distribution，电影走官方书城 channel。 */
    suspend fun fetch(genre: String, offset: Int, sessionId: String, seen: List<String>, identity: Identity): FeedPage =
        withContext(Dispatchers.IO) {
            if (genre == MOVIE_GENRE) return@withContext MovieFeed.fetch(identity)
            val key = GENRES.firstOrNull { it.first == genre } ?: GENRES[0]
            val selectItems = JSONObject().apply {
                put("genre", JSONArray().put(key.first))
                put("sort", JSONArray()); put("gender", JSONArray())
                put("category_dim_theme", JSONArray()); put("category_dim_role", JSONArray())
                put("category_dim_epoch", JSONArray()); put("online_time", JSONArray())
                put("creation_status", JSONArray())
            }
            val payload = JSONObject().apply {
                put("req_scene", key.third)
                put("offset", if (offset > 0) offset else 0)
                put("limit", 18)
                put("req_type", "only_content")
                put("need_selector_panel", false)
                put("client_req_type", if (offset > 0) 2 else 3)
                put("session_id", sessionId.ifEmpty { UUID.randomUUID().toString() })
                put("filter_ids", seen.distinct().takeLast(60).joinToString(","))
                put("select_items", selectItems)
            }
            val json = signedPost("/reading/distribution/category/landpage/v/", payload, identity)
            val data = json.optJSONObject("data") ?: JSONObject()
            val rows = data.optJSONArray("video_data") ?: JSONArray()
            val items = mutableListOf<FeedItem>()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val seriesId = row.optString("series_id", "")
                if (seriesId.isEmpty()) continue
                val tags = mutableListOf<String>()
                row.optJSONArray("sub_title_list")?.let { arr ->
                    for (j in 0 until minOf(arr.length(), 3)) {
                        val entry = arr.opt(j)
                        val text = if (entry is JSONObject) entry.optString("content", "") else entry?.toString().orEmpty()
                        if (text.isNotEmpty()) tags.add(text)
                    }
                }
                items.add(
                    FeedItem(
                        seriesId = seriesId,
                        vid = row.optString("vid", ""),
                        title = row.optString("title", "未命名").ifEmpty { "未命名" },
                        cover = row.optString("cover", ""),
                        duration = ((row.optLong("duration", 0)) / 1000).toInt(),
                        episodes = row.optInt("episode_cnt", 0),
                        plays = row.optLong("play_cnt", 0),
                        tags = tags,
                    ),
                )
            }
            FeedPage(
                items = items,
                nextOffset = data.optLong("next_offset", offset + items.size.toLong()).toInt(),
                hasMore = data.optBoolean("has_more", false),
                sessionId = data.optString("session_id", sessionId),
            )
        }
}

data class FeedPage(
    val items: List<FeedItem>,
    val nextOffset: Int,
    val hasMore: Boolean,
    val sessionId: String,
)