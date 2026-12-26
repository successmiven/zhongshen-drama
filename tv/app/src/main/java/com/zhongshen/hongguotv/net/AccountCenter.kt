package com.zhongshen.hongguotv.net

import com.zhongshen.hongguotv.core.Identity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 已登录账号资料：仅用于首页展示；uid 只用于读取本人资料/收藏，不替代 Cookie 会话。 */
data class AccountProfile(val uid: String, val name: String, val avatarUrl: String)

/** 首页个人区块的统一卡片模型。badge 显示在封面右上角，subtitle 预留给列表的状态说明。 */
data class AccountSeries(
    val seriesId: String,
    val title: String,
    val cover: String,
    val badge: String = "",
    val subtitle: String = "",
)

data class AccountCollection(val items: List<AccountSeries>, val total: Int)

/**
 * 首页“个人记录”资料读取：
 * - 资料：GET /reading/user/info/v1/，缺少昵称/头像时用同一账号 UID 调 /reading/user/profile/get/v；
 * - 收藏：书架接口取 series_id，再批量 preload 详情补全标题/封面；
 * - 点赞：/reading/ugc/action/mget/v 的 action_type=3，按剧聚合当前登录账号真实点过赞的集；
 * - 预约：/reading/user/subscribe/list/v1/ 的 tab_type=13，分别读待上线与已上线。
 *
 * 所有请求复用登录 Cookie 与现有六头签名（CloudSync.callRaw）。只读，不修改账号记录。
 * 日志仅输出数量/字段是否齐全，绝不打印昵称、头像地址、Cookie 或剧库明细。
 */
object AccountCenter {
    private const val TAG = "HgTV"
    private val ID_RE = Regex("^[0-9]{6,30}$")
    private val PLACEHOLDER_NAME_RE = Regex("^用户[0-9]{5,}$")

    private fun textOf(o: JSONObject?, key: String): String {
        if (o == null || !o.has(key) || o.isNull(key)) return ""
        return try { o.opt(key)?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
    }

    private fun firstText(o: JSONObject?, vararg keys: String): String {
        for (k in keys) textOf(o, k).takeIf { it.isNotEmpty() }?.let { return it }
        return ""
    }

    private fun boolOf(o: JSONObject?, key: String, fallback: Boolean = false): Boolean {
        if (o == null || !o.has(key) || o.isNull(key)) return fallback
        return when (val v = o.opt(key)) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v.equals("true", true) || v == "1"
            else -> fallback
        }
    }

    private fun validId(value: String?): Boolean = value != null && ID_RE.matches(value) && value.any { it != '0' }

    private fun cleanName(raw: String): String {
        val name = raw.filter { !it.isISOControl() }.trim()
        return if (name.length > 128) "" else name
    }

    private fun cleanAvatar(raw: String): String {
        val value = raw.trim()
        if (value.length > 4096 || value.any { it == ' ' || it == '\\' || it == '\n' || it == '\r' || it == '\t' }) return ""
        return if (value.startsWith("https://") || value.startsWith("http://")) value else ""
    }

    private fun placeholderName(name: String): Boolean =
        name.isEmpty() || name == "红果用户" || name.endsWith("的账号") || PLACEHOLDER_NAME_RE.matches(name)

    /**
     * 兼容 /user/info 与 /user/profile/get 的多层资料结构；若载荷带显式 user_id 且与当前 UID 不符，则丢弃该候选。
     * 原版 App 的昵称/头像字段名并不完全一致，因此按已核对字段依次取值并保留更完整的真实昵称。
     */
    private fun extractProfile(data: JSONObject, expectedUid: String): AccountProfile {
        val ugc = data.optJSONObject("ugc_user")
        val user = data.optJSONObject("user_info")
        val ugcBase = ugc?.optJSONObject("base_info")
        val userBase = user?.optJSONObject("base_info")
        val profile = data.optJSONObject("profile")
        val author = data.optJSONObject("author_info")
        val candidates = listOf(ugcBase, userBase, user, profile, author, data).filterNotNull()
        val uidHolders = listOfNotNull(ugc, ugcBase, user, userBase, profile, author, data)

        var uid = expectedUid
        if (uid.isEmpty()) {
            for (holder in uidHolders) {
                val id = firstText(holder, "user_id_str", "user_id")
                if (ID_RE.matches(id) && id.any { it != '0' }) { uid = id; break }
            }
        }
        var name = ""
        var avatar = ""
        for (candidate in candidates) {
            val explicitId = firstText(candidate, "user_id_str", "user_id")
            if (uid.isNotEmpty() && explicitId.isNotEmpty() && explicitId != uid) continue
            for (key in listOf("user_name", "screen_name", "name", "nickname")) {
                val incoming = cleanName(textOf(candidate, key))
                if (incoming.isNotEmpty() && (name.isEmpty() || (placeholderName(name) && !placeholderName(incoming)))) name = incoming
            }
            if (avatar.isEmpty()) {
                for (key in listOf("user_avatar", "expand_user_avatar", "avatar_url", "expand_avatar_url", "avatar")) {
                    val incoming = cleanAvatar(textOf(candidate, key))
                    if (incoming.isNotEmpty()) { avatar = incoming; break }
                }
            }
        }
        return AccountProfile(uid, name, avatar)
    }

    private fun mergeProfile(current: AccountProfile, incoming: AccountProfile): AccountProfile {
        val uid = current.uid.ifEmpty { incoming.uid }
        var name = current.name
        if (incoming.name.isNotEmpty() && (name.isEmpty() || (placeholderName(name) && !placeholderName(incoming.name)))) name = incoming.name
        val avatar = current.avatarUrl.ifEmpty { incoming.avatarUrl }
        return AccountProfile(uid, name, avatar)
    }

    /**
     * 先读 App 资料；若缺少 UID/真实昵称/头像，再逐级用网页账号资料、/profile/get 补齐。
     * 单个资料接口失败不清空已有登录态，也不影响其它个人区块。
     */
    suspend fun fetchProfile(identity: Identity, cookie: String): AccountProfile? = withContext(Dispatchers.IO) {
        var result = AccountProfile("", "", "")
        try {
            val root = CloudSync.callRaw("/reading/user/info/v1/", "GET", identity, cookie)
            val data = root.optJSONObject("data") ?: JSONObject()
            val parsed = extractProfile(data, "")
            result = mergeProfile(result, parsed)
            android.util.Log.i(TAG, "账号资料 info 返回 uid=${parsed.uid.isNotEmpty()} name=${parsed.name.isNotEmpty()} placeholder=${parsed.name.isNotEmpty() && placeholderName(parsed.name)} avatar=${parsed.avatarUrl.isNotEmpty()}")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "账号资料 info 读取失败：${e.javaClass.simpleName}")
        }

        // 网页账号基础资料：老版本只存了 Cookie 没有存 UID；同时它可能直接带昵称/头像作为兜底。
        if (result.uid.isEmpty() || result.name.isEmpty() || placeholderName(result.name) || result.avatarUrl.isEmpty()) {
            val web = QrLogin.fetchWebAccount(cookie)
            if (web != null) {
                result = mergeProfile(result, AccountProfile(web.userId.let { if (ID_RE.matches(it)) it else "" }, cleanName(web.name), cleanAvatar(web.avatar)))
                android.util.Log.i(TAG, "账号资料 网页兜底 uid=${result.uid.isNotEmpty()} name=${result.name.isNotEmpty()} avatar=${result.avatarUrl.isNotEmpty()}")
            }
        }

        if (result.uid.isNotEmpty() && (result.name.isEmpty() || placeholderName(result.name) || result.avatarUrl.isEmpty())) {
            try {
                val root = CloudSync.callRaw(
                    "/reading/user/profile/get/v", "GET", identity, cookie,
                    extraParams = linkedMapOf("target_user_id" to result.uid, "user_id" to result.uid),
                )
                val data = root.optJSONObject("data") ?: JSONObject()
                val extra = extractProfile(data, result.uid)
                result = mergeProfile(result, extra)
                android.util.Log.i(TAG, "账号资料 profile/get 返回 name=${extra.name.isNotEmpty()} avatar=${extra.avatarUrl.isNotEmpty()}")
            } catch (e: Exception) {
                android.util.Log.w(TAG, "账号资料 profile/get 读取失败：${e.javaClass.simpleName}")
            }
        }

        if (result.uid.isEmpty() && result.name.isEmpty() && result.avatarUrl.isEmpty()) return@withContext null
        android.util.Log.i(TAG, "账号资料已更新 nameLen=${result.name.length} placeholder=${result.name.isNotEmpty() && placeholderName(result.name)} avatar=${result.avatarUrl.isNotEmpty()} uidAvailable=${result.uid.isNotEmpty()}")
        result
    }

    // ==================== 收藏 ====================

    private data class ShelfRow(val seriesId: String, val collectTime: Long)

    private fun parseShelfRows(data: JSONObject): List<ShelfRow> {
        val rows = data.optJSONArray("video_shelf_info") ?: return emptyList()
        val out = ArrayList<ShelfRow>(rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (boolOf(row, "is_delete") || boolOf(row, "is_deleted") || boolOf(row, "deleted")) continue
            val id = firstText(row, "series_id_str", "series_id", "seriesId", "book_id_str", "book_id")
            if (!validId(id)) continue
            out.add(ShelfRow(id, row.optLong("collect_time", 0L)))
        }
        return out
    }

    private suspend fun loadShelfRows(identity: Identity, cookie: String, uid: String): Pair<List<ShelfRow>, String> {
        var lastError: Exception? = null
        val params = if (uid.isNotEmpty()) linkedMapOf("target_user_id" to uid) else linkedMapOf<String, String>()
        // 新版优先 list/v1，空书架时官方可能返回 data:null；旧版 /list/v 仍在服务。两者数据形状兼容。
        for (path in listOf("/reading/bookapi/bookshelf/video/list/v1/", "/reading/bookapi/bookshelf/video/list/v")) {
            try {
                val root = CloudSync.callRaw(path, "GET", identity, cookie, extraParams = params)
                val data = root.optJSONObject("data")
                if (data == null || !data.has("video_shelf_info")) {
                    android.util.Log.i(TAG, "收藏 $path 暂未给出列表，尝试兼容路径")
                    continue
                }
                val rows = parseShelfRows(data)
                return Pair(rows, path)
            } catch (e: Exception) {
                lastError = e
                android.util.Log.w(TAG, "收藏 $path 读取失败：${e.javaClass.simpleName}")
            }
        }
        throw lastError ?: IllegalStateException("收藏列表暂无数据")
    }

    private fun parseBatchMetadata(payload: JSONObject, ids: List<String>): Map<String, AccountSeries> {
        var container = payload.optJSONObject("data")
            ?: payload.optJSONObject("passportData")
            ?: payload.optJSONObject("passport_data")
            ?: payload
        container.optJSONObject("data")?.let { container = it }
        val out = HashMap<String, AccountSeries>()
        for (id in ids) {
            var wrapper = container.optJSONObject(id)
            if (wrapper == null) {
                val rows = container.optJSONArray("video_data")
                if (rows != null) {
                    for (i in 0 until rows.length()) {
                        val r = rows.optJSONObject(i) ?: continue
                        val rid = firstText(r, "series_id_str", "series_id", "id")
                        if (rid == id || firstText(r.optJSONObject("video_data"), "series_id_str", "series_id", "id") == id) {
                            wrapper = r; break
                        }
                    }
                } else {
                    val map = container.optJSONObject("video_data")
                    if (map != null) wrapper = map.optJSONObject(id)
                }
            }
            if (wrapper == null) continue
            val v = wrapper.optJSONObject("video_data") ?: wrapper
            val cardId = firstText(v, "series_id_str", "series_id", "book_id")
            if (validId(cardId) && cardId != id) continue
            val title = firstText(v, "series_title", "series_name", "title").ifEmpty { firstText(wrapper, "series_title", "title") }
            val cover = firstText(v, "series_cover", "cover", "cover_url").ifEmpty { firstText(wrapper, "series_cover", "cover") }
            if (title.isEmpty() && cover.isEmpty()) continue
            out[id] = AccountSeries(id, title.ifEmpty { "剧集信息暂未加载" }, cover, "已收藏")
        }
        return out
    }

    /** 收藏列表本身只有 series_id/收藏时间；每批20部用官方 preload 批量详情补全。 */
    suspend fun fetchFavorites(identity: Identity, cookie: String, uid: String): AccountCollection = withContext(Dispatchers.IO) {
        val loaded = loadShelfRows(identity, cookie, uid)
        val unique = loaded.first.distinctBy { it.seriesId }.sortedByDescending { it.collectTime }
        val ids = unique.map { it.seriesId }
        val wanted = ids.take(MAX_CARD_ITEMS)
        val metadata = HashMap<String, AccountSeries>()
        for (chunk in wanted.chunked(20)) {
            try {
                val payload = JSONObject().apply {
                    put("dr_scene", "preload")
                    put("series_id", chunk.joinToString(","))
                    put("biz_param", JSONObject().apply {
                        put("detail_page_version", 0)
                        put("disable_digg_stat", false)
                        put("disable_video_relate_book", false)
                        put("need_all_video_definition", false)
                        put("need_mp4_align", false)
                        put("source", 7)
                        put("use_os_player", false)
                        put("use_server_dns", false)
                    })
                }
                val root = CloudSync.callRaw("/novel/player/multi_video_detail/preload/v1", "POST", identity, cookie, body = payload)
                val got = parseBatchMetadata(root, chunk)
                metadata.putAll(got)
                android.util.Log.i(TAG, "收藏批量详情 ${got.size}/${chunk.size} 条补齐")
            } catch (e: Exception) {
                // 该批量接口走专用 V5 详情签名，若网关回空体则改用逐部已验证明细接口补资料，收藏身份本身不丢。
                android.util.Log.w(TAG, "收藏批量详情不可用（${e.javaClass.simpleName}），改走逐部详情")
            }
        }
        val missing = wanted.filter { !metadata.containsKey(it) }
        if (missing.isNotEmpty()) {
            var recovered = 0
            for (id in missing.take(8)) {
                try {
                    // 原生 video_detail + 网页元数据，与首页预热/详情进入同一条已验证路线；仅补标题/封面。
                    val d = SeriesApi.fetchSeriesDetail(id, identity)
                    if (d.title.isNotBlank() && d.title != "未命名短剧" || d.cover.isNotBlank()) {
                        metadata[id] = AccountSeries(id, d.title.ifBlank { "剧集信息暂未加载" }, d.cover, "已收藏")
                        recovered++
                    }
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "收藏逐部详情补全失败 ${e.javaClass.simpleName}")
                }
            }
            android.util.Log.i(TAG, "收藏逐部详情补全 $recovered/${missing.size.coerceAtMost(8)}")
        }
        val items = wanted.map { id ->
            metadata[id] ?: AccountSeries(id, "剧集信息暂未加载", "", "已收藏")
        }
        android.util.Log.i(TAG, "收藏列表已读取 path=${loaded.second} rows=${ids.size} shown=${items.size} metadata=${metadata.size}")
        AccountCollection(items, ids.size)
    }

    // ==================== 点赞 ====================

    private data class LikeAgg(
        var title: String,
        var cover: String,
        var episodes: Int,
        var count: Int = 0,
        var latestAt: Long = 0L,
        val vids: MutableSet<String> = HashSet(),
    )

    /** action_type=3 是当前账号真实点赞；旧 type=1 在真机账号返回空，不能使用。按剧聚合，只读。 */
    suspend fun fetchLikes(identity: Identity, cookie: String): AccountCollection = withContext(Dispatchers.IO) {
        val grouped = LinkedHashMap<String, LikeAgg>()
        var offset = 0
        var page = 0
        while (page < 50) {
            page++
            val data = CloudSync.call(
                "/reading/ugc/action/mget/v", "GET", identity, cookie,
                extraParams = linkedMapOf(
                    "object_type_list" to "6,15,10", "action_type" to "3",
                    "offset" to offset.toString(), "count" to "100",
                ),
            )
            if (!data.has("mixed_data_list") || !data.has("has_more")) throw IllegalStateException("点赞列表结构不完整")
            val rows = data.optJSONArray("mixed_data_list") ?: JSONArray()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val v = row.optJSONObject("video_data") ?: continue // 其它 object_type 不是剧集
                val detail = v.optJSONObject("video_detail") ?: JSONObject()
                val id = firstText(v, "series_id_str", "series_id").ifEmpty { firstText(detail, "series_id_str", "series_id") }
                if (!validId(id)) continue
                val vid = firstText(v, "vid", "video_id")
                if (!validId(vid)) continue
                val title = firstText(detail, "series_title", "series_name", "title").ifEmpty { firstText(v, "series_title", "title", "video_title") }
                val cover = firstText(detail, "series_cover", "cover", "cover_url").ifEmpty { firstText(v, "cover", "cover_url", "series_cover") }
                var agg = grouped[id]
                if (agg == null) {
                    agg = LikeAgg(title, cover, v.optInt("episode_cnt", 0).takeIf { it > 0 } ?: detail.optInt("episode_cnt", 0))
                    grouped[id] = agg
                }
                if (agg.title.isEmpty()) agg.title = title
                if (agg.cover.isEmpty()) agg.cover = cover
                if (agg.episodes <= 0) agg.episodes = v.optInt("episode_cnt", 0).takeIf { it > 0 } ?: detail.optInt("episode_cnt", 0)
                if (agg.vids.add(vid)) agg.count++
                agg.latestAt = maxOf(agg.latestAt, v.optLong("user_digg_timestamp_ms", 0L))
            }
            if (!boolOf(data, "has_more")) break
            if (rows.length() == 0) throw IllegalStateException("点赞分页未完整读取")
            val next = data.optLong("next_offset", 0L).toInt()
            offset = if (next > offset) next else offset + rows.length().coerceAtLeast(100)
        }
        val out = grouped.mapNotNull { (id, a) ->
            if (a.title.isEmpty() && a.cover.isEmpty()) null
            else AccountSeries(
                seriesId = id,
                title = a.title.ifEmpty { "剧集信息暂未加载" },
                cover = a.cover,
                badge = if (a.count > 1) "已赞${a.count}集" else "已赞",
            )
        }.sortedByDescending { grouped[it.seriesId]?.latestAt ?: 0L }
        android.util.Log.i(TAG, "点赞列表已读取 distinctDramas=${out.size} pages=$page")
        AccountCollection(out, out.size)
    }

    // ==================== 预约 ====================

    private fun parseReservation(row: JSONObject, onlineMode: Boolean): AccountSeries? {
        val sub = row.optJSONObject("subscribe_data") ?: JSONObject()
        val itemId = firstText(row, "item_id", "item_id_str")
        var seriesId = firstText(sub, "series_id_str", "series_id", "seriesId", "id").ifEmpty { firstText(row, "series_id_str", "series_id") }
        if (!validId(seriesId)) seriesId = itemId
        val title = firstText(sub, "series_title", "series_name", "title", "name").ifEmpty { firstText(row, "name", "title") }
        if (title.isEmpty()) return null
        val cover = firstText(sub, "series_cover", "cover", "cover_url", "horiz_cover").ifEmpty { firstText(row, "cover", "cover_url") }
        val isOnline = if (row.has("is_online") && !row.isNull("is_online")) boolOf(row, "is_online", onlineMode) else onlineMode
        val badge = if (isOnline) "已上线" else "待上线"
        val publish = firstText(row, "sub_info", "expected_rec_text")
        return AccountSeries(if (validId(seriesId)) seriesId else itemId, title, cover, badge, publish)
    }

    /**
     * 预约账户列表使用 tab_type=13；待上线(is_online=false)优先，已上线随后，均按官方游标读取。
     * 同一剧只留一条，badge 标明线上状态。
     */
    suspend fun fetchReservations(identity: Identity, cookie: String): AccountCollection = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, AccountSeries>()
        var pages = 0
        for (online in listOf(false, true)) {
            var offset = 0
            var session = ""
            while (pages < 30) {
                pages++
                val params = linkedMapOf(
                    "tab_type" to "13", "subscribe_order_type" to "0", "swipe_type" to "0",
                    "need_calendar_schema" to "false", "limit" to "20",
                    "offset" to offset.toString(), "subscribe_offset" to "0",
                    "is_online" to if (online) "true" else "false",
                )
                if (session.isNotEmpty()) params["session_id"] = session
                val data = CloudSync.call("/reading/user/subscribe/list/v1/", "GET", identity, cookie, extraParams = params)
                if (!data.has("subscribe_items")) throw IllegalStateException("预约列表结构不完整")
                val rows = data.optJSONArray("subscribe_items") ?: JSONArray()
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val card = parseReservation(row, online) ?: continue
                    val key = firstText(row, "item_id", "item_id_str").ifEmpty { card.seriesId + ":" + card.badge }
                    if (!out.containsKey(key)) out[key] = card
                }
                if (!boolOf(data, "has_more") || rows.length() == 0) break
                val next = data.optLong("next_offset", 0L).toInt()
                offset = if (next > offset) next else offset + rows.length().coerceAtLeast(20)
                session = firstText(data, "session_id").ifEmpty { session }
            }
        }
        val items = out.values.toList()
        android.util.Log.i(TAG, "预约列表已读取 items=${items.size} pages=$pages")
        AccountCollection(items, items.size)
    }

    /** 首页每行最多取多少张卡（接口仍返回完整总数）；20 张足够遥控横向浏览且避免首屏过多网络请求。 */
    const val MAX_CARD_ITEMS = 20
}
