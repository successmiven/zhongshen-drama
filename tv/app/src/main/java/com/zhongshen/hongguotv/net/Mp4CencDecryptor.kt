package com.zhongshen.hongguotv.net

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * App v5 播放流（bytevc1/HEVC + AAC）是整段 MP4 的标准 CENC `cenc-aes-ctr`：
 * ftyp/moov/stbl 明文，mdat 中每个 sample 整体 AES-CTR 加密；`senc` 逐 sample 给 8 字节 IV（补 8 字节 0 作初始计数器）。
 *
 * Media3 的 Mp4Extractor 读 HEVC NAL 长度前缀发生在解密之前，整样本加密会把长度前缀也加密，因此 ExoPlayer 原生 DRM
 * 会在解析阶段报 `Invalid NAL length`。这里在交给 ExoPlayer 前，把整轨 sample 解成明文 MP4（同 key 来自 Spade 派生），
 * 并把 stsd 的 `encv/enca` 还原为 `frma` 里的原始编码、清掉 tenc 的 protected 标志，输出普通可播明文文件。
 *
 * 算法对照 openhongguo 0.4.2 返回的样例实测：ffprobe 识别 hevc Main 360x640 / aac、117.6s，ffmpeg 解帧 exit 0。
 */
object Mp4CencDecryptor {
    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl")
    private val prepareLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** 已解密好的本地明文文件；没有返回 null。 */
    fun cachedFile(context: Context, vid: String): File? {
        val out = File(File(context.cacheDir, "decrypted"), "v5-$vid.mp4")
        return out.takeIf { it.isFile && it.length() > 1024L }
    }

    private data class Box(val start: Int, val size: Int, val header: Int, val type: String) {
        val body: Int get() = start + header
        val end: Int get() = start + size
    }

    /**
     * 下载并解密一集到 cache/decrypted/v5-<vid>.mp4（已存在直接复用）。
     * @return 明文文件；失败返回 null（调用方展示失败）
     */
    fun prepare(context: Context, variant: Variant, vid: String, userAgent: String): File? {
        // 同一集后台预加载与前台播放共用一把锁：后到的调用等前者完成，然后直接命中明文缓存，不重复下载
        val lock = synchronized(prepareLocks) { prepareLocks[vid] ?: Any().also { prepareLocks[vid] = it } }
        synchronized(lock) {
            return prepareLocked(context, variant, vid, userAgent)
        }
    }

    private fun prepareLocked(context: Context, variant: Variant, vid: String, userAgent: String): File? {
        val key = variant.contentKey?.let { hexToBytes(it) } ?: return null
        if (key.size != 16) {
            Log.w(LOG_TAG, "CENC key 长度异常 ${key.size} vid=$vid")
            return null
        }
        val dir = File(context.cacheDir, "decrypted").apply { mkdirs() }
        val out = File(dir, "v5-$vid.mp4")
        if (out.isFile && out.length() > 1024L) {
            Log.i(LOG_TAG, "CENC 明文缓存命中 ${out.name} size=${out.length()}")
            return out
        }
        val tmp = File(dir, out.name + ".part")
        var last: Exception? = null
        for (url in variant.urls.ifEmpty { listOf(variant.url) }) {
            try {
                val encrypted = download(url, userAgent)
                val clear = decryptMp4(encrypted, key)
                tmp.outputStream().use { it.write(clear) }
                if (out.exists()) out.delete()
                if (!tmp.renameTo(out)) {
                    tmp.copyTo(out, overwrite = true)
                    tmp.delete()
                }
                Log.i(LOG_TAG, "CENC 解密完成 vid=$vid -> ${out.name} enc=${encrypted.size} clear=${clear.size} key=${variant.contentKey} kid=${variant.keyId}")
                return out
            } catch (e: Exception) {
                last = e
                tmp.delete()
                Log.w(LOG_TAG, "CENC 下载/解密失败 vid=$vid url=${url.take(90)}…：${e.javaClass.simpleName}: ${e.message}")
            }
        }
        Log.w(LOG_TAG, "CENC 解密最终失败 vid=$vid：${last?.message}")
        return null
    }

    private fun download(url: String, userAgent: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept", "*/*")
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            // getContentLengthLong 是 API24；视频体量远小于 2GB，旧系统用 Int contentLength 即可。
            val len = conn.contentLength.toLong()
            val bos = ByteArrayOutputStream(if (len in 1..64_000_000L) len.toInt() else 1 shl 20)
            conn.inputStream.use { input -> input.copyTo(bos, 256 * 1024) }
            Log.i(LOG_TAG, "CENC 下载加密源 ${bos.size()}B lenHeader=$len")
            return bos.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    /** 原地解密所有 CENC 轨的 sample，返回新的明文 ByteArray（不改调用方数组）。 */
    internal fun decryptMp4(src: ByteArray, key: ByteArray): ByteArray {
        val total = src.size
        val moov = boxes(src, 0, total).firstOrNull { it.type == "moov" }
            ?: throw IllegalStateException("不是有效 MP4：无 moov")
        val traks = boxes(src, moov.body, moov.end).filter { it.type == "trak" }
        if (traks.isEmpty()) throw IllegalStateException("MP4 无 trak")
        val out = src.copyOf()
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        val keySpec = SecretKeySpec(key, "AES")

        // 第一遍：读 sample table，解 mdat 中每个加密样本，并清 tenc 的保护标志
        for (trak in traks) {
            val senc = findDeep(src, trak.body, trak.end, setOf("senc")).firstOrNull() ?: continue
            val tp = indexOfType(src, "tenc", trak.body, trak.end)
            if (tp < 0) continue
            val isProtected = src[tp + 10].toInt() and 0xFF
            val ivSize = src[tp + 11].toInt() and 0xFF
            if (isProtected != 1) continue
            if (ivSize != 8 && ivSize != 16) throw IllegalStateException("不支持的 CENC IV 长度 $ivSize")
            val flags = u32(src, senc.body) and 0xFFFFFF
            if ((flags and 2) != 0) throw IllegalStateException("暂不支持子样本加密 CENC flags=$flags")

            val stsz = findDeep(src, trak.body, trak.end, setOf("stsz")).firstOrNull()
                ?: throw IllegalStateException("stbl 缺 stsz")
            val fixedSize = u32(src, stsz.body + 4)
            val sampleCount = u32(src, stsz.body + 8)
            if (sampleCount <= 0 || sampleCount > 2_000_000) throw IllegalStateException("stsz 异常 count=$sampleCount")
            val sizes = IntArray(sampleCount) { i -> if (fixedSize > 0) fixedSize else u32(src, stsz.body + 12 + i * 4) }

            val stsc = findDeep(src, trak.body, trak.end, setOf("stsc")).firstOrNull()
                ?: throw IllegalStateException("stbl 缺 stsc")
            val stscCount = u32(src, stsc.body + 4)
            if (stscCount <= 0 || stscCount > 1_000_000) throw IllegalStateException("stsc 异常 count=$stscCount")
            val firstChunk = IntArray(stscCount) { i -> u32(src, stsc.body + 8 + i * 12) }
            val samplesPerChunk = IntArray(stscCount) { i -> u32(src, stsc.body + 12 + i * 12) }

            val stco = findDeep(src, trak.body, trak.end, setOf("stco")).firstOrNull()
                ?: throw IllegalStateException("stbl 缺 stco（co64 未实现）")
            val chunkCount = u32(src, stco.body + 4)
            if (chunkCount <= 0 || chunkCount > 2_000_000) throw IllegalStateException("stco 异常 count=$chunkCount")
            val chunkOffsets = IntArray(chunkCount) { i -> u32(src, stco.body + 8 + i * 4) }

            val sampleOffsets = IntArray(sampleCount)
            var sampleIdx = 0
            var e = 0
            for (ci in 0 until chunkCount) {
                val chunkNo = ci + 1
                while (e + 1 < stscCount && firstChunk[e + 1] <= chunkNo) e++
                var pos = chunkOffsets[ci]
                var k = 0
                while (k < samplesPerChunk[e] && sampleIdx < sampleCount) {
                    sampleOffsets[sampleIdx] = pos
                    pos += sizes[sampleIdx]
                    sampleIdx++
                    k++
                }
            }
            if (sampleIdx != sampleCount) throw IllegalStateException("sample 表不完整 $sampleIdx/$sampleCount")

            val sencCount = u32(src, senc.body + 4)
            if (sencCount != sampleCount) throw IllegalStateException("senc 数 $sencCount 与 stsz $sampleCount 不一致")
            val ivBase = senc.body + 8
            for (i in 0 until sampleCount) {
                val iv = ByteArray(16)
                System.arraycopy(src, ivBase + i * ivSize, iv, 0, ivSize)
                cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))
                val start = sampleOffsets[i]
                val len = sizes[i]
                if (start < 0 || len < 0 || start + len > total) throw IllegalStateException("sample 越界 i=$i start=$start len=$len")
                if (len == 0) continue
                // JCE CTR 与 CENC 的 64 位块计数器一致：8 字节 IV 后补 8 字节 0
                val plain = cipher.doFinal(src, start, len)
                System.arraycopy(plain, 0, out, start, len)
            }
            // tenc: isProtected=0, default_Per_Sample_IV_Size=0
            out[tp + 10] = 0
            out[tp + 11] = 0
            Log.i(LOG_TAG, "CENC 轨解密完成 samples=$sampleCount ivSize=$ivSize chunks=$chunkCount")
        }

        // 第二遍：stsd 中把 encv/enca 改回 frma 原始格式（hvc1/mp4a），让 ExoPlayer 当普通明文轨解析
        var renamed = 0
        for (trak in traks) {
            val stsd = findDeep(src, trak.body, trak.end, setOf("stsd")).firstOrNull() ?: continue
            val entry = stsd.body + 8
            if (entry + 8 > trak.end) continue
            val fourcc = ascii(out, entry + 4, 4)
            if (fourcc != "encv" && fourcc != "enca") continue
            val frma = indexOfType(out, "frma", trak.body, trak.end)
            val original = if (frma >= 0) ascii(out, frma + 4, 4) else if (fourcc == "encv") "hvc1" else "mp4a"
            if (original.length == 4 && original.all { it.code in 0x20..0x7E }) {
                for (j in 0 until 4) out[entry + 4 + j] = original[j].code.toByte()
                renamed++
                Log.i(LOG_TAG, "CENC 还原 sample entry $fourcc -> $original")
            }
        }
        if (renamed == 0) throw IllegalStateException("未找到 encv/enca sample entry")
        return out
    }

    private fun boxes(buf: ByteArray, start: Int, end: Int): List<Box> {
        val list = ArrayList<Box>()
        var off = start
        while (off + 8 <= end) {
            var size = u32(buf, off).toLong() and 0xFFFFFFFFL
            val type = ascii(buf, off + 4, 4)
            var header = 8
            if (size == 1L) {
                if (off + 16 > end) break
                size = u64(buf, off + 8)
                header = 16
            } else if (size == 0L) {
                size = (end - off).toLong()
            }
            if (size < 8 || size > Int.MAX_VALUE || off + size > end) break
            list.add(Box(off, size.toInt(), header, type))
            off += size.toInt()
        }
        return list
    }

    private fun findDeep(buf: ByteArray, start: Int, end: Int, names: Set<String>, depth: Int = 0): List<Box> {
        val out = ArrayList<Box>()
        if (depth > 8) return out
        for (bx in boxes(buf, start, end)) {
            if (bx.type in names) out.add(bx)
            if (bx.type in CONTAINERS) out.addAll(findDeep(buf, bx.body, bx.end, names, depth + 1))
        }
        return out
    }

    private fun indexOfType(buf: ByteArray, type: String, start: Int, end: Int): Int {
        if (type.length != 4) return -1
        val a = type[0].code.toByte(); val b = type[1].code.toByte(); val c = type[2].code.toByte(); val d = type[3].code.toByte()
        var i = maxOf(start, 0)
        val last = minOf(end, buf.size) - 4
        while (i <= last) {
            if (buf[i] == a && buf[i + 1] == b && buf[i + 2] == c && buf[i + 3] == d) return i
            i++
        }
        return -1
    }

    private fun ascii(buf: ByteArray, off: Int, len: Int): String {
        val chars = CharArray(len) { (buf[off + it].toInt() and 0xFF).toChar() }
        return String(chars)
    }

    private fun u32(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)

    private fun u64(buf: ByteArray, off: Int): Long =
        ((u32(buf, off).toLong() and 0xFFFFFFFFL) shl 32) or (u32(buf, off + 4).toLong() and 0xFFFFFFFFL)

    private fun hexToBytes(hex: String): ByteArray? = try {
        if (hex.length % 2 != 0) null else ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    } catch (_: Exception) {
        null
    }
}
