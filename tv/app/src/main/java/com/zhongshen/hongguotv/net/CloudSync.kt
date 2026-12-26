package com.zhongshen.hongguotv.net

import com.zhongshen.hongguotv.core.Identity
import com.zhongshen.hongguotv.core.PureSign
import org.json.JSONArray
import org.json.JSONObject

/** 云端观看记录条目（与手机 App 同步）。bookId/vid 一律用字符串保精度。 */
data class CloudHistory(
    val bookId: String,
    val bookName: String,
    val thumbUrl: String,
    /** 当前集序号（1 起）。 */
    val vidIndex: Int,
    /** 当前集 vid（数字串）。 */
    val vid: String,
    val episodeCount: Int,
    /** 已播位置（毫秒）。 */
    val positionMs: Long,
    /** 本集时长（毫秒）。 */
    val durationMs: Long,
    val updatedAtMs: Long,
    val seasonIndex: Int = 0,
    val multiSeason: Boolean = false,
)

/**
 * 云端观看记录双向同步。移植自参考实现 OfficialApiClient/OfficialLibrary 的已验证报文：
 *   拉取 GET  /reading/bookapi/read_history/list/v
 *   上报 POST /reading/bookapi/read_history/update/v
 * 请求形态：设备基础参数（排序 query）+ 六头签名（PureSign）+ 登录 Cookie。
 */
object CloudSync {
    private const val API = "https://api5-normal-lq.fqnovel.com"
    private const val UA = "com.phoenix.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"

    /** 设备基础参数（TreeMap 排序语义，键值固定）。 */
    private fun baseQuery(identity: Identity): LinkedHashMap<String, String> {
        val params = sortedMapOf(
            "ac" to "wifi", "aid" to "8662", "app_name" to "novelread",
            "channel" to "update_64", "device_brand" to "Redmi",
            "device_id" to identity.deviceId, "device_platform" to "android",
            "device_type" to "25053RT47C", "dpi" to "520", "iid" to identity.iid,
            "language" to "zh", "manifest_version_code" to "73532",
            "os" to "android", "os_api" to "36", "os_version" to "16",
            "resolution" to "1280*2772", "ssmix" to "a",
            "update_version_code" to "73532", "version_code" to "73532", "version_name" to "7.3.5.32",
        )
        val out = LinkedHashMap<String, String>()
        for ((k, v) in params) out[k] = v
        out["cdid"] = identity.cdid
        return out
    }

    private fun encodeQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }

    /** 签名并执行一次云接口调用，返回完整响应（供需要兼容多种 data 包装的接口使用）。 */
    suspend fun callRaw(
        path: String,
        method: String,
        identity: Identity,
        cookie: String,
        extraParams: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): JSONObject = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val query = LinkedHashMap(baseQuery(identity))
        query.putAll(extraParams)
        val qs = encodeQuery(query)
        val url = "$API$path?$qs"
        val bodyBytes = body?.toString()?.toByteArray(Charsets.UTF_8)
        val ts = (System.currentTimeMillis() / 1000).toInt()
        val headers = LinkedHashMap(PureSign.sign(url, bodyBytes, ts))
        headers["User-Agent"] = UA
        headers["Accept"] = "application/json"
        headers["X-XS-From-Web"] = "0"
        headers["Sdk-Version"] = "2"
        headers["Passport-Sdk-Version"] = "6031190"
        headers["X-SS-DP"] = "8662"
        headers["X-Tt-Store-Region"] = "cn"
        headers["X-Tt-Store-Region-Src"] = "did"
        if (bodyBytes != null) {
            headers["Content-Type"] = "application/json; charset=utf-8"
            headers["X-Reading-Request"] = "${System.currentTimeMillis()}-${com.zhongshen.hongguotv.core.Bytes.randomIntBound(1 shl 30).toUInt()}"
        }
        val response = HttpClient.execute(HttpRequest(url, method, headers, bodyBytes, cookie))
        val payload = response.json()
        val code = payload.optInt("code", payload.optInt("Code", 0))
        if (code != 0) throw IllegalStateException("云端接口拒绝（$code ${payload.optString("message", "")}）".trim())
        payload
    }

    /** 常见接口的 data 节点；无 data 时返回空对象，保留原有调用方行为。 */
    suspend fun call(
        path: String,
        method: String,
        identity: Identity,
        cookie: String,
        extraParams: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): JSONObject = callRaw(path, method, identity, cookie, extraParams, body).optJSONObject("data") ?: JSONObject()

    /** 拉取云端观看记录（分页拉全）。 */
    suspend fun pullHistory(identity: Identity, cookie: String): List<CloudHistory> {
        val out = mutableListOf<CloudHistory>()
        var offset = 0L
        var page = 0
        while (page < 50) {
            page++
            val data = call(
                "/reading/bookapi/read_history/list/v", "GET", identity, cookie,
                extraParams = mapOf(
                    "limit" to "0", "offset" to offset.toString(),
                    "book_type" to "2", "full_field" to "false",
                    "query_soft_deleted" to "false", "last_min_read_timestamp_ms" to "0",
                    "is_first_load" to (if (offset == 0L) "true" else "false"),
                ),
            )
            val rows = data.optJSONArray("data_list") ?: JSONArray()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                if (row.optBoolean("is_delete", false)) continue
                val bookId = row.optString("book_id_str", "").ifEmpty {
                    row.opt("book_id")?.toString() ?: ""
                }
                if (bookId.isEmpty()) continue
                val vidIndex = row.optInt("vid_index", 0)
                val updatedAt = row.optLong("read_timestamp_ms", 0)
                if (vidIndex < 1 || updatedAt <= 0) continue
                out.add(
                    CloudHistory(
                        bookId = bookId,
                        bookName = row.optString("book_name", ""),
                        thumbUrl = row.optString("thumb_url", ""),
                        vidIndex = vidIndex,
                        vid = row.opt("vid")?.toString()?.takeIf { it != "null" } ?: "",
                        episodeCount = row.optInt("episode_cnt", 0),
                        positionMs = row.optLong("current_play_position", 0),
                        durationMs = row.optLong("duration", 0),
                        updatedAtMs = updatedAt,
                        seasonIndex = row.optInt("season_index", 0),
                        multiSeason = row.optBoolean("is_multi_season", false),
                    ),
                )
            }
            val hasMore = data.optBoolean("has_more", true)
            if (!hasMore || rows.length() == 0) break
            val next = data.optLong("next_offset", 0)
            offset = if (next > offset) next else offset + rows.length()
        }
        return out
    }

    /** 上报一条观看进度（与手机 App 完全同构的报文）。 */
    suspend fun reportProgress(identity: Identity, cookie: String, item: CloudHistory) {
        val stamp = System.currentTimeMillis()
        val history = JSONObject().apply {
            put("book_id", item.bookId.toLong())
            put("book_type", 2)
            put("vid", item.vid.toLong())
            put("vid_index", item.vidIndex)
            put("chapter_index", 0)
            put("current_play_position", item.positionMs)
            put("player_accumulate_total_time", item.positionMs)
            put("read_timestamp_ms", stamp)
            put("update_timestamp_ms", stamp)
            put("is_delete", false)
            put("is_interactive_game", false)
            put("is_listen_mode", false)
            put("is_multi_season", if (item.multiSeason) 1 else 0)
            put("season_index", item.seasonIndex)
            put("duration", item.durationMs)
            put("episode_cnt", item.episodeCount)
            put("digged_count", 0)
            put("user_digg", false)
            put("origin_novel_book_id", 0)
            put("recent_reads", 0)
            put("retain_video_play_time", 0)
            put("series_play_cnt", 0)
            put("tone_id", 0)
            put("use_soft_delete", false)
            put("meet_guide_comment_tag", false)
            put("user_playlet_comment_flag", false)
        }
        val body = JSONObject().put("update_datas", JSONArray().put(history))
        val data = call("/reading/bookapi/read_history/update/v", "POST", identity, cookie, body = body)
        // 成功时 data.update_fail_datas 为空数组
        val fails = data.optJSONArray("update_fail_datas")
        if (fails != null && fails.length() > 0) throw IllegalStateException("云端未确认上报")
    }

    /** 剧库收藏列表。 */
    suspend fun pullBookshelf(identity: Identity, cookie: String, userId: String): List<JSONObject> {
        val data = call(
            "/reading/bookapi/bookshelf/video/list/v", "GET", identity, cookie,
            extraParams = mapOf("target_user_id" to userId),
        )
        val rows = data.optJSONArray("video_shelf_info") ?: JSONArray()
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
    }

    /** 收藏/取消收藏一部剧。 */
    suspend fun setFavorite(identity: Identity, cookie: String, bookId: String, favorite: Boolean) {
        val row = JSONObject().apply {
            put("book_id", bookId.toLong())
            put("book_type", 2)
            put("modify_time", System.currentTimeMillis())
            put("video_shelf_operate_type", if (favorite) 0 else 1)
        }
        val body = JSONObject()
            .put("is_cancelled", false)
            .put("shark_extra", JSONObject().apply {
                put("enter_from", "0"); put("previous_page", "0"); put("page_list", "0")
                put("is_active_behavior", "1"); put("inactive_type", "0")
            })
            .put("update_bookshelf_video_list", JSONArray().put(row))
        call("/reading/bookapi/bookshelf/video/update/v", "POST", identity, cookie, body = body)
    }
}