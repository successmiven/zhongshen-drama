package com.zhongshen.hongguotv.data

import android.content.Context
import com.zhongshen.hongguotv.core.Bytes
import com.zhongshen.hongguotv.net.AccountProfile
import com.zhongshen.hongguotv.net.CloudHistory
import org.json.JSONArray
import org.json.JSONObject

/** 本地设置（对应 PC 版 store.settings 中 TV 用得到的项）。 */
data class Settings(
    val autoNext: Boolean = true,
    val danmaku: Boolean = true,
    val danmakuOpacity: Float = 0.85f,
    val danmakuSize: Int = 22,
    val volume: Float = 0.8f,
    val muted: Boolean = false,
)

/** 设备身份（对应 PC 版 store.identity）。 */
data class StoredIdentity(val deviceId: String, val iid: String, val cdid: String, val ttreq: String)

/**
 * 本地存储（对应 PC 版 src/main/store.js）。
 * TV 端用 SharedPreferences + JSON 持久化：身份 / 登录 Cookie / 本地历史 / 收藏。
 */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("hongguotv", Context.MODE_PRIVATE)

    // ---------- 设置 ----------

    var settings: Settings
        get() {
            val json = prefs.getString("settings", null) ?: return Settings()
            return try {
                val o = JSONObject(json)
                Settings(
                    autoNext = o.optBoolean("autoNext", true),
                    danmaku = o.optBoolean("danmaku", true),
                    danmakuOpacity = o.optDouble("danmakuOpacity", 0.85).toFloat(),
                    danmakuSize = o.optInt("danmakuSize", 22),
                    volume = o.optDouble("volume", 0.8).toFloat(),
                    muted = o.optBoolean("muted", false),
                )
            } catch (_: Exception) {
                Settings()
            }
        }
        set(value) {
            val json = JSONObject().apply {
                put("autoNext", value.autoNext)
                put("danmaku", value.danmaku)
                put("danmakuOpacity", value.danmakuOpacity.toDouble())
                put("danmakuSize", value.danmakuSize)
                put("volume", value.volume.toDouble())
                put("muted", value.muted)
            }
            prefs.edit().putString("settings", json.toString()).apply()
        }

    // ---------- 身份 ----------

    var identity: StoredIdentity?
        get() {
            val json = prefs.getString("identity", null) ?: return null
            return try {
                val o = JSONObject(json)
                StoredIdentity(o.optString("deviceId"), o.optString("iid"), o.optString("cdid"), o.optString("ttreq"))
            } catch (_: Exception) {
                null
            }
        }
        set(value) {
            if (value == null) {
                prefs.edit().remove("identity").apply()
            } else {
                val json = JSONObject().apply {
                    put("deviceId", value.deviceId)
                    put("iid", value.iid)
                    put("cdid", value.cdid)
                    put("ttreq", value.ttreq)
                }
                prefs.edit().putString("identity", json.toString()).apply()
            }
        }

    // ---------- 账号（登录 Cookie） ----------

    var accountCookie: String
        get() = prefs.getString("account_cookie", "") ?: ""
        set(value) {
            prefs.edit().putString("account_cookie", value).putLong("account_saved_at", System.currentTimeMillis()).apply()
        }

    var accountSavedAt: Long
        get() = prefs.getLong("account_saved_at", 0)
        set(value) {
            prefs.edit().putLong("account_saved_at", value).apply()
        }

    // ---------- 已登录账号展示资料（仅昵称、头像、UID；不是凭证） ----------

    var accountProfile: AccountProfile?
        get() {
            val json = prefs.getString("account_profile", null) ?: return null
            return try {
                val o = JSONObject(json)
                val name = o.optString("name", "").trim()
                val avatar = o.optString("avatarUrl", "").trim()
                val uid = o.optString("uid", "").trim()
                if (name.isEmpty() && avatar.isEmpty() && uid.isEmpty()) null else AccountProfile(uid, name, avatar)
            } catch (_: Exception) {
                null
            }
        }
        set(value) {
            if (value == null) {
                prefs.edit().remove("account_profile").apply()
            } else {
                val json = JSONObject().apply {
                    put("uid", value.uid); put("name", value.name); put("avatarUrl", value.avatarUrl)
                }
                prefs.edit().putString("account_profile", json.toString()).apply()
            }
        }

    // ---------- 本地历史 ----------

    /** 本地观看记录：bookId -> CloudHistory JSON。登录用户以云端为准，这里做离线兜底与增量上报依据。 */
    fun loadLocalHistory(): Map<String, CloudHistory> {
        val json = prefs.getString("history", null) ?: return emptyMap()
        val out = LinkedHashMap<String, CloudHistory>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val bookId = o.optString("bookId")
                if (bookId.isEmpty()) continue
                out[bookId] = CloudHistory(
                    bookId = bookId,
                    bookName = o.optString("bookName"),
                    thumbUrl = o.optString("thumbUrl"),
                    vidIndex = o.optInt("vidIndex"),
                    vid = o.optString("vid"),
                    episodeCount = o.optInt("episodeCount"),
                    positionMs = o.optLong("positionMs"),
                    durationMs = o.optLong("durationMs"),
                    updatedAtMs = o.optLong("updatedAtMs"),
                    seasonIndex = o.optInt("seasonIndex"),
                    multiSeason = o.optBoolean("multiSeason"),
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveLocalHistory(items: Collection<CloudHistory>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject().apply {
                    put("bookId", item.bookId)
                    put("bookName", item.bookName)
                    put("thumbUrl", item.thumbUrl)
                    put("vidIndex", item.vidIndex)
                    put("vid", item.vid)
                    put("episodeCount", item.episodeCount)
                    put("positionMs", item.positionMs)
                    put("durationMs", item.durationMs)
                    put("updatedAtMs", item.updatedAtMs)
                    put("seasonIndex", item.seasonIndex)
                    put("multiSeason", item.multiSeason)
                },
            )
        }
        prefs.edit().putString("history", arr.toString()).apply()
    }

    // ---------- 收藏 ----------

    fun loadFavorites(): Set<String> {
        val json = prefs.getString("favorites", null) ?: return emptySet()
        return try {
            val arr = JSONArray(json)
            val out = HashSet<String>()
            for (i in 0 until arr.length()) out.add(arr.getString(i))
            out
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun saveFavorites(ids: Set<String>) {
        val arr = JSONArray()
        for (id in ids) arr.put(id)
        prefs.edit().putString("favorites", arr.toString()).apply()
    }

    // ---------- 通用键值 ----------

    fun getString(key: String, fallback: String): String = prefs.getString(key, fallback) ?: fallback

    fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    fun getLong(key: String, fallback: Long): Long = prefs.getLong(key, fallback)

    fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }
}