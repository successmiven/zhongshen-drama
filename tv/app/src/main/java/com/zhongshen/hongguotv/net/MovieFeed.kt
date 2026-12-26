package com.zhongshen.hongguotv.net

import com.zhongshen.hongguotv.core.Bytes
import com.zhongshen.hongguotv.core.Identity
import com.zhongshen.hongguotv.core.PureSign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 分类里的「电影」来自官方书城频道（与真人短剧/漫剧的 distribution landpage 不同）：
 *   GET /reading/bookapi/bookmall/tab/v          tab_type=14, bottom_tab_type=0
 *   GET /reading/bookapi/bookmall/cell/change/v 官方 tab 返回的无限流容器继续页
 * 两者都是已登录或匿名的公开目录，使用六头签名；会员私有资料不在此处。
 * 只取当前页（官方一次给约 25 部电影）供首页电影分类横向展示。
 */
object MovieFeed {
    private const val HOST = "api5-normal-sinfonlinea.fqnovel.com"
    private const val TAB_PATH = "/reading/bookapi/bookmall/tab/v"
    private const val CHANGE_PATH = "/reading/bookapi/bookmall/cell/change/v"
    private const val TAG = "HgTV"
    private const val FILM_TAB = 14
    private const val FILM_BOTTOM = "0"

    private fun openudidOf(identity: Identity): String {
        val hex = identity.cdid.replace("-", "").lowercase()
        return if (hex.length >= 16) hex.take(16) else Bytes.toHex(Bytes.md5(Bytes.utf8(identity.deviceId))).lowercase().take(16)
    }

    /** 按现有搜索 GET 已验证的设备参数顺序，追加官方书城业务字段；_rticket 抖动到签名分支 0。 */
    private suspend fun signedGet(path: String, business: LinkedHashMap<String, String>, identity: Identity): JSONObject =
        withContext(Dispatchers.IO) {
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
                for ((k, v) in business) q[k] = v
                q["ts"] = khronos.toString(); q["_rticket"] = ticket.toString()
                val qs = q.entries.joinToString("&") { (k, v) -> "${Feed.pyEncode(k)}=${Feed.pyEncode(v)}" }
                url = "https://$HOST$path?$qs"
                branch = PureSign.branchOf(url, null, khronos)
                if (branch == 0) break
            }
            if (branch != 0) throw IllegalStateException("电影分类签名抖动未命中分支 0")
            val headers = LinkedHashMap(PureSign.sign(url, null, khronos))
            headers["User-Agent"] = Feed.PLAYBACK_UA
            headers["Accept"] = "application/json; charset=utf-8"
            headers["sdk-version"] = "2"
            headers["x-ss-dp"] = "8662"
            headers["x-xs-from-web"] = "0"
            headers["x-tt-dt"] = ""
            headers["x-ss-req-ticket"] = ticket.toString()
            headers["x-reading-request"] = "$ticket-${100_000_000 + Bytes.randomIntBound(90_000_000)}"
            headers["x-tt-request-tag"] = "t=0;n=0"

            val response = HttpClient.execute(HttpRequest(url, "GET", headers, null), timeoutMs = 20_000)
            val text = response.text()
            if (response.status !in 200..299) throw IllegalStateException("电影分类接口 HTTP ${response.status}")
            if (text.isBlank()) throw IllegalStateException("电影分类接口返回空响应")
            val json = JSONObject(text)
            val code = json.optInt("code", json.optInt("Code", 0))
            if (code != 0) throw IllegalStateException("电影分类接口错误 code=$code ${json.optString("message", "")}".trim())
            android.util.Log.i(TAG, "电影分类 GET $path status=${response.status} bodyLen=${response.body.size} textLen=${text.length}")
            json
        }

    private fun firstText(o: JSONObject?, vararg keys: String): String {
        if (o == null) return ""
        for (k in keys) {
            if (o.has(k) && !o.isNull(k)) o.opt(k)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return ""
    }

    private fun validId(id: String): Boolean = Regex("^[0-9]{6,30}$").matches(id) && id.any { it != '0' }

    private fun appendCell(cell: JSONObject, out: LinkedHashMap<String, FeedItem>) {
        val videos = cell.optJSONArray("video_data")
        if (videos != null) for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            // 有些频道把卡片数据再包一层 video_detail；电影的推荐容器则直接是扁平字段。
            val detail = v.optJSONObject("video_detail") ?: v
            val id = firstText(detail, "series_id_str", "series_id", "seriesId", "book_id").ifEmpty { firstText(v, "series_id_str", "series_id") }
            if (!validId(id) || out.containsKey(id)) continue
            val title = firstText(detail, "title", "series_title", "series_name").ifEmpty { firstText(v, "title", "series_title") }
            if (title.isEmpty()) continue
            val cover = firstText(detail, "cover", "cover_url", "series_cover", "horiz_cover").ifEmpty { firstText(v, "cover", "cover_url") }
            val vid = firstText(detail, "vid", "video_id").ifEmpty { firstText(v, "vid", "video_id") }
            val rawDuration = detail.optLong("duration", v.optLong("duration", 0L))
            // 电影频道的 duration 已经是秒（例如 6719 = 112 分钟）；普通短剧推荐流才是毫秒。
            val seconds = if (rawDuration > 20_000L) (rawDuration / 1000L).toInt() else rawDuration.toInt()
            val count = detail.optInt("episode_cnt", v.optInt("episode_cnt", 1)).let { if (it <= 0) 1 else it }
            out[id] = FeedItem(
                seriesId = id,
                vid = vid,
                title = title,
                cover = cover,
                duration = seconds,
                episodes = count,
                plays = detail.optLong("play_cnt", v.optLong("play_cnt", 0L)),
                tags = emptyList(),
            )
        }
        val nested = cell.optJSONArray("cell_data")
        if (nested != null) for (i in 0 until nested.length()) nested.optJSONObject(i)?.let { appendCell(it, out) }
    }

    private fun collectCells(array: JSONArray?, out: LinkedHashMap<String, FeedItem>) {
        if (array == null) return
        for (i in 0 until array.length()) array.optJSONObject(i)?.let { appendCell(it, out) }
    }

    private data class Continuation(val cellId: String, val sessionId: String, val showType: Int, val template: Int)

    /** 取电影频道首屏：第一个 tab 响应里已有“精选影视”，其“为你推荐”无限流再由 cell/change 补一页。 */
    suspend fun fetch(identity: Identity): FeedPage {
        val tabBusiness = linkedMapOf(
            "tab_type" to FILM_TAB.toString(), "offset" to "0", "client_req_type" to "3",
            "bottom_tab_type" to FILM_BOTTOM, "bottom_tab_type_list" to "7,0,1,2,3,4",
        )
        val first = signedGet(TAB_PATH, tabBusiness, identity)
        val data = first.optJSONObject("data") ?: throw IllegalStateException("电影分类缺少 data")
        val tabs = data.optJSONArray("tab_item") ?: throw IllegalStateException("电影分类缺少 tab_item")
        var selected: JSONObject? = null
        for (i in 0 until tabs.length()) {
            val t = tabs.optJSONObject(i) ?: continue
            if (t.optInt("tab_type", -1) == FILM_TAB) { selected = t; break }
        }
        val tab = selected ?: throw IllegalStateException("电影分类没有返回电影 tab")
        val out = LinkedHashMap<String, FeedItem>()
        collectCells(tab.optJSONArray("cell_data"), out)

        var cont: Continuation? = null
        val cells = tab.optJSONArray("cell_data")
        if (cells != null) for (i in 0 until cells.length()) {
            val c = cells.optJSONObject(i) ?: continue
            val id = firstText(c, "cell_id_str", "cell_id")
            val show = c.optInt("show_type", 0)
            if (!validId(id) || show == 0) continue
            val hasNested = c.optJSONArray("cell_data")?.length() ?: 0 > 0
            if (hasNested) { cont = Continuation(id, firstText(tab, "session_id"), show, tab.optInt("client_template", 0)); break }
            if (cont == null) cont = Continuation(id, firstText(tab, "session_id"), show, tab.optInt("client_template", 0))
        }
        val handle = cont
        if (handle != null && handle.sessionId.isNotEmpty()) {
            val b = linkedMapOf(
                "cell_id" to handle.cellId, "offset" to "0", "limit" to "20", "change_type" to "0",
                "tab_type" to FILM_TAB.toString(), "show_type" to handle.showType.toString(),
                "client_req_type" to "2", "session_id" to handle.sessionId,
            )
            if (handle.template > 0) b["client_template"] = handle.template.toString()
            try {
                val more = signedGet(CHANGE_PATH, b, identity)
                val d = more.optJSONObject("data") ?: JSONObject()
                d.optJSONObject("cell_view")?.let { appendCell(it, out) }
            } catch (e: Exception) {
                // 首屏已拿到的精选电影仍可展示；续页失败只记数量，不让整个分类变空。
                android.util.Log.w(TAG, "电影推荐续页失败，保留首屏 items=${out.size}：${e.javaClass.simpleName}")
            }
        }
        val items = out.values.toList()
        if (items.isEmpty()) throw IllegalStateException("电影分类返回空列表")
        android.util.Log.i(TAG, "电影分类已读取 items=${items.size} 首部=${items.first().title} 续页句柄=${handle != null}")
        return FeedPage(items = items, nextOffset = 0, hasMore = false, sessionId = "")
    }
}
