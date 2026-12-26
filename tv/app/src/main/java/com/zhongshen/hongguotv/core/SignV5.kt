package com.zhongshen.hongguotv.core

/** 设备身份（注册产物）。 */
data class Identity(val deviceId: String, val iid: String, val cdid: String, val ttreq: String = "")

/**
 * 播放签名 v5（Android v04.10.03 Medusa / Helios / Khronos）。
 * 移植自 PC 版 src/main/core/sign-v5.js，与 v3 的差别见该文件头注释。
 */
object SignV5 {
    private val C = ProtocolConstants
    private val md5 = Bytes::md5

    // ===== 2026-12 v04.10.03 当前版 f13V5 变体 5 的表（来自 openhongguo Go SDK f13_v5.go） =====
    private val F13V5_K = intArrayOf(0xa7aefe20.toInt(), 0x7149f1d6, 0x47e4ca07, 0xe9b58f67.toInt(), 0x93b924de.toInt(), 0xc614d0f5.toInt(), 0x38afe0ef, 0xb2bbad73.toInt(), 0xe24444c3.toInt(), 0x9d3aec9b.toInt(), 0xdf7b37e4.toInt(), 0xd8b16d40.toInt(), 0xf8ac31b8.toInt(), 0x76b9a90b, 0x31d833ee, 0x953fce64.toInt(), 0x6a6b2b48, 0x8c138276.toInt(), 0x6d24a010, 0x18da124b, 0xbbeb82ee.toInt(), 0x39f7ea56, 0x149f4fe1, 0x229946bc, 0x327f309, 0xf4f50e66.toInt(), 0x62d569aa, 0x78419f92, 0x4db088a7, 0x7430a018, 0xf31d88f4.toInt(), 0x2f4ed651, 0x9b13fe59.toInt(), 0x45c5910d, 0x374bf0ec, 0xd5a5b69e.toInt(), 0xefaceb16.toInt(), 0x714f4811, 0x4c98233b, 0xc9e6e7b1.toInt(), 0xd0623b3f.toInt(), 0xdf5e4f6f.toInt(), 0xccb31244.toInt(), 0xaddab856.toInt(), 0x6faf9c9e, 0x62804e10, 0x6fa7e29d, 0x7e429d51, 0xcdb31e01.toInt(), 0xb339e419.toInt(), 0xe497a8a3.toInt(), 0xebeca6bc.toInt(), 0x1746cd57, 0xfbf4f54a.toInt(), 0xd5ea2a8b.toInt(), 0xb4f02ed2.toInt(), 0x512b192, 0xefad4d29.toInt(), 0xd59bec05.toInt(), 0x2a1436e2, 0xfaea73c1.toInt(), 0x1ebdbae8, 0x8ff257bd.toInt(), 0x2d59351d)
    private val F13V5_ORDER = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 0, 10, 5, 14, 3, 4, 15, 13, 6, 1, 12, 8, 9, 7, 11, 2, 8, 10, 3, 1, 14, 3, 7, 2, 5, 0, 13, 9, 11, 4, 15, 12, 8, 9, 15, 10, 2, 6, 5, 13, 13, 1, 7, 3, 11, 14, 4, 12)
    private val F13V5_SHIFT = intArrayOf(7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21)
    private val F13V5_IV = intArrayOf(0x79e0f2fb, 0xc8b52570.toInt(), 0xebc2f8cd.toInt(), 0x7c104d93)
    private val F13V5_FINAL = intArrayOf(0x19be4866, 0xe85986b4.toInt(), 0xe19b326e.toInt(), 0x71d1d7d4)
    private val F13V5_PAD = intArrayOf(132, 150, 119, 157, 212, 21, 11, 248)

    private var cachedNonce = ""

    private fun deviceToken(): String {
        if (cachedNonce.isEmpty()) {
            // java.util.Base64 仅 API26+；使用 android.util.Base64，输出同为带 = 填充的标准 Base64。
            cachedNonce = android.util.Base64.encodeToString(Bytes.randomBytes(16), android.util.Base64.NO_WRAP)
                .replace('+', '-').replace('/', '_').trimEnd('=')
        }
        val value = cachedNonce
        return if (value.length == 25 && value.startsWith("A")) value
        else "A" + (value + "AAAAAAAAAAAAAAAAAAAAAAAA").substring(0, 24)
    }

    private val processStarted: Long = System.currentTimeMillis()

    // ==================== hashF13 v5 ====================

    private fun getIvV5(initial: Int, data: ByteArray): Int {
        var value = initial
        for (index in data.indices) {
            // Buffer 字节是 0..255；Kotlin Byte 有符号，直接 toInt() 会符号扩展导致分支判定与 JS 不同
            val d = data[index].toInt() and 0xFF
            if ((index and 1) == 0) {
                value = (value ushr 4) xor value xor (value shl 6) xor d
            } else {
                value = ((value ushr 7) xor value xor (d or (value shl 12))).inv()
            }
        }
        return value
    }

    private fun ivOf(query: ByteArray, body: ByteArray, ts: Int): Int =
        getIvV5(getIvV5(getIvV5(0x20230928, query), body), le32(ts))

    /** v5 分支要求 (iv & 15) === 12；返回 0 表示命中，调用方可发请求。 */
    fun branchV5(query: String, body: ByteArray?, ts: Int): Int =
        if ((ivOf(Sm3.digest(Bytes.utf8(query)), body?.let { md5(it) } ?: ByteArray(16), ts) and 15) == 12) 0 else 1

    private fun sumMd5V5(data: ByteArray): Int {
        var check = 0x20220420
        for (index in 0 until 12) {
            val temp = (check ushr (if ((index and 1) == 0) 3 else 5)) xor check
            // JS Buffer 元素是无符号字节，Kotlin Byte 有符号，必须 and 0xFF
            check = if ((index and 1) == 0) ((data[index].toInt() and 0xFF) xor (check shl 7))
            else ((data[index].toInt() and 0xFF) or (check shl 11)).inv()
            check = check xor temp
        }
        return ((check or 4) xor 0x1000000)
    }

    /** v5 的 hashF13：固定种子 + 96 轮 + 校验和置 bit5。 */
    fun hashF13V5(query: ByteArray, body: ByteArray, ts: Int): ByteArray {
        val ivV1: Int = -1650192446 // 0x9d4a97c2
        val count: Int = ivV1 + ts
        val table = IntArray(C.V5_HASH_TABLE.size) { ror(C.V5_HASH_TABLE[it], (count + 1) and 0xFF) }
        val shift = (count + 2) and 7
        val seed = intArrayOf(0xfa, 0x45, 0x61, 0xd7)
        val pad = ByteArray(4) { ((((seed[it] or (seed[it] shl 8))) ushr shift) and 0xFF).toByte() }
        val data = Bytes.concat(query, body, le32(ts), pad, C.unhex("00000000000001a0"))

        val words = java.io.ByteArrayOutputStream()
        // 先收集为可增长的 int 列表
        val list = mutableListOf<Int>()
        var offset = 0
        while (offset + 4 <= data.size) {
            list.add(readBe32(data, offset))
            offset += 4
        }
        var di0 = list[0]
        for (index in 0 until 112) {
            val x = list[index + 1]
            val y = list[index + 14]
            list.add(di0 + list[index + 9]
                + (rotl(x, 14) xor rotl(x, 25) xor (x ushr 3))
                + (rotl(y, 13) xor rotl(y, 15) xor (y ushr 10)))
            di0 = x
        }
        val initial = intArrayOf(0x7aba4fc8, 0x67166507, 0x6403fa00, 0x340f512f,
            984304912, 3005047866.toInt(), 2874125293.toInt(), 2152413264.toInt())
            .map { ror(it, count) }.toIntArray()
        val chosen = intArrayOf(96, 1, 3, 4, 0, 6, 5, 2, 0, 7, 7)
        val state = ArrayDeque<Int>(initial.toList())
        for (index in 0 until chosen[0]) {
            val base = ivV1 + index
            val n1 = ((state.elementAt(chosen[3]) xor state.elementAt(chosen[4])) and state.elementAt(chosen[1])) xor state.elementAt(chosen[3])
            val n2 = rotl(state.elementAt(chosen[1]), 26) xor rotl(state.elementAt(chosen[1]), 21) xor rotl(state.elementAt(chosen[1]), 7)
            val n4: Int = list[base and 127] + n1 + n2 + table[base and 63] + state.elementAt(chosen[5])
            val n5 = rotl(state.elementAt(chosen[2]), 30) xor rotl(state.elementAt(chosen[2]), 19) xor rotl(state.elementAt(chosen[2]), 10)
            val n6 = (state.elementAt(chosen[2]) and state.elementAt(chosen[6])) or
                ((state.elementAt(chosen[2]) or state.elementAt(chosen[6])) and state.elementAt(chosen[7]))
            val old = state.elementAt(chosen[9])
            val moved = state.removeAt(7)
            state.addFirst(moved)
            state[chosen[10]] = n5 + n6 + n4
            state[chosen[8]] = old + n4
        }
        val stateArr = IntArray(8) { state.elementAt(it) }
        val ret = ByteArray(32)
        for (index in 0 until 8) putBe32(ret, index * 4, stateArr[index] + initial[index])
        val folded = ByteArray(16) { (ret[it].toInt() xor ret[it + 16].toInt()).toByte() }
        return Bytes.concat(folded, le32(sumMd5V5(folded) or 0x20))
    }

    private fun ror8b(value: Int, count: Int): Int {
        val c = count and 7
        return if (c == 0) value and 0xFF else ((value ushr c) or (value shl (8 - c))) and 0xFF
    }

    /** 新版 field13 的固定 4 字节尾巴（Go f13V5Tail）。 */
    private fun f13V5Tail(head: ByteArray): ByteArray {
        var h = 0x20220420
        for (i in 0 until 8) {
            val cb = head[i].toInt() and 0xFF
            h = if ((i and 1) == 0) (h shl 7) xor cb xor (h ushr 3) xor h
            else (((h shl 11) or cb) xor (h ushr 5) xor h).inv()
        }
        val out = le32(h)
        out[0] = (out[0].toInt() and 0xdb).toByte()
        out[3] = (out[3].toInt() xor 1).toByte()
        return out
    }

    /** 变体 5：改版 MD5 压缩（Go f13V5HeadMD5）。 */
    private fun f13V5HeadMd5(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray {
        val inp = ByteArray(52)
        querySm3.copyInto(inp, 0, 0, 32)
        bodyMd5.copyInto(inp, 32, 0, 16)
        putLe32(inp, 48, ts)
        fun w(at: Int): Int = readLe32(inp, at)
        val pad = ByteArray(8) { ror8b(F13V5_PAD[it], (ts - 1) and 7).toByte() }
        val m = intArrayOf(
            w(36), w(32), readLe32(pad, 0), w(24),
            w(40), w(28), readLe32(pad, 4), w(44),
            w(0), w(4), w(8), 0x1a0,
            w(48), w(16), w(20), w(12),
        )
        val iv = IntArray(4) { ror(F13V5_IV[it], (ts + 2) and 31) }
        var a = iv[0]; var b = iv[1]; var c = iv[2]; var d = iv[3]
        for (i in 0 until 64) {
            val f: Int = when (i / 16) {
                0 -> d xor (b and (c xor d))
                1 -> c xor (d and (b xor c))
                2 -> b xor c xor d
                else -> c xor (b or d.inv())
            }
            val k = ror(F13V5_K[i], (ts + 3 + i / 16) and 31)
            val x = a + f + m[F13V5_ORDER[i]] + k
            val oldB = b; val oldC = c; val oldD = d
            val newB = oldB + rotl(x, F13V5_SHIFT[i])
            a = oldD; b = newB; c = oldB; d = oldC
        }
        val st = intArrayOf(a, b, c, d)
        val out = ByteArray(16)
        for (i in 0 until 4) putLe32(out, i * 4, (iv[i] + st[i]) xor ror(F13V5_FINAL[i], (ts + 8) and 31))
        return out
    }

    /** 当前 SDK 的 field13：variant 5 或 12 才受支持；返回 16 字节头 + 4 字节尾巴。 */
    private fun f13V5Digest(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray? {
        val variant = ivOf(querySm3, bodyMd5, ts) and 15
        val head: ByteArray = when (variant) {
            5 -> f13V5HeadMd5(querySm3, bodyMd5, ts)
            12 -> hashF13V5(querySm3, bodyMd5, ts).copyOfRange(0, 16)
            else -> return null
        }
        return Bytes.concat(head, f13V5Tail(head))
    }

    // ==================== xmxor（v5 版） ====================

    private fun xmxorV5(data: ByteArray, key: ByteArray): ByteArray {
        val encoded = IntArray(data.size)
        for (index in data.indices) {
            val at = (index * 4) and 28
            val d0 = key[at].toInt() and 0xFF
            val d1 = key[at + 1].toInt() and 0xFF
            val v = data[index].toInt() and 0xFF
            var d2 = (((v shl 4) or (v ushr 4)) and 0xFF) + d0
            d2 = (d2.inv() xor d1) and 0xFF
            d2 = (((d2 and 0xFF) shl 3) or ((d2 and 0xFF) ushr 5)) and 0xFF
            d2 = (d2 + d1) and 0xFF
            d2 = (d2 xor d0) and 0xFF
            encoded[data.size - index - 1] = d2.inv() and 0xFF
        }
        val last = (encoded[encoded.size - 1] xor encoded[encoded.size - 2])
        val first = encoded[0]
        encoded[0] = ((last.inv() and 0xFF) + first) and 0xFF
        encoded[1] = ((encoded[0] xor encoded[encoded.size - 1] xor 254) + encoded[1]) and 0xFF
        encoded[2] = (encoded[2] + (((last - first) xor ((((encoded[1] shl 3) or (encoded[1] ushr 5)) and 0xFF))) xor 2)) and 0xFF
        for (index in 0 until encoded.size - 4) {
            val temp = ((((encoded[index + 2] shl 3) or (encoded[index + 2] ushr 5)) and 0xFF) xor encoded[index + 1] xor (index + 3)) and 0xFF
            encoded[index + 3] = ((temp.inv() and 0xFF) + encoded[index + 3]) and 0xFF
        }
        encoded[encoded.size - 1] = encoded[encoded.size - 1] xor encoded[encoded.size - 2]
        var sum = 0
        for (index in 1 until encoded.size) sum += encoded[index]
        encoded[0] = ((encoded[0] xor encoded[1]) + sum) and 0xFF
        return ByteArray(encoded.size) { encoded[it].toByte() }
    }

    // ==================== AesV3 v5 ====================

    private class AesV3V5(key: ByteArray, timestamp: Int) {
        private val word = timestamp and 3
        private val box = C.unhex(C.V5_SBOX_HEX).copyOfRange(word * 256, (word + 1) * 256)
        private val con = V5Tables.CON[word]
        private val order = V5Tables.ORDER[word]
        private val initial = intArrayOf(0xbbb5de72.toInt(), 0xd4638d5b.toInt(), 0x92a5f73b.toInt(), 0x89f8a1c9.toInt())[word]
        private val keys: Array<IntArray>

        init {
            val expanded = Bytes.concat(le32(initial), le32(initial), le32(initial), le32(initial))
            val state = IntArray(48)
            val mixed = Bytes.xorCyclic(expanded, key)
            for (index in 0 until 16) state[index] = mixed[index].toInt() and 0xFF
            var rounds = 8
            for (index in 4 until 12) {
                val at = 4 * (index - 1)
                var a = state[at]
                var b = state[at + 1]
                var c = state[at + 2]
                var d = state[at + 3]
                if ((index and 3) == 0) {
                    // 对齐 JS：initial >> (rounds & 24) 是有符号右移；box 是 ByteArray，要 & 0xFF 才是 0..255
                    val t = ((initial shr (rounds and 24)) xor (box[b].toInt() and 0xFF)) and 0xFF
                    b = box[c].toInt() and 0xFF
                    c = box[d].toInt() and 0xFF
                    d = box[a].toInt() and 0xFF
                    a = t
                }
                rounds += 2
                state[at + 4] = a xor state[at - 12]
                state[at + 5] = b xor state[at - 11]
                state[at + 6] = c xor state[at - 10]
                state[at + 7] = d xor state[at - 9]
            }
            keys = Array(12) { i -> IntArray(4) { j -> state[i * 4 + j] and 0xFF } }
        }

        private fun block(value: ByteArray): ByteArray {
            val rows = Array(4) { i -> IntArray(4) { j -> value[i * 4 + j].toInt() and 0xFF } }
            fun addCon(offset: Int) {
                for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = rows[i][j] xor keys[offset + i][con[j]]
            }
            addCon(0)
            for (round in 1..2) {
                for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = box[rows[i][j]].toInt() and 0xFF
                val before = Array(4) { rows[it].copyOf() }
                for (i in 0 until 4) rows[i] = before[con[i]].copyOf()
                val flat = IntArray(16) { rows[it / 4][it % 4] }
                for (i in 0 until 16) rows[i / 4][i % 4] = flat[order[i]]
                if (round == 1) {
                    val old = Array(4) { rows[it].copyOf() }
                    for (i in 0 until 4) rows[i] = IntArray(4) { k -> old[i][con[k]] }
                    fun xt(x: Int) = ((x shl 1) xor (if ((x and 128) != 0) 0x1b else 0)) and 0xFF
                    for (i in 0 until 4) {
                        val t = rows[0][i] xor rows[1][i] xor rows[2][i] xor rows[3][i]
                        val u = rows[0][i]
                        rows[0][i] = rows[0][i] xor t xor xt(rows[0][i] xor rows[1][i])
                        rows[1][i] = rows[1][i] xor t xor xt(rows[1][i] xor rows[2][i])
                        rows[2][i] = rows[2][i] xor t xor xt(rows[2][i] xor rows[3][i])
                        rows[3][i] = rows[3][i] xor t xor xt(rows[3][i] xor u)
                    }
                }
                addCon(round * 4)
            }
            for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = rows[i][j] xor keys[4 + i][j]
            val out = ByteArray(16)
            for (i in 0 until 4) for (j in 0 until 4) out[i * 4 + j] = (rows[i][j] and 0xFF).toByte()
            return out
        }

        fun encrypt(source: ByteArray, iv: ByteArray): ByteArray {
            if (source.size < 248) throw IllegalArgumentException("AesV3 需要至少 248 字节，收到 ${source.size}")
            val plaintext = ByteArray(32)
            val wire = intArrayOf(6, 5, 3, 4, 2, 7, 1, 0)
            val compact = intArrayOf(1, 7, 3, 6, 2, 0, 4, 5)
            for (i in 0 until 31) {
                for (j in 0 until 8) {
                    plaintext[i] = (plaintext[i].toInt() or
                        ((((source[i * 8 + j].toInt() and 0xFF) ushr wire[j]) and 1) shl compact[j])).toByte()
                }
            }
            plaintext[31] = 1
            val first = block(Bytes.xorCyclic(plaintext.copyOfRange(0, 16), iv))
            val key = Bytes.concat(first, block(Bytes.xorCyclic(plaintext.copyOfRange(16, 32), first)))
            val out = source.copyOf()
            for (i in 0 until 31) {
                for (j in 0 until 8) {
                    val at = i * 8 + j
                    out[at] = (((out[at].toInt() and 0xFF) and (1 shl wire[j]).inv()) or
                        ((((key[i].toInt() and 0xFF) ushr compact[j]) and 1) shl wire[j])).toByte()
                }
            }
            return Bytes.concat(byteArrayOf(key[key.size - 1]), out)
        }
    }

    // ==================== helios v5 ====================

    private fun heliosV5(ts: Int): String {
        val random = Bytes.randomInt32()
        val digest = md5(Bytes.concat(le32(random), Bytes.utf8("8662")))
        val ascii = Bytes.latin1(Bytes.toHex(digest))
        val words = LongArray(4) { readU64Le(ascii, it * 8) }
        val table = mutableListOf(words[0])
        // 对齐 sign-v5.js：words[0]/[1] 依次成为 b0/b8，队列里剩 words[2]/[3]。
        var b0 = words[0]
        var b8 = words[1]
        val queue = ArrayDeque<Long>()
        queue.addLast(words[2]); queue.addLast(words[3])
        for (index in 0 until 34) {
            var x8 = rotr64(b8, 8) + b0
            x8 = x8 xor index.toLong()
            queue.addLast(x8)
            x8 = x8 xor rotr64(b0, 61)
            table.add(x8)
            b0 = x8
            b8 = queue.removeFirst()
        }
        val text = Bytes.utf8("$ts-${C.V5_LICENSE}-8662")
        val padding = 16 - (text.size % 16)
        val data = Bytes.concat(text, ByteArray(padding) { padding.toByte() })
        val out = mutableListOf(le32(random))
        var at = 0
        while (at < data.size) {
            var a = readU64Le(data, at)
            var b = readU64Le(data, at + 8)
            for (index in 0 until 34) {
                b = table[index] xor (a + rotr64(b, 8))
                a = b xor rotr64(a, 61)
            }
            val buf = ByteArray(16)
            writeU64Le(buf, 0, a)
            writeU64Le(buf, 8, b)
            out.add(buf)
            at += 16
        }
        return Bytes.base64(Bytes.concat(out))
    }

    // ==================== medusa v5 ====================

    /** 设备档案（跟随取流 query 的 values 表）。 */
    data class V5Who(
        val deviceId: String,
        val versionName: String,
        val osVersion: String,
        val channel: String,
        val deviceType: String,
        val deviceBrand: String,
    )

    private fun medusaV5(url: String, body: ByteArray, ts: Int, who: V5Who, field21: Int = 369): String {
        val query = Sm3.digest(Bytes.utf8(url.substring(url.indexOf('?') + 1)))
        val f13 = hashF13V5(query, md5(body), ts)
        val flags = C.unhex("4480000000000000")
        val version = who.versionName
        val brand = if (who.deviceBrand.isNotEmpty()) who.deviceBrand else "HONOR"
        val type = who.deviceType
        val envLaunch = 100 + Bytes.randomIntBound(21)
        val envPid = 10001 + Bytes.randomIntBound(2000)
        val deviceInfo = proto(listOf(
            f(1, 1, "sint"), f(2, 2, "sint"), f(3, "8662"), f(4, who.deviceId),
            f(5, deviceToken()), f(6, "!noperm!"),
            f(7, -888888, "sint"), f(8, -888888, "sint"), f(9, 3, "sint"), f(10, -888888, "sint"),
            f(11, "!notset!"), f(12, "Asia/Shanghai,8"), f(13, "zh_CN"), f(14, 4, "sint"),
            f(16, 0, "float"), f(17, 0, "float"), f(18, 0, "float"),
            f(19, 0, "float"), f(20, 0, "float"), f(21, 0, "float"),
            f(22, who.osVersion), f(23, 41, "sint"), f(24, 36, "sint"),
            f(25, processStarted, "sint"), f(26, processStarted, "sint"),
            f(27, processStarted, "sint"), f(28, System.currentTimeMillis(), "sint"),
            f(29, -1, "sint"), f(30, type), f(31, brand), f(32, type), f(33, type),
            f(34, brand), f(35, brand), f(36, brand), f(38, 31, "sint"),
        ))
        val env = proto(listOf(
            f(1, envLaunch, "sint"), f(2, 247235599, "sint"), f(3, 247235596, "sint"),
            f(5, 7, "sint"), f(6, "v04.10.03.04-bugfix"), f(7, envPid, "sint"),
            f(8, who.channel), f(12, deviceInfo, "message"),
            f(13, proto(listOf(f(1, ts, "sint"), f(2, -2, "sint"), f(4, 200, "sint"))), "message"),
            f(14, version),
        ))
        val message = proto(listOf(
            f(1, C.unhex(C.V5_MAGIC_HEX), "bytes"), f(2, 5, "sint"), f(3, Bytes.randomInt32(), "sint"),
            f(4, "8662"), f(5, who.deviceId), f(6, C.V5_LICENSE),
            f(7, version), f(8, "v04.10.03-ml-android"), f(9, 0x040a0300, "sint"),
            f(10, flags, "bytes"), f(12, ts, "sint"), f(13, f13, "bytes"), f(14, query.copyOfRange(0, 6), "bytes"),
            f(15, proto(listOf(f(1, 305, "sint"), f(2, 4, "sint"), f(3, 694367, "sint"), f(5, 1621072674, "sint"))), "message"),
            f(16, deviceToken()), f(17, ts, "sint"), f(20, "none"), f(21, field21, "sint"), f(23, env, "message"),
            f(24, """{"cmr":16777216,"cmr2":16777216,"un_h":11,"vpn":0,"kd":0,"dyn":"","do":1,"tk":true}"""),
        ))
        val nonce = Bytes.randomInt32()
        val key = C.unhex(C.V5_SIGN_KEY_HEX)
        val hash = Sm3.digest(Bytes.concat(key, le32(nonce), key))
        val high = (nonce ushr 16) and 0xFF
        val seed = le32((((high shl 11) or (nonce ushr 24)) xor (high ushr 5) xor high).inv())
        var transformed = Bytes.concat(flags, xmxorV5(message, hash)).reversedArray()
        for (index in transformed.indices) {
            transformed[index] = (transformed[index].toInt() xor seed[index.inv() and 3].toInt()).toByte()
        }
        val check = 0x18000001 or ((query[0].toInt() and 63) shl 14) or ((f13[0].toInt() and 63) shl 8)
        val packed = Bytes.concat(
            byteArrayOf(0xca.toByte()),
            le32(Bytes.randomInt32()),
            le32(check),
            transformed,
            byteArrayOf(((nonce ushr 16) and 0xFF).toByte(), ((nonce ushr 24) and 0xFF).toByte()),
        )
        val encrypted = AesV3V5(md5(key.copyOfRange(0, 16)), ts)
            .encrypt(packed, md5(key.copyOfRange(16, 32)))
        var prefix = Bytes.concat(le32(5), C.unhex(C.V5_MAGIC_HEX))
        val tsBytes = le32(ts)
        for (index in prefix.indices) prefix[index] = (prefix[index].toInt() xor tsBytes[index and 3].toInt()).toByte()
        return Bytes.base64(Bytes.concat(prefix,
            byteArrayOf((nonce and 0xFF).toByte(), ((nonce ushr 8) and 0xFF).toByte(), 0, 1), encrypted))
    }

    // ==================== 2026-12 当前版 v04.10.03 Medusa（对齐 openhongguo Go SDK） ====================

    private data class V5MedusaDevice(
        val appVersion: String, val model: String, val brand: String, val osVersion: String,
        val installMillis: Long, val storageGB: Float, val storageFreeGB: Float,
        val memoryGB: Float, val memoryFreeGB: Float,
    )

    private val medusaLaunchMillis: Long = System.currentTimeMillis()
    private val medusaProcessPid: Long = 3000L + ((System.nanoTime() and Long.MAX_VALUE) % 25000L)
    private val medusaProcessPpid: Long = 500L + (((System.nanoTime() and Long.MAX_VALUE) / 25000L) % 700L)
    private val medusaCounter = java.util.concurrent.atomic.AtomicLong(20L + ((System.nanoTime() and Long.MAX_VALUE) % 100L))
    private fun nextMedusaCount(): Long = medusaCounter.incrementAndGet()

    private fun medusaDeviceOf(query: String, deviceId: String): V5MedusaDevice? {
        val model = queryValueOf(query, "device_type")
        if (model.isEmpty()) return null
        val h = Bytes.sha256(Bytes.utf8("medusa-device\u0000$deviceId"))
        fun pick(i: Int, n: Long): Long {
            val at = i * 4
            val v = (h[at].toLong() and 0xFF) or ((h[at + 1].toLong() and 0xFF) shl 8) or
                ((h[at + 2].toLong() and 0xFF) shl 16) or ((h[at + 3].toLong() and 0xFF) shl 24)
            return v % n
        }
        val storage = floatArrayOf(106.83f, 108.57f, 229.36f, 233.91f, 487.62f)[pick(0, 5).toInt()] + pick(1, 400).toFloat() / 1000f
        val memory = floatArrayOf(5.37f, 7.42f, 11.18f, 15.07f)[pick(2, 4).toInt()] + pick(3, 90).toFloat() / 1000f
        val day = 24L * 60 * 60 * 1000
        val anchor = 1795440816000L
        return V5MedusaDevice(
            appVersion = queryValueOf(query, "version_name"),
            model = model,
            brand = queryValueOf(query, "device_brand"),
            osVersion = queryValueOf(query, "os_version"),
            installMillis = anchor - day - pick(4, 20 * day),
            storageGB = storage,
            storageFreeGB = storage * (0.25f + pick(5, 500).toFloat() / 1000f),
            memoryGB = memory,
            memoryFreeGB = 0.35f + pick(6, 900).toFloat() / 1000f,
        )
    }

    private fun queryValueOf(query: String, name: String): String {
        for (kv in query.split('&')) {
            val i = kv.indexOf('=')
            if (i <= 0) continue
            if (kv.substring(0, i) == name) {
                return try { java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8") } catch (_: Exception) { kv.substring(i + 1) }
            }
        }
        return ""
    }

    private fun medusaDeviceBlock(deviceId: String, d: V5MedusaDevice, launchMillis: Long, nowMillis: Long): ByteArray {
        val notSet = "!notset!"
        return proto(listOf(
            f(1, 1, "sint"), f(3, "8662"), f(4, deviceId), f(5, notSet), f(6, "!noperm!"),
            f(7, -888888, "sint"), f(8, -888888, "sint"), f(9, 2, "sint"), f(10, -888888, "sint"),
            f(11, notSet), f(12, "Asia/Shanghai,8"), f(13, "zh_CN"), f(14, 8, "sint"),
            f(16, d.storageGB, "float"), f(17, d.storageFreeGB, "float"), f(18, d.memoryGB, "float"),
            f(19, d.memoryFreeGB, "float"), f(20, d.storageGB * 2f, "float"), f(21, d.storageFreeGB * 2f, "float"),
            f(22, d.osVersion.ifEmpty { notSet }), f(23, 60, "sint"), f(24, 10, "sint"),
            f(25, d.installMillis, "sint"), f(26, launchMillis + 540, "sint"), f(27, d.installMillis, "sint"),
            f(28, nowMillis, "sint"), f(29, 1, "sint"),
            f(30, d.model.ifEmpty { notSet }), f(31, d.brand.ifEmpty { notSet }), f(32, notSet), f(33, notSet), f(34, notSet),
            f(35, d.brand.ifEmpty { notSet }), f(36, notSet), f(38, 3, "sint"), f(40, launchMillis, "sint"),
        ))
    }

    /**
     * 当前版（2026-12 抓包可用）x-medusa：真实设备布局 + status=369 + 全零 flags。
     * 旧的 emulator 布局/4480 flags 会被服务端回 200 空 body。这里是参考 Go SDK 的独立 Kotlin 移植。
     */
    private fun currentMedusaV5(url: String, body: ByteArray, ts: Int, deviceId: String): String {
        val query = url.substring(url.indexOf('?') + 1)
        val querySm3 = Sm3.digest(Bytes.utf8(query))
        val bodyMd5 = md5(body)
        val digest = f13V5Digest(querySm3, bodyMd5, ts) ?: throw IllegalStateException("不支持的 field13 变体")
        val device = medusaDeviceOf(query, deviceId) ?: throw IllegalStateException("medusa 缺少 device_type")
        val launch = medusaLaunchMillis
        val pid = medusaProcessPid
        val ppid = medusaProcessPpid
        val rndMessage = Bytes.randomInt32() and 0x7fffffff
        val rndKey = Bytes.randomInt32() and 0x7fffffff
        val rndPacked = Bytes.randomInt32() and 0x7fffffff
        val nowMillis = ts.toLong() * 1000 + (rndMessage % 1000)
        val uptime = maxOf(1L, ts.toLong() - launch / 1000)
        val version = device.appVersion.ifEmpty { "!notset!" }
        val counters = proto(listOf(f(1, nextMedusaCount(), "sint"), f(2, 5, "sint"), f(3, 694367, "sint"), f(5, 694367, "sint")))
        val deviceBlock = medusaDeviceBlock(deviceId, device, launch, nowMillis)
        val env = Bytes.concat(
            proto(listOf(f(1, uptime, "sint"), f(6, "v04.10.03.04-bugfix"), f(7, pid, "sint"), f(8, "xiaomi_8662_64"))),
            proto(listOf(f(12, deviceBlock, "message"))),
            byteArrayOf(((13 shl 3) or 2).toByte(), 0), // protoEmpty(13)
            proto(listOf(
                f(14, version), f(15, ppid, "sint"),
                f(18, ts.toLong() + 766353820L, "sint"), f(19, ts.toLong() + 16L, "sint"), f(20, ts.toLong() - 1072050540L, "sint"),
            )),
        )
        val json24 = """{"cmr":16777216,"cmr2":16777216,"un_h":2398682137,"vpn":0,"sts":27,"kd":0,"fkd":1963693275,"pd":1442983616,"lp":"2|520830913092|521433182354|2078052786766|1081701896","fl":"0|0|2523408538|2586339478|997724116|0|0|0|0|606600138","dyn":"","do":0,"tk":true}"""
        val nested15 = proto(listOf(f(1, 694367, "sint"), f(2, 694367, "sint"), f(3, 694367, "sint"), f(5, 694367, "sint")))
        val message = proto(listOf(
            f(1, C.unhex(C.V5_MAGIC_HEX), "bytes"), f(2, 5, "sint"), f(3, rndMessage, "sint"),
            f(4, "8662"), f(5, deviceId), f(6, C.V5_LICENSE), f(7, version),
            f(8, "v04.10.03-ml-android"), f(9, 0x040a0300, "sint"),
            f(10, ByteArray(8), "bytes"), f(12, ts, "sint"), f(13, digest, "bytes"),
            f(14, querySm3.copyOfRange(0, 6), "bytes"), f(15, nested15, "bytes"),
            f(17, ts, "sint"), f(20, "none"), f(21, 369, "sint"), f(23, env, "message"), f(24, json24),
        ))
        val key = C.unhex(C.V5_SIGN_KEY_HEX)
        val hash = Sm3.digest(Bytes.concat(key, le32(rndKey), key))
        val high = (rndKey ushr 16) and 0xFF
        val seed = le32((((high shl 11) or (rndKey ushr 24)) xor (high ushr 5) xor high).inv())
        var transformed = Bytes.concat(ByteArray(8), xmxorV5(message, hash)).reversedArray()
        for (index in transformed.indices) transformed[index] = (transformed[index].toInt() xor seed[index.inv() and 3].toInt()).toByte()
        val check = 0x18000001 or ((querySm3[0].toInt() and 63) shl 14) or ((digest[0].toInt() and 63) shl 8)
        val packed = Bytes.concat(
            byteArrayOf(0xca.toByte()), le32(rndPacked), le32(check), transformed,
            byteArrayOf(((rndKey ushr 16) and 0xFF).toByte(), ((rndKey ushr 24) and 0xFF).toByte()),
        )
        val encrypted = AesV3V5(md5(key.copyOfRange(0, 16)), ts).encrypt(packed, md5(key.copyOfRange(16, 32)))
        var prefix = Bytes.concat(le32(5), C.unhex(C.V5_MAGIC_HEX))
        val tsBytes = le32(ts)
        for (index in prefix.indices) prefix[index] = (prefix[index].toInt() xor tsBytes[index and 3].toInt()).toByte()
        return Bytes.base64(Bytes.concat(prefix, byteArrayOf((rndKey and 0xFF).toByte(), ((rndKey ushr 8) and 0xFF).toByte(), 0, 1), encrypted))
    }

    // ==================== 取流请求构造 ====================

    const val V5_HOST = "reading.snssdk.com"
    const val V5_PATH = "/novel/player/multi_video_model/preload/v1"
    const val V5_UA = "okhttp/4.12.0"

    /** JS encodeURIComponent 语义（签名对 query 字节级敏感，必须逐字节一致）。 */
    fun encodeValue(value: String): String {
        val sb = StringBuilder()
        for (b in Bytes.utf8(value)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            val keep = (c in 0x41..0x5A) || (c in 0x61..0x7A) || (c in 0x30..0x39) ||
                ch == '-' || ch == '_' || ch == '.' || ch == '!' || ch == '~' || ch == '*' || ch == "'".first() ||
                ch == '(' || ch == ')'
            if (keep) sb.append(ch) else sb.append('%').append("%02X".format(c))
        }
        return sb.toString()
    }

    class PlaybackRequest(val url: String, val body: ByteArray, val headers: Map<String, String>)

    /**
     * 构造当前可用的 v5 播放请求：POST https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/player/v1
     * 对齐 openhongguo 0.4.1 / v04.10.03 SDK：真实设备布局 x-medusa（field21=369）、x-helios、gzip body + x-ss-stub。
     * 旧版 reading.snssdk.com/preload 与 emulator 布局 medusa 现在一律 HTTP 200 空响应，故置换成新协议。
     */
    @Suppress("UNUSED_PARAMETER")
    fun buildPlaybackV5(vids: List<String>, identity: Identity, scene: String = "preload", level: Int = 2, field21: Int = 312): PlaybackRequest {
        val idsJson = vids.joinToString(",") { "\"$it\"" }
        val payload = """{"biz_param":{"detail_page_version":0,"device_level":1,"disable_digg_stat":false,"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"dr_scene":"player","mixed_video_id_map":{"1004":[$idsJson]}}"""
        val body = Bytes.gzip(Bytes.utf8(payload))
        val now = System.currentTimeMillis()
        val ts = (now / 1000).toInt()
        val pairs = LinkedHashMap<String, String>()
        pairs["device_platform"] = "android"; pairs["os"] = "android"; pairs["ssmix"] = "a"; pairs["_rticket"] = ""
        pairs["cdid"] = identity.cdid; pairs["channel"] = "xiaomi_8662_64"; pairs["aid"] = "8662"
        pairs["app_name"] = "novelread"; pairs["version_code"] = "74332"; pairs["version_name"] = "7.4.3.32"
        pairs["manifest_version_code"] = "74332"; pairs["update_version_code"] = "74332"
        pairs["resolution"] = "1200*2670"; pairs["dpi"] = "460"; pairs["device_type"] = "23127PN0CC"
        pairs["device_brand"] = "Xiaomi"; pairs["language"] = "zh"; pairs["os_api"] = "34"; pairs["os_version"] = "14"
        pairs["ac"] = "wifi"; pairs["host_abi"] = "arm64-v8a"; pairs["dragon_device_type"] = "phone"
        pairs["pv_player"] = "74332"; pairs["compliance_status"] = "0"; pairs["need_personal_recommend"] = "1"
        pairs["player_so_load"] = "1"; pairs["is_android_pad_screen"] = "0"
        pairs["iid"] = identity.iid; pairs["device_id"] = identity.deviceId

        var query = ""
        var ticket = now
        var hit = false
        for (offset in 0 until 1024) {
            ticket = now + offset
            pairs["_rticket"] = ticket.toString()
            query = pairs.entries.joinToString("&") { (k, v) -> "${encodeValue(k)}=${encodeValue(v)}" }
            val variant = ivOf(Sm3.digest(Bytes.utf8(query)), md5(body), ts) and 15
            if (variant == 5 || variant == 12) { hit = true; break }
        }
        if (!hit) throw IllegalStateException("无法生成 v5 播放签名（1024 次抖动未命中 field13 变体 5/12）")

        val url = "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/player/v1?$query"
        val ua = "com.phoenix.read/74332 (Linux; U; Android 14; zh_CN; 23127PN0CC; Build/UKQ1.230804.001; Cronet/TTNetVersion:8d40f833 2026-03-03 QuicVersion:21ac1950 2025-11-18)"
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = ua
        headers["Accept"] = "application/json; charset=utf-8,application/x-protobuf"
        headers["Content-Type"] = "application/json; charset=utf-8"
        headers["Content-Encoding"] = "gzip"
        headers["x-ss-dp"] = "8662"
        headers["lc"] = "101"
        headers["x-khronos"] = ts.toString()
        headers["x-helios"] = heliosV5(ts)
        headers["x-medusa"] = currentMedusaV5(url, body, ts, identity.deviceId)
        headers["x-xs-from-web"] = "0"
        headers["x-reading-request"] = "$ticket-${Bytes.randomInt32().toLong() and 0xFFFFFFFFL}"
        headers["x-ss-stub"] = Bytes.md5HexUpper(body)
        return PlaybackRequest(url = url, body = body, headers = headers)
    }
}