package com.zhongshen.hongguotv.net

import com.zhongshen.hongguotv.core.Bytes
import com.zhongshen.hongguotv.core.Identity
import com.zhongshen.hongguotv.core.SignV5
import com.zhongshen.hongguotv.core.Spade
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** 一路可播放片源。 */
data class Variant(
    val vid: String,
    val url: String,
    val urls: List<String>,
    val codec: String,
    val quality: String,
    val width: Int,
    val height: Int,
    val bitrate: Long,
    /** CENC 内容密钥（hex，32字符）；null 表示明文流。 */
    val contentKey: String?,
    /** CENC 默认 KID（hex，32字符），给 Media3 ClearKey DRM 用。 */
    val keyId: String? = null,
) {
    val encrypted: Boolean get() = contentKey != null
}

/**
 * v5 取流：批量 vid -> 片源变体。移植自 PC 版 src/main/core/app-api.js 的取流阶梯，
 * TV 端只保留主路径（v5 preload）+ 缓存；备用域/身份轮换留给失败重试层。
 */
object Playback {
    /** 一次批量请求最多带几集（实测 10 集可用，30 集回参数错误）。 */
    const val BATCH_SIZE = 10
    private const val VARIANT_CACHE_TTL_MS = 30 * 60 * 1000L

    private data class CacheEntry(val at: Long, val variants: List<Variant>)

    private val cache = mutableMapOf<String, CacheEntry>()
    private val lock = Mutex()

    private fun cleanUrl(value: String): String =
        value.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&").trim()

    private fun jsonBody(value: Any?): JSONObject? = when (value) {
        is JSONObject -> value
        is String -> try { JSONObject(value) } catch (_: Exception) { null }
        else -> null
    }

    private fun codecRank(codec: String): Int = when {
        codec in listOf("h264", "avc", "avc1") -> 0
        codec in listOf("hevc", "h265", "hvc1", "hev1", "bytevc1") -> 1
        else -> 2
    }

    private fun isPlayableCodec(codec: String): Boolean = codecRank(codec) < 2

    private fun dimensions(item: JSONObject): Pair<Int, Int> {
        val meta = item.optJSONObject("video_meta") ?: JSONObject()
        val pairs = listOf(
            listOf(item.opt("vwidth"), item.opt("vheight")),
            listOf(item.opt("width"), item.opt("height")),
            listOf(meta.opt("vwidth"), meta.opt("vheight")),
            listOf(meta.opt("width"), meta.opt("height")),
        )
        for (pair in pairs) {
            val w = (pair[0] as? Number)?.toInt() ?: 0
            val h = (pair[1] as? Number)?.toInt() ?: 0
            if (w > 0 && h > 0) return w to h
        }
        return 0 to 0
    }

    private fun resolveMediaUrl(raw: String, seed: ByteArray?): String {
        val plain = cleanUrl(raw)
        if (seed != null) {
            try {
                val decrypted = cleanUrl(Spade.decryptSpadeUrl(raw, seed))
                // 注意 Kotlin Regex.matches 要求整串匹配；这里只判前缀，必须用 containsMatchIn（等价 JS /^https?:\/\//.test）
                if (Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(decrypted)) return decrypted
            } catch (_: Exception) { /* 落到明文分支 */ }
        }
        return if (Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(plain)) plain else ""
    }

    /** 解析 video_model 为变体列表。 */
    private fun parseModel(vid: String, model: JSONObject): List<Variant> {
        val listJson = model.opt("video_list")
        val list = when {
            listJson is org.json.JSONArray -> (0 until listJson.length()).map { listJson.optJSONObject(it) ?: JSONObject() }
            listJson is JSONObject -> listJson.keys().asSequence().mapNotNull { listJson.opt(it) as? JSONObject }.toList()
            else -> emptyList()
        }
        val seed = model.optString("key_seed", "").takeIf { it.isNotEmpty() }?.let { Bytes.base64Decode(it) }
        val variants = mutableListOf<Variant>()
        for (item in list) {
            val meta = item.optJSONObject("video_meta") ?: JSONObject()
            val codec = (item.optString("codec_type", "") .ifEmpty { meta.optString("codec_type", "") }).lowercase()
            if (!isPlayableCodec(codec)) {
                android.util.Log.w(LOG_TAG, "v5 片源跳过 codec=$codec definition=${meta.optString("definition")} vwidth=${meta.opt("vwidth")} vheight=${meta.opt("vheight")}")
                continue
            }
            val (width, height) = dimensions(item)
            val spade = item.optString("spade_a", "").ifEmpty {
                item.optJSONObject("encrypt_info")?.optString("spade_a", "") ?: ""
            }
            val encryptInfo = item.optJSONObject("encrypt_info")
            val encryptFlag = encryptInfo?.opt("encrypt")
            var contentKey: ByteArray? = null
            if (spade.isNotEmpty()) {
                contentKey = try { Spade.deriveContentKey(spade) } catch (_: Exception) { null }
            } else if (encryptFlag != null && encryptFlag != JSONObject.NULL &&
                encryptFlag.toString() !in listOf("false", "0", "false")
            ) {
                android.util.Log.w(LOG_TAG, "v5 片源跳过 codec=$codec 无 spade_a 且 encrypt=$encryptFlag")
                continue
            }
            // main_url 只是首选地址，backup_url / backup_url_list 是同一条流的备用 CDN。
            val rawUrls = buildList {
                item.optString("main_url", "").takeIf { it.isNotEmpty() }?.let { add(it) }
                item.optString("backup_url", "").takeIf { it.isNotEmpty() }?.let { add(it) }
                item.optJSONArray("backup_url_list")?.let { arr ->
                    for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
            val urls = mutableListOf<String>()
            for (raw in rawUrls) {
                val resolved = resolveMediaUrl(raw, seed)
                if (resolved.isNotEmpty() && resolved !in urls) urls.add(resolved)
            }
            val kidHex = encryptInfo?.optString("kid", "")?.trim().orEmpty()
            android.util.Log.i(
                LOG_TAG,
                "v5 片源[$vid] codec=$codec ${width}x${height} bitrate=${meta.optLong("bitrate")} spadeLen=${spade.length} key=${contentKey?.let { Bytes.toHex(it) } ?: "-"} kid=$kidHex rawUrls=${rawUrls.size} resolvedUrls=${urls.size} keySeed=${seed != null}",
            )
            if (urls.isEmpty()) continue
            variants.add(
                Variant(
                    vid = vid,
                    url = urls[0],
                    urls = urls,
                    codec = if (codec == "bytevc1") "hevc" else codec.ifEmpty { "unknown" },
                    quality = item.optString("quality_desc", "").ifEmpty { meta.optString("definition", "").ifEmpty { height.toString() } },
                    width = width,
                    height = height,
                    bitrate = (meta.optLong("bitrate", meta.optLong("real_bitrate", 0))),
                    contentKey = contentKey?.let { Bytes.toHex(it) },
                    keyId = kidHex.takeIf { contentKey != null && it.length == 32 },
                ),
            )
        }
        variants.sortWith(compareBy({ minOf(it.width, it.height) }, { it.bitrate }, { codecRank(it.codec) }))
        if (variants.isEmpty()) throw IllegalStateException("App 取流没有可播放片源")
        return variants
    }

    /**
     * 选清晰度：auto 取最高。Android 4.4.2（API19）时代硬件普遍没有 HEVC 解码器，
     * 兼容线优先最高可用的 H.264/AVC 档（仍保留无 H264 时才尝试其它流，交给播放器如实报错）。
     */
    fun pickVariant(variants: List<Variant>, preferred: String = "auto"): Variant? {
        if (variants.isEmpty()) return null
        val legacy = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.LOLLIPOP
        val avc = variants.filter { codecRank(it.codec) == 0 }
        val pool = if (legacy && avc.isNotEmpty()) avc else variants
        val picked = if (preferred == "auto") {
            pool.sortedWith(compareBy(
                { minOf(it.width, it.height) },
                { it.bitrate },
                { -codecRank(it.codec).let { r -> 2 - r } },
            )).lastOrNull()
        } else {
            val target = Regex("\\d+").find(preferred)?.value?.toIntOrNull() ?: 0
            pool.minByOrNull { kotlin.math.abs(it.height - target) }
        }
        if (legacy) {
            android.util.Log.i(
                LOG_TAG,
                "Android4.4兼容选流 available=${variants.joinToString(";") { "${it.codec}:${it.width}x${it.height}@${it.bitrate}" }} " +
                    "avcCount=${avc.size} picked=${picked?.let { "${it.codec}:${it.width}x${it.height}@${it.bitrate}" } ?: "none"}",
            )
        }
        return picked
    }

    /** 从缓存取（未过期）。 */
    suspend fun peek(vid: String): List<Variant>? = lock.withLock {
        val hit = cache[vid]
        if (hit != null && System.currentTimeMillis() - hit.at < VARIANT_CACHE_TTL_MS) hit.variants else null
    }

    /**
     * 批量取流：命中缓存的直接返回，剩下的合并成一次 v5 请求。
     * @return vid -> 变体列表（只含成功解析的）
     */
    suspend fun fetchBatch(vids: List<String>, identity: Identity, fresh: Boolean = false): Map<String, List<Variant>> = lock.withLock {
        val ids = vids.distinct()
        val result = mutableMapOf<String, List<Variant>>()
        val missing = mutableListOf<String>()
        for (id in ids) {
            val cached = if (fresh) null else cache[id]?.takeIf { System.currentTimeMillis() - it.at < VARIANT_CACHE_TTL_MS }?.variants
            if (cached != null) result[id] = cached else missing.add(id)
        }
        for (offset in missing.indices step BATCH_SIZE) {
            val slice = missing.subList(offset, minOf(offset + BATCH_SIZE, missing.size))
            try {
                val parsed = requestSlice(slice, identity)
                for ((vid, variants) in parsed) {
                    cache[vid] = CacheEntry(System.currentTimeMillis(), variants)
                    result[vid] = variants
                }
            } catch (e: Exception) {
                // 单批失败不影响其它批；调用方会得到缺失的 vid。之前完全静默，导致只能看到“片源获取失败”
                android.util.Log.w(LOG_TAG, "v5 取流批次失败 ids=$slice：${e.javaClass.simpleName}: ${e.message}")
            }
        }
        result
    }

    private suspend fun requestSlice(ids: List<String>, identity: Identity): Map<String, List<Variant>> {
        val request = SignV5.buildPlaybackV5(ids, identity)
        val headers = LinkedHashMap(request.headers)
        // 登录后带会话 Cookie（新账号态下取流可能要求已登录），无登录态则保持匿名请求
        val cookie = com.zhongshen.hongguotv.App.store.accountCookie
        if (cookie.isNotEmpty()) headers["Cookie"] = cookie
        val response = HttpClient.execute(HttpRequest(request.url, "POST", headers, request.body))
        val text = response.text()
        android.util.Log.i(
            LOG_TAG,
            "v5 取流响应 ids=$ids status=${response.status} bodyLen=${response.body.size} textLen=${text.length} " +
                "encoding=${response.header("Content-Encoding")} type=${response.header("Content-Type")} logid=${response.header("x-tt-logid")} 前80字=${text.take(80).replace('\n', ' ')}",
        )
        if (text.isBlank()) throw IllegalStateException("App 取流返回空响应（HTTP ${response.status} body=${response.body.size}B）")
        val payload = JSONObject(text)
        val code = payload.optInt("Code", payload.optInt("code", 0))
        if (code != 0) {
            throw IllegalStateException("App 取流被服务端拒绝（Code $code）")
        }
        val data = payload.optJSONObject("data") ?: JSONObject()
        val result = mutableMapOf<String, List<Variant>>()
        for (id in ids) {
            val entry = data.optJSONObject(id) ?: data.optJSONObject("1004")?.optJSONObject(id)
            if (entry == null) {
                android.util.Log.w(LOG_TAG, "v5 响应 data 中找不到 $id，dataKeys=${data.keys().asSequence().toList()}")
                continue
            }
            val rawModel = entry.opt("video_model")
            val model = jsonBody(rawModel)
            if (model == null) {
                android.util.Log.w(LOG_TAG, "v5 video_model 解析失败 id=$id type=${rawModel?.javaClass?.simpleName} len=${(rawModel as? String)?.length ?: -1}")
                continue
            }
            try {
                result[id] = parseModel(id, model)
            } catch (e: Exception) {
                android.util.Log.w(LOG_TAG, "v5 解析片源失败 id=$id：${e.javaClass.simpleName}: ${e.message}")
            }
        }
        if (result.isEmpty()) throw IllegalStateException("App 取流未返回任何片源")
        return result
    }
}