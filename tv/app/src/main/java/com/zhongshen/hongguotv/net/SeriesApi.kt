package com.zhongshen.hongguotv.net

import com.zhongshen.hongguotv.core.Bytes
import com.zhongshen.hongguotv.core.Identity
import com.zhongshen.hongguotv.core.PureSign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 分集条目。vid 可能是数字串或新版 v1_ 令牌。 */
data class Episode(val vid: String, val index: Int, val title: String, val playable: Boolean = true)

/** 剧集详情。 */
data class SeriesDetail(
    val seriesId: String,
    val title: String,
    val cover: String,
    val description: String,
    val tags: List<String>,
    val total: Int,
    val episodes: List<Episode>,
)

/** 搜索结果条目。 */
data class SearchResult(
    val seriesId: String,
    val title: String,
    val cover: String,
    val episodeCount: Int,
    val description: String,
    val heat: String,
)

/**
 * 详情与搜索。
 *
 * - 分集列表优先走原生 App 接口（signedPost 的 new_category/landing，实测能拿到全量分集与数字 vid），
 *   失败再退回官网网页（限免/付费剧网页只公开前几集）。
 * - 搜索走签名接口 search/tab/v（官网网页搜索对非浏览器请求一律回 444，连 PC 版都要绕）。
 * - 标题/封面/简介等元数据取自官网 /detail 页的内嵌 _ROUTER_DATA。
 */
object SeriesApi {
    private const val SITE = "https://hongguoduanju.com"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    /** 分类落地页接口用的设备参数（对齐 openhongguo SDK：74332 族）。 */
    private val landingDevice = LinkedHashMap<String, String>().apply {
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

    /** 搜索结果缓存（30 秒，对齐 PC 版 web-api.js 的 cached）。 */
    private data class SearchCache(val at: Long, val results: List<SearchResult>)

    private val searchCache = mutableMapOf<String, SearchCache>()
    private const val SEARCH_CACHE_TTL_MS = 30_000L

    private suspend fun getText(url: String, referer: String = "$SITE/"): String = withContext(Dispatchers.IO) {
        val response = HttpClient.execute(HttpRequest(url, headers = mapOf(
            "User-Agent" to UA, "Referer" to referer, "Accept-Language" to "zh-CN,zh;q=0.9",
        )), timeoutMs = 15000)
        if (response.status !in 200..299) throw IllegalStateException("请求失败（HTTP ${response.status}）")
        response.text()
    }

    /** 官网公开兜底播放信息（新版 v1_ 令牌分集在 App 接口里只回空 data）。 */
    suspend fun fetchFallbackPlayInfo(vid: String): String? = withContext(Dispatchers.IO) {
        val itemId = vid
        if (!Regex("^(?:[0-9]{1,30}|v[0-9]+_[A-Za-z0-9_-]{8,128})$").matches(itemId)) return@withContext null
        try {
            val response = HttpClient.execute(HttpRequest(
                "$SITE/api/video/protected/fallback-play-info", "POST",
                mapOf(
                    "User-Agent" to UA, "Accept" to "application/json",
                    "Content-Type" to "application/json", "Referer" to "$SITE/",
                ),
                com.zhongshen.hongguotv.core.Bytes.utf8("""{"item_id":"$itemId"}"""),
            ), timeoutMs = 15000)
            val text = response.text()
            if (response.status !in 200..299 || text.isBlank()) return@withContext null
            val payload = JSONObject(text)
            val mainUrl = payload.optString("main_url", "")
            if (!mainUrl.startsWith("https://")) return@withContext null
            mainUrl
        } catch (_: Exception) {
            null
        }
    }

    // ==================== 签名接口（分集 / 搜索） ====================

    /**
     * 取整部剧的全量分集：原生 POST /novel/player/video_detail/v1/（host sinfonlinea）。
     * 旧实现猜的 /reading/bookapi/new_category/landing/v1/ 是 404；这个是 SDK listEpisodes 同款请求，
     * 响应 data.video_data.video_list[] 里带 vid / vid_index / disable_play，一次给全 84 集。
     */
    suspend fun fetchEpisodesViaApp(seriesId: String, identity: Identity): List<Episode> {
        val json = signedVideoDetail(seriesId, identity)
        val data = json.optJSONObject("data") ?: throw IllegalStateException("分集接口缺少 data")
        val videoData = data.optJSONObject("video_data") ?: throw IllegalStateException("分集接口缺少 video_data")
        val list = videoData.optJSONArray("video_list") ?: throw IllegalStateException("分集接口缺少 video_list")
        val episodes = mutableListOf<Episode>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val vid = item.optString("vid", "")
            if (vid.isEmpty()) continue
            val number = item.optInt("vid_index", i + 1).takeIf { it > 0 } ?: (i + 1)
            episodes.add(Episode(vid, number, "第${number}集", !item.optBoolean("disable_play", false)))
        }
        if (episodes.isEmpty()) throw IllegalStateException("App 分集接口返回空列表")
        episodes.sortBy { it.index }
        return episodes
    }

    /** 全量分集：POST 签名（body 参与签名，六头 + branch 抖动）。 */
    private suspend fun signedVideoDetail(seriesId: String, identity: Identity): JSONObject = withContext(Dispatchers.IO) {
        val biz = JSONObject().apply {
            put("caller_scene", "single_col")
            put("detail_page_version", 0)
            put("from_video_id", "")
            put("need_all_video_definition", false)
            put("need_mp4_align", false)
            put("source", 4)
            put("video_id_type", 1)
        }
        val payload = JSONObject().apply {
            put("biz_param", biz)
            put("series_id", seriesId)
        }
        val bodyBuffer = Bytes.utf8(payload.toString())
        val khronos = (System.currentTimeMillis() / 1000).toInt()
        val ticketBase = System.currentTimeMillis()
        var url = ""
        var ticket = ticketBase
        var branch = -1
        for (n in 0 until 1024) {
            ticket = ticketBase + n
            val query = LinkedHashMap(landingDevice)
            query["device_id"] = identity.deviceId
            query["iid"] = identity.iid
            query["cdid"] = identity.cdid
            query["openudid"] = openudidOf(identity)
            query["ts"] = khronos.toString()
            query["_rticket"] = ticket.toString()
            val qs = query.entries.joinToString("&") { (k, v) -> "${Feed.pyEncode(k)}=${Feed.pyEncode(v)}" }
            url = "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_detail/v1/?$qs"
            branch = PureSign.branchOf(url, bodyBuffer, khronos)
            if (branch == 0) break
        }
        if (branch != 0) throw IllegalStateException("分集签名抖动未命中分支 0")

        val headers = LinkedHashMap(PureSign.sign(url, bodyBuffer, khronos))
        headers["User-Agent"] = Feed.PLAYBACK_UA
        headers["Accept"] = "application/json; charset=utf-8"
        headers["Content-Type"] = "application/json; charset=UTF-8"
        headers["sdk-version"] = "2"
        headers["x-ss-dp"] = "8662"
        headers["x-xs-from-web"] = "0"
        headers["x-tt-dt"] = ""
        headers["x-ss-req-ticket"] = ticket.toString()
        headers["x-reading-request"] = "$ticket-${10_000_000 + Bytes.randomIntBound(90_000_000)}"
        headers["x-tt-request-tag"] = "t=0;n=0"

        val response = HttpClient.execute(HttpRequest(url, "POST", headers, bodyBuffer), timeoutMs = 20000)
        val text = response.text()
        android.util.Log.i(
            LOG_TAG,
            "分集接口响应 seriesId=$seriesId status=${response.status} bodyLen=${response.body.size} textLen=${text.length} " +
                "type=${response.header("Content-Type")} logid=${response.header("x-tt-logid")}",
        )
        if (response.status !in 200..299) throw IllegalStateException("接口 HTTP ${response.status}")
        if (text.isBlank()) throw IllegalStateException("分集接口返回空响应（HTTP ${response.status}）")
        val json = JSONObject(text)
        val code = json.optInt("code", json.optInt("Code", 0))
        if (code != 0) throw IllegalStateException("分集接口错误 code $code ${json.optString("message", "")}".trim())
        json
    }

    /**
     * 搜索：签名 GET /reading/bookapi/search/tab/v（host sinfonlinea）。
     * 响应结构是 search_tabs[] → tab_type==11(综合) → data[](cell) → video_data[]。
     * 空 data 表示这个词确实没搜到，不重试；网络/协议异常才换身份重试。
     */
    suspend fun search(keyword: String, identity: Identity, page: Int = 1): List<SearchResult> {
        val query = keyword.trim()
        if (query.isEmpty()) return emptyList()
        val cacheKey = "$query:$page"
        searchCache[cacheKey]?.takeIf { System.currentTimeMillis() - it.at < SEARCH_CACHE_TTL_MS }?.let { return it.results }

        var current = identity
        var lastError: Exception? = null
        for (attempt in 0 until 3) {
            try {
                val json = signedSearchGet(query, page, current)
                val results = parseSearchResponse(json)
                searchCache[cacheKey] = SearchCache(System.currentTimeMillis(), results)
                return results
            } catch (e: Exception) {
                lastError = e
                android.util.Log.w(LOG_TAG, "搜索失败（第${attempt + 1}次）：${e.message}")
                try {
                    val next = com.zhongshen.hongguotv.AppState.rotateIdentity()
                    if (next.deviceId != current.deviceId) current = next
                } catch (_: Exception) {
                }
                delay(300)
            }
        }
        throw lastError ?: IllegalStateException("搜索失败")
    }

    private fun openudidOf(identity: Identity): String {
        val hex = identity.cdid.replace("-", "").lowercase()
        val source = if (hex.length >= 16) hex else Bytes.toHex(Bytes.md5(Bytes.utf8(identity.deviceId))).lowercase()
        return source.take(16)
    }

    /** GET 搜索：参数顺序与 App 一致，六头签名 branch 抖动到 0。 */
    private suspend fun signedSearchGet(query: String, page: Int, identity: Identity): JSONObject = withContext(Dispatchers.IO) {
        val khronos = (System.currentTimeMillis() / 1000).toInt()
        val ticketBase = System.currentTimeMillis()
        var url = ""
        var ticket = ticketBase
        var branch = -1
        for (n in 0 until 1024) {
            ticket = ticketBase + n
            val q = LinkedHashMap<String, String>()
            q["ac"] = "wifi"; q["channel"] = "update_64"; q["aid"] = "8662"; q["app_name"] = "novelread"
            q["version_code"] = "74332"; q["version_name"] = "7.4.3.32"; q["device_platform"] = "android"
            q["os"] = "android"; q["ssmix"] = "a"; q["device_type"] = "25053RT47C"; q["device_brand"] = "Redmi"
            q["language"] = "zh"; q["os_api"] = "36"; q["os_version"] = "16"; q["manifest_version_code"] = "74332"
            q["resolution"] = "1280*2772"; q["dpi"] = "520"; q["update_version_code"] = "74332"
            q["host_abi"] = "arm64-v8a"; q["dragon_device_type"] = "phone"; q["pv_player"] = "74332"
            q["compliance_status"] = "0"; q["need_personal_recommend"] = "1"; q["player_so_load"] = "1"
            q["is_android_pad_screen"] = "0"
            q["device_id"] = identity.deviceId; q["iid"] = identity.iid; q["cdid"] = identity.cdid
            q["openudid"] = openudidOf(identity)
            q["query"] = query; q["tab_type"] = "11"; q["count"] = "20"; q["offset"] = ((page - 1) * 20).toString()
            q["use_correct"] = "true"; q["bookshelf_search_plan"] = "4"; q["search_source"] = "1"; q["tab_name"] = "feed"
            q["bookstore_tab"] = "16"; q["user_is_login"] = "0"; q["ts"] = khronos.toString(); q["_rticket"] = ticket.toString()
            val qs = q.entries.joinToString("&") { (k, v) -> "${Feed.pyEncode(k)}=${Feed.pyEncode(v)}" }
            url = "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v?$qs"
            branch = PureSign.branchOf(url, null, khronos)
            if (branch == 0) break
        }
        if (branch != 0) throw IllegalStateException("搜索签名抖动未命中分支 0")

        val headers = LinkedHashMap(PureSign.sign(url, null, khronos))
        headers["User-Agent"] = Feed.PLAYBACK_UA
        headers["Accept"] = "application/json; charset=utf-8"
        headers["sdk-version"] = "2"
        headers["x-ss-dp"] = "8662"
        headers["x-xs-from-web"] = "0"
        headers["x-tt-dt"] = ""
        headers["x-ss-req-ticket"] = ticket.toString()
        headers["x-reading-request"] = "$ticket-${10_000_000 + Bytes.randomIntBound(90_000_000)}"
        headers["x-tt-request-tag"] = "t=0;n=0"

        val response = HttpClient.execute(HttpRequest(url, "GET", headers, null), timeoutMs = 20000)
        val text = response.text()
        android.util.Log.i(
            LOG_TAG,
            "搜索GET响应 query=$query status=${response.status} bodyLen=${response.body.size} textLen=${text.length} " +
                "type=${response.header("Content-Type")} logid=${response.header("x-tt-logid")}",
        )
        if (response.status !in 200..299) throw IllegalStateException("搜索接口 HTTP ${response.status}")
        if (text.isBlank()) throw IllegalStateException("搜索接口返回空响应（HTTP ${response.status}）")
        val json = JSONObject(text)
        val code = json.optInt("code", json.optInt("Code", 0))
        if (code != 0) throw IllegalStateException("搜索接口错误 code $code ${json.optString("message", "")}".trim())
        json
    }

    /** 解析 search_tabs → 综合 tab(tab_type=11) → data[] → video_data[]。 */
    private fun parseSearchResponse(json: JSONObject): List<SearchResult> {
        val tabs = json.optJSONArray("search_tabs") ?: return emptyList()
        var tab: JSONObject? = null
        for (i in 0 until tabs.length()) {
            val t = tabs.optJSONObject(i) ?: continue
            if (t.optInt("tab_type", 0) == 11) { tab = t; break }
        }
        if (tab == null) {
            for (i in 0 until tabs.length()) {
                val t = tabs.optJSONObject(i) ?: continue
                val len = t.optJSONArray("data")?.length() ?: 0
                if (len > 0) { tab = t; break }
            }
        }
        val cells = tab?.optJSONArray("data") ?: return emptyList()
        val out = LinkedHashMap<String, SearchResult>()
        for (i in 0 until cells.length()) {
            val cell = cells.optJSONObject(i) ?: continue
            // 综合 tab 里混有多种卡片：369 才是短剧条目；532 等是小说/推广/UGC 视频，
            // 它们的 title 常是一段文案或人名，混进来就会“搜出一堆不是短剧的东西”。
            if (cell.optInt("show_type", 0) != 369) continue
            val videos = cell.optJSONArray("video_data") ?: continue
            for (j in 0 until videos.length()) {
                val v = videos.optJSONObject(j) ?: continue
                val normalized = normalizeSearchVideo(v, cell.optString("book_id", "")) ?: continue
                if (!out.containsKey(normalized.seriesId)) out[normalized.seriesId] = normalized
            }
        }
        return out.values.toList()
    }

    private fun normalizeSearchVideo(v: JSONObject, fallbackSeriesId: String): SearchResult? {
        val seriesId = v.optString("series_id", "").ifEmpty { fallbackSeriesId }.filter { it.isDigit() }
        if (seriesId.isEmpty()) return null
        val rawBook = v.optString("raw_book_name", "").trim()
        // 真剧条目都有 raw_book_name；只有一段 caption 的混排视频没有，直接不要
        if (rawBook.isEmpty()) return null
        val title = rawBook.ifEmpty { v.optString("title", "") }.replace(Regex("<[^>]+>"), "").trim()
        if (title.isEmpty()) return null
        val cover = normalizeCoverUrl(v.optString("cover", ""))
        val heat = v.optString("rec_text", "").ifEmpty { v.optJSONObject("hot_score_data")?.optString("text", "").orEmpty() }
        return SearchResult(
            seriesId = seriesId,
            title = title,
            cover = cover,
            episodeCount = v.optInt("episode_cnt", 0),
            description = v.optString("description", "").ifEmpty { v.optString("series_intro", "") },
            heat = heat,
        )
    }

    /** 搜索结果封面是签名 HEIC 地址；换到公开 CDN 的 webp 模板（同 PC sdk.js normalizeCoverUrl）。 */
    private fun normalizeCoverUrl(value: String): String {
        val text = value.trim()
        if (text.isEmpty()) return ""
        return try {
            val uri = java.net.URI(text)
            val host = uri.host?.lowercase().orEmpty()
            if (!Regex("(^|\\.)(fqnovelpic\\.com|byteimg\\.com)$").containsMatchIn(host)) return text
            val path = uri.rawPath.orEmpty()
            val base = path.substringBefore("~")
            if (base.isEmpty()) return text
            "https://p3-novel.byteimg.com$base~tplv-shrink:400:0.webp"
        } catch (_: Exception) {
            text
        }
    }

    // ==================== 网页兜底 ====================

    /** 从 HTML 里抠出 _ROUTER_DATA 的 JSON（大括号配对扫描）。 */
    fun readRouterData(html: String): JSONObject {
        val match = Regex("""_ROUTER_DATA\s*=\s*(\{)""").find(html) ?: throw IllegalStateException("页面未返回目录数据")
        // 取捕获组（'{' 本身）的位置；原先用 match.range.first 会把 "_ROUTER_DATA = " 也喂给 JSONObject
        val start = match.groups[1]!!.range.first
        var depth = 0
        var quoted = false
        var escaped = false
        var i = start
        while (i < html.length) {
            val ch = html[i]
            if (quoted) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> quoted = false
                }
            } else when (ch) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return JSONObject(html.substring(start, i + 1)) }
            }
            i++
        }
        throw IllegalStateException("目录数据不完整")
    }

    /** 官网详情页元数据（标题/封面/简介/标签）。失败返回 null，不阻塞主流程。 */
    private suspend fun fetchWebMeta(id: String): JSONObject? = try {
        val html = getText("$SITE/detail?series_id=${java.net.URLEncoder.encode(id, "UTF-8")}")
        val router = readRouterData(html)
        val loaderData = router.optJSONObject("loaderData") ?: JSONObject()
        var detail: JSONObject? = null
        for (key in loaderData.keys()) {
            val value = loaderData.optJSONObject(key)
            val candidate = value?.optJSONObject("seriesDetail")
            if (candidate != null) { detail = candidate; break }
        }
        detail
    } catch (e: Exception) {
        android.util.Log.w(LOG_TAG, "网页详情元数据失败：${e.message}")
        null
    }

    private suspend fun fetchDetailFromWeb(id: String): SeriesDetail {
        val detail = fetchWebMeta(id) ?: throw IllegalStateException("详情数据缺失")
        if (detail.optString("series_id") != id) throw IllegalStateException("详情数据与请求不一致")
        val vidList = detail.optJSONArray("vid_list") ?: JSONArray()
        val vids = (0 until vidList.length()).map { vidList.optString(it) }.filter { it.isNotEmpty() }
        if (vids.isEmpty()) throw IllegalStateException("分集列表为空")
        val tags = mutableListOf<String>()
        detail.optJSONArray("category_list")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.optString("name", "")?.takeIf { it.isNotEmpty() }?.let { tags.add(it) }
        }
        return SeriesDetail(
            seriesId = id,
            title = detail.optString("series_name", "未命名短剧").ifEmpty { "未命名短剧" },
            cover = detail.optString("series_cover", ""),
            description = detail.optString("series_intro", ""),
            tags = tags,
            total = detail.optInt("episode_cnt", vids.size).takeIf { it > 0 } ?: vids.size,
            episodes = vids.mapIndexed { index, vid -> Episode(vid, index + 1, "第${index + 1}集") },
        )
    }

    /**
     * 剧集详情：分集走原生接口（全量），元数据走网页。两条路都失败才抛异常。
     */
    suspend fun fetchSeriesDetail(seriesId: String, identity: Identity): SeriesDetail {
        val id = seriesId
        if (!Regex("^[0-9]{6,30}$").matches(id)) throw IllegalStateException("剧集 ID 无效")

        var episodes: List<Episode>? = null
        var episodesError: Exception? = null
        try {
            episodes = fetchEpisodesViaApp(id, identity)
        } catch (e: Exception) {
            episodesError = e
            android.util.Log.w(LOG_TAG, "App 分集接口失败，退回网页：${e.message}")
        }

        val meta = fetchWebMeta(id)
        val webTitle = meta?.optString("series_name", "").orEmpty()
        val webCover = meta?.optString("series_cover", "").orEmpty()
        val webIntro = meta?.optString("series_intro", "").orEmpty()
        val webTags = mutableListOf<String>()
        meta?.optJSONArray("category_list")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.optString("name", "")?.takeIf { it.isNotEmpty() }?.let { webTags.add(it) }
        }

        if (episodes == null) {
            // 原生接口也失败：整条退回网页详情（限免剧网页只有公开的前几集）
            return fetchDetailFromWeb(id)
        }

        val episodeCnt = meta?.optInt("episode_cnt", 0)?.takeIf { it > 0 } ?: episodes.size
        return SeriesDetail(
            seriesId = id,
            title = webTitle.ifEmpty { "未命名短剧" },
            cover = webCover,
            description = webIntro,
            tags = webTags,
            total = episodeCnt,
            episodes = episodes,
        )
    }
}