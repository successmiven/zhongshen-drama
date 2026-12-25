package com.zhongshen.hongguotv.core

/**
 * 红果 App 六头签名（x-gorgon / x-khronos / x-ladon / x-argus / x-helios / x-medusa）。
 * 移植自 PC 版 src/main/core/pure-sign.js，字节级对齐。
 */
object PureSign {
    private val C = ProtocolConstants

    private val md5 = Bytes::md5

    // ==================== hashF13 家族 ====================

    /** getIv：按字节奇偶交替混合的 32 位状态机。 */
    private fun getIv(iv: Int, data: ByteArray): Int {
        var value = iv
        for (i in data.indices) {
            val d = data[i].toInt() and 0xFF
            value = if ((i and 1) == 0) {
                (value ushr 4) xor value xor (value shl 6) xor d
            } else {
                ((value ushr 7) xor value xor (d or (value shl 12))).inv()
            }
        }
        return value
    }

    /** sumMd5：取前 12 字节的固定轮混淆，末位或 4 再异或 0x1000000。 */
    private fun sumMd5(data: ByteArray): Int {
        var check = 0x20220420
        for (i in 0 until 12) {
            val temp = if ((i and 1) == 0) (check ushr 3) xor check else (check ushr 5) xor check
            check = if ((i and 1) == 0) {
                (data[i].toInt() and 0xFF) xor (check shl 7)
            } else {
                (data[i].toInt() and 0xFF) or (check shl 11)
            }
            if ((i and 1) != 0) check = check.inv()
            check = check xor temp
        }
        return ((check or 4) xor 0x1000000)
    }

    private fun md5V3Step(kind: Int, a: Int, b: Int, c: Int, d: Int, m: Int, shift: Int, constant: Int): Int {
        val f: Int = when (kind) {
            0 -> (b and c) or (b.inv() and d)
            1 -> (b and d) or (c and d.inv())
            2 -> b xor c xor d
            else -> c xor (b or d.inv())
        }
        return b + rotl((a + f + m + constant), shift)
    }

    private val SHIFTS = arrayOf(
        intArrayOf(7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22),
        intArrayOf(5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20),
        intArrayOf(4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23),
        intArrayOf(6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21),
    )

    /** MD5 变体：固定轮常量表 + 消息编排表驱动的 64 轮压缩。 */
    private fun md5SumV3(message: ByteArray, countV2: Int, orders: ByteArray, countV1: Int): ByteArray {
        val sv = IntArray(C.BRANCH2_SV.size) { ror(C.BRANCH2_SV[it], countV1) }
        val start = intArrayOf(
            ror(0x79e0f2fb, countV2), ror(0xc8b52570.toInt(), countV2),
            ror(0xebc2f8cd.toInt(), countV2), ror(0x7c104d93, countV2),
        )
        val endCount = (countV2 + 6) and 0xFF
        val end = intArrayOf(
            ror(0x19be4866, endCount), ror(0xe85986b4.toInt(), endCount),
            ror(0xe19b326e.toInt(), endCount), ror(0x71d1d7d4, endCount),
        )
        val m = IntArray(16) { readLe32(message, it * 4) }
        var a = start[0]; var b = start[1]; var c = start[2]; var d = start[3]

        for (kind in 0 until 4) {
            val shifts = SHIFTS[kind]
            val offset = kind * 16
            for (i in 0 until 16) {
                val phase = i and 3
                val mm = m[orders[offset + i].toInt() and 0xFF]
                val cc = sv[offset + i]
                val next = when (phase) {
                    0 -> md5V3Step(kind, a, b, c, d, mm, shifts[i], cc)
                    1 -> md5V3Step(kind, d, a, b, c, mm, shifts[i], cc)
                    2 -> md5V3Step(kind, c, d, a, b, mm, shifts[i], cc)
                    else -> md5V3Step(kind, b, c, d, a, mm, shifts[i], cc)
                }
                when (phase) {
                    0 -> a = next
                    1 -> d = next
                    2 -> c = next
                    else -> b = next
                }
            }
        }
        val ret = ByteArray(16)
        putLe32(ret, 0, (start[0] + a) xor end[0])
        putLe32(ret, 4, (start[1] + b) xor end[1])
        putLe32(ret, 8, (start[2] + c) xor end[2])
        putLe32(ret, 12, (start[3] + d) xor end[3])
        return Bytes.concat(ret, le32(sumMd5(ret)))
    }

    private fun branch2F13(iv: Int, querySm3: ByteArray, bodyMd5: ByteArray, tsBytes: ByteArray, khronos: Int): ByteArray {
        val v = (iv and 13) * 86
        val ivV0 = ((v ushr 15) and 255) + ((v ushr 8) and 255)
        val n1: Int = intArrayOf(-1988037989, -346558785, -1310285349, -737788954, -386854426)[ivV0] // 0x8980f29b 等五常量
        val countV1 = (n1 + khronos + 1) and 0xFF
        val countV2 = n1 + khronos
        val shift = (countV2 + 5) and 7
        val seed = intArrayOf(0x84, 0x96, 0x77, 0x9d, 0xd4, 0x15, 0x0b, 0xf8)
        val pad = ByteArray(8) { (((seed[it] or (seed[it] shl 8)) ushr shift) and 0xFF).toByte() }
        val orders = C.unhex(C.BRANCH2_ORDERS_HEX).copyOfRange(ivV0 shl 6, (ivV0 + 1) shl 6)
        val input = Bytes.concat(querySm3, bodyMd5, tsBytes, pad, C.unhex("a0010000"))
        return md5SumV3(input, countV2, orders, countV1)
    }

    /** hashF13：按 iv 低 4 位选分支（0 为主分支，1 不被服务端接受，2 为备用变体）。 */
    fun hashF13(querySm3: ByteArray, bodyMd5: ByteArray, tsBytes: ByteArray, khronos: Int): ByteArray {
        val iv = getIv(getIv(getIv(0x20230928, querySm3), bodyMd5), tsBytes)
        val low = iv and 15
        val ivV0 = (low * 171) ushr 9
        val branch = low - ivV0 * 3
        if (branch == 2) return branch2F13(iv, querySm3, bodyMd5, tsBytes, khronos)
        if (branch != 0) {
            return Bytes.concat(
                querySm3.copyOfRange(0, 16), bodyMd5,
                le32(sumMd5(Bytes.concat(querySm3, bodyMd5))),
            )
        }

        val ivV1 = C.IV_V1_LIST[ivV0]
        val countV1 = (ivV1 + khronos + 1) and 0xFF
        val countV2 = ivV1 + khronos
        val tt = IntArray(C.TT02.size) { ror(C.TT02[it], countV1) }
        val n0 = (countV2 + 2) and 7
        val seed = intArrayOf(0xfa, 0x45, 0x61, 0xd7)
        val pad = ByteArray(4) { (((seed[it] or (seed[it] shl 8)) ushr n0) and 0xFF).toByte() }
        val data = Bytes.concat(querySm3, bodyMd5, tsBytes, pad, C.unhex("00000000000001a0"))

        val words = IntArray(data.size / 4 + 112 + 16)
        var diLen = 0
        var i = 0
        while (i + 3 < data.size) {
            words[diLen++] = readBe32(data, i)
            i += 4
        }
        // di0 每轮前进一格：参考实现里它是「上一轮的 di[i+1]」。
        var di0 = words[0]
        for (idx in 0 until 112) {
            val di1 = words[idx + 1]
            val di14 = words[idx + 14]
            val r1 = rotl(di1, 14) xor rotl(di1, 25) xor (di1 ushr 3)
            val r2 = rotl(di14, 13) xor rotl(di14, 15) xor (di14 ushr 10)
            words[diLen++] = di0 + words[idx + 9] + r1 + r2
            di0 = di1
        }

        val initRaw = intArrayOf(0x7aba4fc8, 0x67166507, 0x6403fa00, 0x340f512f,
            984304912, 3005047866.toInt(), 2874125293.toInt(), 2152413264.toInt())
        val init = IntArray(8) { ror(initRaw[it], countV2 and 31) }
        val chosenTable = arrayOf(
            intArrayOf(101, 5, 7, 6, 3, 2, 1, 0, 5, 4, 3),
            intArrayOf(96, 0, 6, 7, 5, 3, 2, 1, 5, 4, 4),
            intArrayOf(96, 7, 6, 2, 1, 4, 0, 5, 4, 3, 5),
            intArrayOf(99, 3, 6, 2, 4, 5, 1, 0, 0, 7, 6),
            intArrayOf(96, 0, 5, 6, 7, 3, 1, 2, 5, 4, 4),
            intArrayOf(100, 2, 0, 3, 5, 4, 6, 7, 2, 1, 5),
        )
        val chosen = chosenTable[ivV0]
        val d = init.copyOf()
        for (idx in 0 until chosen[0]) {
            val base = ivV1 + idx
            val n0v = words[base and 127]
            val n1 = ((d[chosen[3]] xor d[chosen[4]]) and d[chosen[1]]) xor d[chosen[3]]
            val n2 = rotl(d[chosen[1]], 26) xor rotl(d[chosen[1]], 21) xor rotl(d[chosen[1]], 7)
            val n4 = n0v + n1 + n2 + tt[base and 63] + d[chosen[5]]
            val n5 = rotl(d[chosen[2]], 30) xor rotl(d[chosen[2]], 19) xor rotl(d[chosen[2]], 10)
            val n6 = (d[chosen[2]] and d[chosen[6]]) or ((d[chosen[2]] or d[chosen[6]]) and d[chosen[7]])
            val n7 = n5 + n6
            val old = d[chosen[9]]
            // 末元素移到队首（循环右移一格）
            val last = d[7]
            for (k in 7 downTo 1) d[k] = d[k - 1]
            d[0] = last
            d[chosen[10]] = n7 + n4
            d[chosen[8]] = old + n4
        }
        val ret = ByteArray(32)
        for (idx in 0 until 8) putBe32(ret, idx * 4, d[idx] + init[idx])
        val folded = ByteArray(16) { (ret[it].toInt() xor ret[it + 16].toInt()).toByte() }
        return Bytes.concat(folded, le32(sumMd5(folded)))
    }

    // ==================== x-gorgon ====================

    /** RC4 变体（KSA 只赋值不交换，PRGA 异或 s[(y+y)&255]）。 */
    private fun rc4Gorgon(data: ByteArray, key: IntArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + key[i % key.size]) and 0xFF
            s[i] = s[j]
        }
        val out = ByteArray(data.size)
        var ci = 0
        j = 0
        for (k in data.indices) {
            ci += 1
            val x = s[ci]
            j += x
            val y = s[j and 255]
            s[ci] = y
            out[k] = (data[k].toInt() xor s[(y + y) and 255]).toByte()
        }
        return out
    }

    private fun xGorgon(query: String, body: ByteArray?, timestamp: Int, random: Int): String {
        val q4 = md5(Bytes.utf8(query)).copyOfRange(0, 4)
        val b4 = if (body != null && body.isNotEmpty()) md5(body).copyOfRange(0, 4) else ByteArray(4)
        val sdk = le32(67503104)
        val input = Bytes.concat(q4, b4, ByteArray(4), sdk, be32(timestamp))
        val key = intArrayOf(0x4a, 0x40, 0x16, (random ushr 8) and 0xFF, 0x47, 0x6c, 0x01, random and 0xFF)
        val out = rc4Gorgon(input, key).copyOf()
        for (i in out.indices) {
            val value = rotl8(out[i].toInt() and 0xFF)
            val next = if (i + 1 < out.size) out[i + 1].toInt() and 0xFF else out[0].toInt() and 0xFF
            out[i] = ((reverseBits8((next xor value) and 0xFF) xor 20).inv() and 0xFF).toByte()
        }
        return Bytes.toHex(Bytes.concat(C.unhex("8404"),
            byteArrayOf((random and 0xFF).toByte(), ((random ushr 8) and 0xFF).toByte(), 0x40, 0x01), out))
    }

    // ==================== AesV3（medusa 内置的 AES 变体，v3 版） ====================

    private val sboxBytes: ByteArray by lazy { Bytes.base64Decode(C.SBOX_B64) }

    /** 越界读返回 0（对齐 JS undefined 语义）。 */
    private fun aesSrc(data: ByteArray, idx: Int): Int =
        if (idx in data.indices) data[idx].toInt() and 0xFF else 0

    private fun aesPut(out: ByteArray, idx: Int, value: Int) {
        if (idx in out.indices) out[idx] = (value and 0xFF).toByte()
    }

    private fun aesXt(x: Int): Int = ((x shl 1) xor (if ((x and 128) != 0) 0x1b else 0)) and 0xFF

    private class AesV3V3(key: ByteArray, khronos: Int) {
        private val wordSize = khronos and 3
        private val box = sboxBytes.copyOfRange(wordSize * 256, (wordSize + 1) * 256)
        private val con2 = C.AES_CON2_TABLE[wordSize]
        private val order = C.AES_ORDER_TABLE[wordSize]
        private val keys: Array<IntArray>

        init {
            val init = intArrayOf(0xca025ddc.toInt(), 0x823dc546.toInt(), 0xc9420583.toInt(), 0xc298225f.toInt())[wordSize]
            val initial = ByteArray(16)
            for (i in 0 until 4) putLe32(initial, i * 4, init)
            val mk = Bytes.xorCyclic(initial, key)
            val expanded = Bytes.concat(mk, ByteArray(32))
            var rounds = 8
            for (i in 4 until 12) {
                val at = 4 * (i - 1)
                var a = expanded[at].toInt() and 0xFF
                var b = expanded[at + 1].toInt() and 0xFF
                var c = expanded[at + 2].toInt() and 0xFF
                var d = expanded[at + 3].toInt() and 0xFF
                if ((i and 3) == 0) {
                    val t = ((init ushr (rounds and 24)) xor (box[b].toInt() and 0xFF)) and 0xFF
                    b = box[c].toInt() and 0xFF
                    c = box[d].toInt() and 0xFF
                    d = box[a].toInt() and 0xFF
                    a = t
                }
                rounds += 2
                expanded[at + 4] = (a xor (expanded[at - 12].toInt() and 0xFF)).toByte()
                expanded[at + 5] = (b xor (expanded[at - 11].toInt() and 0xFF)).toByte()
                expanded[at + 6] = (c xor (expanded[at - 10].toInt() and 0xFF)).toByte()
                expanded[at + 7] = (d xor (expanded[at - 9].toInt() and 0xFF)).toByte()
            }
            keys = Array(12) { i -> IntArray(4) { j -> expanded[i * 4 + j].toInt() and 0xFF } }
        }

        private fun subKeys(from: Int): Array<IntArray> = Array(4) { i -> keys[from + i].copyOf() }

        private fun block(value: ByteArray): ByteArray {
            val rows = Array(4) { i -> IntArray(4) { j -> value[i * 4 + j].toInt() and 0xFF } }
            // addCon(rows, k0)
            val k0 = subKeys(0)
            for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = rows[i][j] xor k0[i][con2[j]]
            // 与 JS 版 AesV3.block 对齐：只做 i=1、2 两轮（i=3 是移植时多出来的一轮，会让 x-medusa 整体失效）
            for (i in 1..2) {
                // sub：先过 S 盒，再按 con2 换行
                for (a2 in 0 until 4) for (j in 0 until 4) rows[a2][j] = box[rows[a2][j]].toInt() and 0xFF
                val old = Array(4) { rows[it].copyOf() }
                for (a2 in 0 until 4) rows[a2] = old[con2[a2]]
                // shift：按 order 重排
                val flat = IntArray(16) { rows[it / 4][it % 4] }
                for (a2 in 0 until 4) for (j in 0 until 4) rows[a2][j] = flat[order[a2 * 4 + j]] and 0xFF
                if (i == 1) {
                    // shiftCon + mix
                    val old2 = Array(4) { rows[it].copyOf() }
                    for (a2 in 0 until 4) for (j in 0 until 4) rows[a2][j] = old2[a2][con2[j]]
                    for (j in 0 until 4) {
                        val t = rows[0][j] xor rows[1][j] xor rows[2][j] xor rows[3][j]
                        val u = rows[0][j]
                        rows[0][j] = rows[0][j] xor t xor aesXt(rows[0][j] xor rows[1][j])
                        rows[1][j] = rows[1][j] xor t xor aesXt(rows[1][j] xor rows[2][j])
                        rows[2][j] = rows[2][j] xor t xor aesXt(rows[2][j] xor rows[3][j])
                        rows[3][j] = rows[3][j] xor t xor aesXt(rows[3][j] xor u)
                    }
                }
                if (i < 3) {
                    val ks = subKeys(i * 4)
                    for (a2 in 0 until 4) for (j in 0 until 4) rows[a2][j] = rows[a2][j] xor ks[a2][con2[j]]
                }
            }
            // add(rows, subKeys(4))
            val kf = subKeys(4)
            for (i in 0 until 4) for (j in 0 until 4) rows[i][j] = rows[i][j] xor kf[i][j]
            val out = ByteArray(16)
            for (i in 0 until 4) for (j in 0 until 4) out[i * 4 + j] = (rows[i][j] and 0xFF).toByte()
            return out
        }

        /** 加密：明文具化到 32 字节 -> CBC 两轮 -> 按 key 逐位回填源数据，末尾缀 key 末字节。 */
        fun encrypt(data: ByteArray, iv: ByteArray): ByteArray {
            val plaintext = ByteArray(32)
            for (i in 0 until 31) {
                val at = i * 8
                val n0 = (aesSrc(data, at) ushr 4) and 2
                val n1 = n0 or (aesSrc(data, at + 1) and 64)
                val n2 = n1 or ((aesSrc(data, at + 2) ushr 2) and 1)
                val n3 = n2 or ((aesSrc(data, at + 3) shl 3) and 128)
                val n4 = n3 or ((aesSrc(data, at + 4) ushr 1) and 4)
                val n5 = n4 or ((aesSrc(data, at + 5) shl 3) and 16)
                // 对齐 JS：(aesSrc(data, at + 6) << 5) & 32（这里必须是左移 5，不是右移）
                val n6 = n5 or ((aesSrc(data, at + 6) shl 5) and 32)
                plaintext[i] = (n6 or ((aesSrc(data, at + 7) ushr 4) and 8)).toByte()
            }
            plaintext[31] = 1
            val blocks = mutableListOf<ByteArray>()
            var previous = iv.copyOf()
            var i = 0
            while (i < 32) {
                val value = block(Bytes.xorCyclic(plaintext.copyOfRange(i, i + 16), previous))
                blocks.add(value)
                previous = value
                i += 16
            }
            val key = Bytes.concat(blocks)
            val out = data.copyOf()
            for (idx in 0 until 31) {
                val at = idx * 8
                val k = key[idx].toInt() and 0xFF
                aesPut(out, at, (aesSrc(out, at) and 0xdf) or ((k shl 4) and 32))
                aesPut(out, at + 1, (aesSrc(out, at + 1) and 0xbf) or (k and 64))
                aesPut(out, at + 2, (aesSrc(out, at + 2) and 0xfb) or ((k shl 2) and 4))
                aesPut(out, at + 3, (aesSrc(out, at + 3) and 0xef) or ((k ushr 3) and 16))
                aesPut(out, at + 4, (aesSrc(out, at + 4) and 0xf7) or ((k + k) and 8))
                aesPut(out, at + 5, (aesSrc(out, at + 5) and 0xfd) or ((k ushr 3) and 2))
                aesPut(out, at + 6, (aesSrc(out, at + 6) and 0xfe) or ((k ushr 5) and 1))
                aesPut(out, at + 7, (aesSrc(out, at + 7) and 0x7f) or ((k shl 4) and 128))
            }
            return Bytes.concat(byteArrayOf(key[key.size - 1]), out)
        }
    }

    // ==================== xmxor / keyHash / medusa / helios ====================

    /** xmxor：按 key 表逐字节混淆 + 三段尾部修正。 */
    private fun xmxor(data: ByteArray, key: ByteArray): ByteArray {
        val encoded = ByteArray(data.size)
        for (i in data.indices) {
            val at = (i * 4) and 28
            val d0 = key[at].toInt() and 0xFF
            val d1 = key[at + 1].toInt() and 0xFF
            var d2 = rotl8(data[i].toInt() and 0xFF) + d0
            d2 = d2.inv() xor d1
            d2 = rotl8_3(d2 and 0xFF)
            d2 = (d2 + d1) and 0xFF
            d2 = (d2 xor d0) and 0xFF
            encoded[data.size - i - 1] = d2.inv().toByte()
        }
        val last = (encoded[encoded.size - 1].toInt() xor encoded[encoded.size - 2].toInt()) and 0xFF
        val first = encoded[0].toInt() and 0xFF
        encoded[0] = ((last.inv() and 0xFF) + first).toByte()
        encoded[1] = ((encoded[0].toInt() xor encoded[encoded.size - 1].toInt() xor 254) + encoded[1].toInt()).toByte()
        encoded[2] = (encoded[2].toInt() + ((((last - first) xor rotl8_3(encoded[1].toInt() and 0xFF)) xor 2))).toByte()
        for (i in 0 until encoded.size - 4) {
            val temp = (rotl8_3(encoded[i + 2].toInt() and 0xFF) xor encoded[i + 1].toInt() xor (i + 3))
            encoded[i + 3] = ((temp.inv() and 0xFF) + encoded[i + 3].toInt()).toByte()
        }
        encoded[encoded.size - 1] = (encoded[encoded.size - 1].toInt() xor encoded[encoded.size - 2].toInt()).toByte()
        var sum = 0
        for (i in 0 until encoded.size - 1) sum += encoded[i + 1].toInt() and 0xFF
        encoded[0] = ((encoded[0].toInt() xor encoded[1].toInt()) + sum).toByte()
        return encoded
    }

    /** keyHash：signKey || le32(random) || signKey 的 SM3，附一个由 random 派生的 4 字节种子。 */
    private fun keyHash(signKey: ByteArray, random: Int): Pair<ByteArray, ByteArray> {
        val hash = Sm3.digest(Bytes.concat(signKey, le32(random), signKey))
        val d1 = (random ushr 16) and 0xFF
        var d2 = (((d1 shl 11) or (random ushr 24)) xor (d1 ushr 5) xor d1)
        d2 = d2.inv()
        return hash to le32(d2)
    }

    private val processNonce: String by lazy {
        Bytes.base64(Bytes.randomBytes(18)).replace('+', '-').replace('/', '_').trimEnd('=')
    }
    private val processStarted: Long = System.currentTimeMillis()

    private fun deviceProto(deviceId: String, version: String): ByteArray = proto(listOf(
        f(1, 1, "sint"), f(2, 2, "sint"), f(3, "8662"), f(4, deviceId),
        f(5, processNonce), f(6, "!noperm!"), f(7, -888888, "sint"), f(8, -888888, "sint"),
        f(9, 3, "sint"), f(10, -888888, "sint"), f(11, "!notset!"),
        f(12, "Asia/Shanghai,8"), f(13, "zh_CN"), f(14, 4, "sint"),
        f(16, 0, "float"), f(17, 0, "float"), f(18, 0, "float"), f(19, 0, "float"),
        f(20, 0, "float"), f(21, 0, "float"), f(22, "16"), f(23, 41, "sint"),
        f(24, 36, "sint"), f(25, processStarted, "sint"), f(26, processStarted, "sint"),
        f(27, processStarted, "sint"), f(28, processStarted, "sint"), f(29, -1, "sint"),
        f(30, "25053RT47C"), f(31, "Redmi"), f(32, "25053RT47C"), f(33, "25053RT47C"),
        f(34, "Xiaomi"), f(35, "Redmi"), f(36, "Redmi"), f(38, 31, "sint"),
    ))

    /** 构造 x-medusa（v3）。 */
    private fun buildMedusa(url: String, body: ByteArray?, khronos: Int, deviceId: String, version: String): String {
        val bodyMd5 = if (body != null && body.isNotEmpty()) md5(body) else ByteArray(16)
        val query = queryOf(url)
        val querySm3 = Sm3.digest(Bytes.utf8(query))
        val ts = le32(khronos)
        val queryBodyTs = hashF13(querySm3, bodyMd5, ts, khronos)

        val messageRand = Bytes.randomBytes(4)
        // 对齐 JS 的 readLe32(...) >>> 0：这是一个无符号 32 位数，最高位为 1 时不能按负数做 zigzag
        val messageRandU = readLe32(messageRand, 0).toLong() and 0xFFFFFFFFL
        val envLaunch = 100 + Bytes.randomIntBound(21)
        val envPid = 10001 + Bytes.randomIntBound(2000)
        val env = proto(listOf(
            f(1, envLaunch, "sint"), f(2, 146331399, "sint"), f(3, 146331396, "sint"),
            f(5, 7, "sint"), f(6, "v04.06.04.03-bugfix"), f(7, envPid, "sint"),
            f(12, deviceProto(deviceId, version), "message"),
            f(13, proto(listOf(
                f(1, System.currentTimeMillis() / 1000, "sint"),
                f(2, -2, "sint"), f(4, 200, "sint"))), "message"),
            f(14, version),
        ))
        val queryHash = Sm3.digest(Bytes.concat(Bytes.utf8(query), bodyMd5, Bytes.utf8("none")))

        val nested = proto(listOf(
            f(1, 111, "sint"), f(2, 10, "sint"), f(3, 694367, "sint"), f(5, 586952199, "sint"),
        ))
        val message = proto(listOf(
            f(1, C.unhex(C.MEDUSA_MAGIC16_HEX), "bytes"), f(2, 3, "sint"), f(3, messageRandU, "sint"),
            f(4, "8662"), f(5, deviceId), f(6, "1588093228"), f(7, version),
            f(8, "v04.06.04-ml-android"), f(9, 67503104, "sint"),
            f(10, C.unhex(C.MEDUSA_MAGIC8_HEX), "bytes"), f(12, khronos, "sint"),
            f(13, queryBodyTs, "bytes"), f(14, querySm3.copyOfRange(0, 6), "bytes"),
            f(15, nested, "message"), f(16, processNonce), f(17, khronos, "sint"),
            f(19, queryHash, "bytes"), f(20, "none"), f(21, 312, "sint"),
            f(23, env, "message"),
            f(24, """{"cmr":16777216,"cmr2":16777216,"un_h":1879194040,"vpn":0,"kd":0,"fkd":3672518972,"pd":-1872573247,"dyn":"","do":0,"tk":true}"""),
        ))

        val random = Bytes.randomInt32()
        val hs = keyHash(C.unhex(C.MEDUSA_SIGN_KEY_HEX), random)
        val hash = hs.first
        val seed = hs.second
        var transformed = xmxor(message, hash)
        transformed = Bytes.concat(C.unhex(C.MEDUSA_MAGIC8_HEX), transformed)
        // 整体逆序
        transformed = transformed.reversedArray()
        for (i in transformed.indices) {
            transformed[i] = (transformed[i].toInt() xor seed[i.inv() and 3].toInt()).toByte()
        }
        val check = 0x18000001 or ((querySm3[0].toInt() and 63) shl 14) or ((queryBodyTs[0].toInt() and 63) shl 8)
        val xmRand = Bytes.randomInt32()
        val packed = Bytes.concat(
            byteArrayOf(0x35), le32(xmRand), le32(check), transformed,
            byteArrayOf(((random ushr 16) and 0xFF).toByte(), ((random ushr 24) and 0xFF).toByte()),
        )
        val encrypted = AesV3V3(C.unhex(C.MEDUSA_AES_KEY_HEX), khronos)
            .encrypt(packed, C.unhex(C.MEDUSA_AES_IV_HEX))
        val versionBytes = C.unhex("03000000f7e85ffad7d7dc3bd62ac87057cf6118")
        val prefix = ByteArray(20)
        for (i in 0 until 20 step 4) {
            putLe32(prefix, i, readLe32(versionBytes, i) xor khronos)
        }
        return Bytes.base64(Bytes.concat(prefix,
            byteArrayOf((random and 0xFF).toByte(), ((random ushr 8) and 0xFF).toByte(), 0, 1), encrypted))
    }

    // ==================== helios ====================

    private fun heliosWords(khronos: Int, random: Int): Pair<String, LongArray> {
        val digest = md5(Bytes.concat(le32(random), Bytes.utf8("8662")))
        val hex = Bytes.toHex(digest)
        val ascii = Bytes.latin1(hex)
        val words = LongArray(4) { readU64Le(ascii, it * 8) }

        // 双端队列：b8 始终取「最早入队未消费」的元素。
        val queue = ArrayDeque<Long>()
        queue.addLast(words[2]); queue.addLast(words[3])
        var b0 = words[0]
        var b8 = words[1]
        val table = LongArray(35)
        table[0] = words[0]
        for (i in 0 until 34) {
            var x8 = rotr64(b8, 8) + b0
            x8 = x8 xor i.toLong()
            queue.addLast(x8)
            x8 = x8 xor rotr64(b0, 61)
            table[i + 1] = x8
            b0 = x8
            b8 = queue.removeFirst()
        }
        return hex to table
    }

    /** helios：md5 ASCII 化 -> 64 位字表 -> 34 轮扩展 -> 分组类 Feistel。 */
    private fun helios(khronos: Int): String = heliosWith(khronos, Bytes.randomInt32())

    private fun heliosWith(khronos: Int, random: Int): String {
        val (_, table) = heliosWords(khronos, random)
        val tb = Bytes.utf8("$khronos-1588093228-8662")
        val padLen = ((tb.size + 1 + 15) / 16) * 16
        val pad = ByteArray(padLen)
        val fill = (16 - (tb.size % 16)) and 0xFF
        tb.copyInto(pad)
        for (i in tb.size until padLen) pad[i] = fill.toByte()

        val output = mutableListOf<ByteArray>()
        var at = 0
        while (at < pad.size) {
            var a = readU64Le(pad, at)
            var b = readU64Le(pad, at + 8)
            for (i in 0 until 34) {
                b = table[i] xor (a + rotr64(b, 8))
                a = b xor rotr64(a, 61)
            }
            val block = ByteArray(16)
            writeU64Le(block, 0, a)
            writeU64Le(block, 8, b)
            output.add(block)
            at += 16
        }
        return Bytes.base64(Bytes.concat(le32(random), Bytes.concat(output)))
    }

    // ==================== 分支判定与入口 ====================

    fun queryOf(url: String): String {
        val i = url.indexOf('?')
        return if (i < 0) "" else url.substring(i + 1)
    }

    /** 与 hashF13 相同的分支计算；branch==1 时服务端不认，调用方应抖动 _rticket 避开。 */
    fun branchOf(url: String, body: ByteArray?, khronos: Int): Int {
        val bodyMd5 = if (body != null && body.isNotEmpty()) md5(body) else ByteArray(16)
        val q = Sm3.digest(Bytes.utf8(queryOf(url)))
        val iv = getIv(getIv(getIv(0x20230928, q), bodyMd5), le32(khronos))
        val low = iv and 15
        return low - ((low * 171) ushr 9) * 3
    }

    private fun paramOf(query: String, key: String, fallback: String): String {
        for (kv in query.split('&')) {
            val eq = kv.indexOf('=')
            if (eq <= 0) continue
            if (kv.substring(0, eq) == key) {
                val v = kv.substring(eq + 1)
                if (v.isNotEmpty()) return v
            }
        }
        return fallback
    }

    /** 计算一组签名头（键名即请求头名）。url 必须与最终发出的请求完全一致。 */
    fun sign(url: String, body: ByteArray?, khronos: Int? = null): Map<String, String> {
        val ts = khronos ?: (System.currentTimeMillis() / 1000).toInt()
        val gorgonRandom = Bytes.randomIntBound(65536)
        val query = queryOf(url)
        return mapOf(
            "x-gorgon" to xGorgon(query, body, ts, gorgonRandom),
            "x-khronos" to ts.toString(),
            "x-ladon" to Bytes.base64(be32(ts)),
            "x-argus" to Bytes.base64(le32(ts)),
            "x-helios" to helios(ts),
            "x-medusa" to buildMedusa(url, body, ts,
                paramOf(query, "device_id", "0"),
                paramOf(query, "version_name", "7.1.3.32")),
        )
    }

    /** 仅供自检：用 query/body 明文跑一次 hashF13，返回十六进制。 */
    fun hashF13Hex(queryText: String, bodyText: String, khronos: Int): String =
        Bytes.toHex(hashF13(Sm3.digest(Bytes.utf8(queryText)), md5(Bytes.utf8(bodyText)), le32(khronos), khronos))
}