package com.zhongshen.hongguotv.core

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** JS Buffer 风格的字节工具：无符号字节视图 + hex/base64 + 常见摘要。 */
object Bytes {
    val secureRandom = SecureRandom()

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)
    fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    fun md5HexUpper(data: ByteArray): String = md5(data).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
    fun md5Hex(data: ByteArray): String = md5(data).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun toHex(data: ByteArray): String = data.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun base64(data: ByteArray): String {
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i + 2 < data.size) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8) or (data[i + 2].toInt() and 0xFF)
            sb.append(B64[(n ushr 18) and 63]).append(B64[(n ushr 12) and 63])
                .append(B64[(n ushr 6) and 63]).append(B64[n and 63])
            i += 3
        }
        val rest = data.size - i
        if (rest == 1) {
            val n = data[i].toInt() and 0xFF
            sb.append(B64[(n ushr 2) and 63]).append(B64[(n shl 4) and 63]).append("==")
        } else if (rest == 2) {
            val n = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sb.append(B64[(n ushr 10) and 63]).append(B64[(n ushr 4) and 63]).append(B64[(n shl 2) and 63]).append('=')
        }
        return sb.toString()
    }

    /** base64url -> 字节（允许标准 base64 混入）。 */
    fun base64Decode(text: String): ByteArray {
        val cleaned = text.trim().replace('-', '+').replace('_', '/')
        val padLen = (4 - cleaned.length % 4) % 4
        val padded = cleaned + "=".repeat(padLen)
        val out = java.io.ByteArrayOutputStream(padded.length / 4 * 3)
        var idx = 0
        while (idx < padded.length) {
            val c0 = B64.indexOf(padded[idx]); val c1 = B64.indexOf(padded[idx + 1])
            val c2 = B64.indexOf(padded[idx + 2]); val c3 = B64.indexOf(padded[idx + 3])
            val n = (c0 shl 18) or (c1 shl 12) or ((if (c2 >= 0) c2 else 0) shl 6) or (if (c3 >= 0) c3 else 0)
            out.write((n ushr 16) and 0xFF)
            if (c2 >= 0) out.write((n ushr 8) and 0xFF)
            if (c3 >= 0) out.write(n and 0xFF)
            idx += 4
        }
        val raw = out.toByteArray()
        return if (padLen > 0) raw.copyOf(raw.size - padLen) else raw
    }

    fun latin1(text: String): ByteArray = text.toByteArray(Charsets.ISO_8859_1)
    fun utf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    fun concat(vararg parts: ByteArray): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var off = 0
        for (p in parts) { System.arraycopy(p, 0, out, off, p.size); off += p.size }
        return out
    }

    fun concat(parts: List<ByteArray>): ByteArray = concat(*parts.toTypedArray())

    fun gzip(data: ByteArray): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(data) }
        return bos.toByteArray()
    }

    /** 解 gzip；非 gzip 输入原样返回（服务端偶尔不压缩）。 */
    fun gunzipOrRaw(data: ByteArray): ByteArray {
        if (data.size < 2 || (data[0].toInt() and 0xFF) != 0x1f || (data[1].toInt() and 0xFF) != 0x8b) return data
        return try {
            GZIPInputStream(data.inputStream()).readBytes()
        } catch (_: Exception) {
            data
        }
    }

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { secureRandom.nextBytes(it) }
    fun randomInt32(): Int = secureRandom.nextInt() // 无符号语义由调用方处理
    fun randomIntBound(bound: Int): Int = secureRandom.nextInt(bound)

    /** JS 语义：按 key 长度循环异或。 */
    fun xorCyclic(a: ByteArray, b: ByteArray): ByteArray {
        val out = a.copyOf()
        for (i in out.indices) out[i] = (out[i].toInt() xor b[i % b.size].toInt()).toByte()
        return out
    }
}

// ==================== u32 / 位运算（对齐 JS 语义） ====================

fun u32(v: Int): Int = v // Kotlin Int 位级即 JS |0
fun rotl(x: Int, n: Int): Int {
    val k = n and 31
    return (x shl k) or (x ushr ((32 - k) and 31))
}

fun ror(x: Int, n: Int): Int {
    val k = n and 31
    return (x ushr k) or (x shl ((32 - k) and 31))
}

fun rotl8(x: Int): Int = ((x shl 4) or (x ushr 4)) and 0xFF
fun rotl8_3(x: Int): Int = ((x shl 3) or (x ushr 5)) and 0xFF

fun reverseBits8(value: Int): Int {
    var r = 0
    for (i in 0 until 8) r = (r shl 1) or ((value shr i) and 1)
    return r
}

fun readLe32(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

fun readBe32(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
        ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

fun le32(v: Int): ByteArray = byteArrayOf(
    (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
    ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte(),
)

fun be32(v: Int): ByteArray = byteArrayOf(
    ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
    ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
)

fun putLe32(b: ByteArray, off: Int, v: Int) {
    b[off] = (v and 0xFF).toByte()
    b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    b[off + 2] = ((v ushr 16) and 0xFF).toByte()
    b[off + 3] = ((v ushr 24) and 0xFF).toByte()
}

fun putBe32(b: ByteArray, off: Int, v: Int) {
    b[off] = ((v ushr 24) and 0xFF).toByte()
    b[off + 1] = ((v ushr 16) and 0xFF).toByte()
    b[off + 2] = ((v ushr 8) and 0xFF).toByte()
    b[off + 3] = (v and 0xFF).toByte()
}

fun readU64Le(b: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 7 downTo 0) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
    return v
}

fun writeU64Le(b: ByteArray, off: Int, v: Long) {
    for (i in 0 until 8) b[off + i] = ((v ushr (i * 8)) and 0xFF).toByte()
}

fun rotr64(x: Long, n: Int): Long {
    val k = n and 63
    if (k == 0) return x
    return (x ushr k) or (x shl (64 - k))
}

fun rotl64(x: Long, n: Int): Long = rotr64(x, 64 - (n and 63))

// ==================== 极简 protobuf 写入 ====================

class ProtoBuf {
    private val parts = mutableListOf<ByteArray>()

    fun putVarint(tag: Long, value: Long): ProtoBuf {
        parts.add(varint(tag shl 3))
        parts.add(varint(value))
        return this
    }

    fun putZigzag(tag: Long, value: Long): ProtoBuf {
        parts.add(varint(tag shl 3))
        parts.add(varint(if (value < 0) (-value) * 2 - 1 else value * 2))
        return this
    }

    fun putBytes(tag: Long, bytes: ByteArray): ProtoBuf {
        if (bytes.isEmpty()) return this
        parts.add(varint((tag shl 3) or 2))
        parts.add(varint(bytes.size.toLong()))
        parts.add(bytes)
        return this
    }

    fun putUtf8(tag: Long, value: String): ProtoBuf = putBytes(tag, Bytes.utf8(value))

    fun toByteArray(): ByteArray = Bytes.concat(parts)

    companion object {
        /** varint：无符号 64 位语义（负 Long 按无符号处理）。 */
        fun varint(value: Long): ByteArray {
            var n = value
            val out = java.io.ByteArrayOutputStream(10)
            while (n != 0L && (n ushr 7) != 0L) {
                out.write(((n and 0x7F) or 0x80).toInt())
                n = n ushr 7
            }
            out.write((n and 0x7F).toInt())
            return out.toByteArray()
        }
    }
}

/** 紧凑写法：字段列表。type：'string' | 'bytes' | 'message' | 'float' | 'sint'。 */
data class PField(val tag: Int, val value: Any?, val type: String = "string")

fun proto(fields: List<PField>): ByteArray {
    val parts = mutableListOf<ByteArray>()
    for (f in fields) {
        val v = f.value ?: continue
        when (f.type) {
            "sint" -> {
                val n = (v as Number).toLong()
                parts.add(ProtoBuf.varint((f.tag.toLong() shl 3)))
                parts.add(ProtoBuf.varint(if (n < 0) (-n) * 2 - 1 else n * 2))
            }
            "float" -> {
                val buf = ByteArray(4)
                val bits = java.lang.Float.floatToIntBits((v as Number).toFloat())
                putLe32(buf, 0, bits)
                parts.add(ProtoBuf.varint(((f.tag.toLong() shl 3) or 5)))
                parts.add(buf)
            }
            else -> {
                val bytes = when (v) {
                    is ByteArray -> v
                    is String -> if (v.isEmpty()) continue else Bytes.utf8(v)
                    else -> Bytes.utf8(v.toString())
                }
                if (bytes.isEmpty()) continue
                parts.add(ProtoBuf.varint(((f.tag.toLong() shl 3) or 2)))
                parts.add(ProtoBuf.varint(bytes.size.toLong()))
                parts.add(bytes)
            }
        }
    }
    return Bytes.concat(parts)
}

fun f(tag: Int, value: Any?, type: String = "string") = PField(tag, value, type)