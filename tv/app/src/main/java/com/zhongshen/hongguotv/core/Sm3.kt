package com.zhongshen.hongguotv.core

/** SM3 杂凑（GB/T 32905-2016），移植自 PC 版 src/main/core/sm3.js。 */
object Sm3 {
    private val IV = intArrayOf(
        0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600.toInt(),
        0xa96f30bc.toInt(), 0x163138aa, 0xe38dee4d.toInt(), 0xb0fb0e4e.toInt(),
    )

    private fun p0(x: Int): Int = x xor rotl(x, 9) xor rotl(x, 17)
    private fun p1(x: Int): Int = x xor rotl(x, 15) xor rotl(x, 23)

    private fun compress(v: IntArray, block: ByteArray, off: Int) {
        val w = IntArray(68)
        for (i in 0 until 16) w[i] = readBe32(block, off + i * 4)
        for (j in 16 until 68) {
            w[j] = p1(w[j - 16] xor w[j - 9] xor rotl(w[j - 3], 15)) xor rotl(w[j - 13], 7) xor w[j - 6]
        }
        val w1 = IntArray(64) { w[it] xor w[it + 4] }

        var a = v[0]; var b = v[1]; var c = v[2]; var d = v[3]
        var e = v[4]; var fg = v[5]; var g = v[6]; var h = v[7]
        for (j in 0 until 64) {
            val tj = if (j < 16) 0x79cc4519 else 0x7a879d8a
            val ss1 = rotl((rotl(a, 12) + e + rotl(tj, j)), 7)
            val ss2 = ss1 xor rotl(a, 12)
            val ff = if (j < 16) (a xor b xor c) else ((a and b) or (a and c) or (b and c))
            val gg = if (j < 16) (e xor fg xor g) else ((e and fg) or (e.inv() and g))
            val tt1 = ff + d + ss2 + w1[j]
            val tt2 = gg + h + ss1 + w[j]
            d = c
            c = rotl(b, 9)
            b = a
            a = tt1
            h = g
            g = rotl(fg, 19)
            fg = e
            e = p0(tt2)
        }
        v[0] = a xor v[0]; v[1] = b xor v[1]; v[2] = c xor v[2]; v[3] = d xor v[3]
        v[4] = e xor v[4]; v[5] = fg xor v[5]; v[6] = g xor v[6]; v[7] = h xor v[7]
    }

    fun digest(input: ByteArray): ByteArray {
        val padLength = (input.size + 9 + 63) and -64 // (n+9+63) & ~63
        val padded = ByteArray(padLength)
        System.arraycopy(input, 0, padded, 0, input.size)
        padded[input.size] = 0x80.toByte()
        // 末尾 8 字节大端 bit 长度
        val bitLen = input.size.toLong() * 8
        for (i in 0 until 8) padded[padLength - 8 + i] = ((bitLen ushr ((7 - i) * 8)) and 0xFF).toByte()

        val v = IV.copyOf()
        var off = 0
        while (off < padLength) {
            compress(v, padded, off)
            off += 64
        }
        val out = ByteArray(32)
        for (i in 0 until 8) putBe32(out, i * 4, v[i])
        return out
    }

    fun digest(text: String): ByteArray = digest(Bytes.utf8(text))
}