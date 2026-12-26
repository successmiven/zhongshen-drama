package com.zhongshen.hongguotv.net

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 业务数据磁盘缓存（图片之外，真正决定“进 App / 进详情页多快”的是接口 JSON）。
 * - 推荐首页第一页：整页缓存，MainActivity 冷启动先同步读盘直接出卡片，再按 TTL 决定是否后台刷新。
 * - 剧集详情：按 seriesId 缓存完整 SeriesDetail（含全量分集），DetailActivity 先出缓存；Main 还会后台预热首屏卡片。
 * 文件都在 cacheDir/content_cache，原子写（.tmp -> rename），损坏自动忽略。
 */
object ContentCache {
    private const val TAG = "HgTV"
    private const val DIR_NAME = "content_cache"
    private const val FEED_PREFIX = "feed_"
    private const val DETAIL_PREFIX = "detail_"

    /** 推荐流缓存新鲜期：期内冷启动直接秒开，不重复请求接口。 */
    const val FEED_TTL_MS = 10 * 60 * 1000L
    /** 详情/全量分集缓存新鲜期：短剧分集基本不变，期内点开零网络。 */
    const val DETAIL_TTL_MS = 6 * 60 * 60 * 1000L

    data class CachedFeed(val page: FeedPage, val savedAt: Long)
    data class CachedDetail(val detail: SeriesDetail, val savedAt: Long)

    private fun dir(context: Context): File = File(context.applicationContext.cacheDir, DIR_NAME).apply { mkdirs() }
    private fun feedFile(context: Context, genre: String) = File(dir(context), "$FEED_PREFIX${genre.replace(Regex("[^A-Za-z0-9_]"), "_")}.json")
    private fun detailFile(context: Context, seriesId: String) = File(dir(context), "$DETAIL_PREFIX$seriesId.json")

    @Synchronized
    private fun readJson(file: File): Pair<JSONObject, Long>? {
        if (!file.isFile || file.length() <= 0) return null
        return try {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            val savedAt = o.optLong("savedAt", 0L)
            if (savedAt <= 0) null else Pair(o, savedAt)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "数据缓存损坏忽略 ${file.name}: ${e.message}")
            null
        }
    }

    private fun writeJson(file: File, o: JSONObject) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(o.toString(), Charsets.UTF_8)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    fun loadFeed(context: Context, genre: String = "short_play"): CachedFeed? {
        val pair = readJson(feedFile(context, genre)) ?: return null
        return try {
            val arr = pair.first.optJSONArray("items") ?: JSONArray()
            val items = ArrayList<FeedItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val tags = ArrayList<String>()
                o.optJSONArray("tags")?.let { t -> for (j in 0 until t.length()) tags.add(t.optString(j)) }
                items.add(
                    FeedItem(
                        seriesId = o.optString("seriesId"),
                        vid = o.optString("vid"),
                        title = o.optString("title"),
                        cover = o.optString("cover"),
                        duration = o.optInt("duration"),
                        episodes = o.optInt("episodes"),
                        plays = o.optLong("plays"),
                        tags = tags,
                    ),
                )
            }
            if (items.isEmpty()) return null
            val page = FeedPage(
                items = items,
                nextOffset = pair.first.optInt("nextOffset", items.size),
                hasMore = pair.first.optBoolean("hasMore", false),
                sessionId = pair.first.optString("sessionId", ""),
            )
            CachedFeed(page, pair.second)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "推荐缓存解析失败：${e.message}")
            null
        }
    }

    fun saveFeed(context: Context, genre: String, page: FeedPage) {
        try {
            val arr = JSONArray()
            for (item in page.items) {
                arr.put(
                    JSONObject().apply {
                        put("seriesId", item.seriesId); put("vid", item.vid); put("title", item.title)
                        put("cover", item.cover); put("duration", item.duration); put("episodes", item.episodes)
                        put("plays", item.plays); put("tags", JSONArray(item.tags))
                    },
                )
            }
            val o = JSONObject().apply {
                put("savedAt", System.currentTimeMillis())
                put("nextOffset", page.nextOffset); put("hasMore", page.hasMore); put("sessionId", page.sessionId)
                put("items", arr)
            }
            writeJson(feedFile(context, genre), o)
            android.util.Log.i(TAG, "推荐流已写入磁盘缓存 items=${page.items.size} bytes=${feedFile(context, genre).length()}")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "推荐流缓存写入失败：${e.message}")
        }
    }

    fun loadDetail(context: Context, seriesId: String): CachedDetail? {
        val pair = readJson(detailFile(context, seriesId)) ?: return null
        return try {
            val o = pair.first
            val tags = ArrayList<String>()
            o.optJSONArray("tags")?.let { t -> for (i in 0 until t.length()) tags.add(t.optString(i)) }
            val eps = ArrayList<Episode>()
            o.optJSONArray("episodes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    eps.add(Episode(e.optString("vid"), e.optInt("index"), e.optString("title"), e.optBoolean("playable", true)))
                }
            }
            if (eps.isEmpty()) return null
            val d = SeriesDetail(
                seriesId = o.optString("seriesId", seriesId),
                title = o.optString("title", "未命名短剧"),
                cover = o.optString("cover", ""),
                description = o.optString("description", ""),
                tags = tags,
                total = o.optInt("total", eps.size),
                episodes = eps,
            )
            CachedDetail(d, pair.second)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "详情缓存解析失败 ${seriesId}: ${e.message}")
            null
        }
    }

    fun saveDetail(context: Context, detail: SeriesDetail) {
        try {
            val eps = JSONArray()
            for (e in detail.episodes) {
                eps.put(JSONObject().apply { put("vid", e.vid); put("index", e.index); put("title", e.title); put("playable", e.playable) })
            }
            val o = JSONObject().apply {
                put("savedAt", System.currentTimeMillis())
                put("seriesId", detail.seriesId); put("title", detail.title); put("cover", detail.cover)
                put("description", detail.description); put("tags", JSONArray(detail.tags)); put("total", detail.total)
                put("episodes", eps)
            }
            writeJson(detailFile(context, detail.seriesId), o)
            android.util.Log.i(TAG, "详情已写入磁盘缓存 seriesId=${detail.seriesId} episodes=${detail.episodes.size} bytes=${detailFile(context, detail.seriesId).length()}")
        } catch (e: Exception) {
            android.util.Log.w(TAG, "详情缓存写入失败 ${detail.seriesId}: ${e.message}")
        }
    }

    fun isDetailFresh(context: Context, seriesId: String): Boolean {
        val c = loadDetail(context, seriesId) ?: return false
        return System.currentTimeMillis() - c.savedAt in 0..DETAIL_TTL_MS
    }
}
