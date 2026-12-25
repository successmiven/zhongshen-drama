package com.zhongshen.hongguotv.core

/**
 * spade 解密：片源 URL 解密与 CENC 内容密钥派生。
 * 移植自 PC 版 src/main/core/spade.js。
 */
object Spade {
    private val SPADE_CONSTANTS = ProtocolConstants.unhex(ProtocolConstants.SPADE_CONSTANTS_HEX)

    private fun base64(value: String): ByteArray =
        Bytes.base64Decode(value.replace('-', '+').replace('_', '/'))

    private fun bitCount(value: Int): Int = Integer.bitCount(value)

    /** spade_a -> 16 字节内容密钥。 */
    fun deriveContentKey(spadeA: String): ByteArray {
        val raw = base64(spadeA)
        if (raw.size < 3) throw IllegalArgumentException("spade_a 过短")
        var len = raw.size - (raw[0].toInt() xor raw[1].toInt() xor raw[2].toInt()) + 47
        len = minOf(len, raw.size - 1)
        if (len < 33) throw IllegalArgumentException("spade_a 长度无效")
        val work = raw.copyOfRange(1, 1 + len)
        var a = 85
        var b = 246
        for (i in work.indices) {
            val old = work[i].toInt() and 0xFF
            val previous = if ((i and 1) != 0) a else b
            if ((i and 1) != 0) a = old else b = old
            work[i] = ((-21 - bitCount(i) + (previous xor old)) and 0xFF).toByte()
        }
        val hex = String(work, 1, 32, Charsets.ISO_8859_1)
        if (!Regex("^[0-9a-f]{32}$", RegexOption.IGNORE_CASE).matches(hex)) {
            throw IllegalArgumentException("App 视频密钥格式无效")
        }
        return ProtocolConstants.unhex(hex)
    }

    /** key_seed 加密的片源 URL -> 明文 URL。 */
    fun decryptSpadeUrl(value: String, seed: ByteArray): String {
        val encoded = value
        if (encoded.isEmpty()) return ""
        val raw = base64(encoded)
        if (raw.size < 5) throw IllegalArgumentException("spade URL 密文过短")
        if (raw[0].toInt() and 0xFF != 0xa8 || raw[2].toInt() and 0xFF != 0x01 || raw[3].toInt() and 0xFF != 0x00) {
            throw IllegalArgumentException("spade URL 头部格式不符")
        }
        val cipherLength = ((raw.size - 4) / 16) * 16
        if (cipherLength == 0) throw IllegalArgumentException("spade URL 没有完整密文块")
        val h1 = Bytes.sha512(seed)
        val h2 = Bytes.sha512(Bytes.concat(h1, SPADE_CONSTANTS))
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(h2.copyOfRange(0, 16), "AES"),
            javax.crypto.spec.IvParameterSpec(h2.copyOfRange(16, 32)),
        )
        var plaintext = cipher.doFinal(raw.copyOfRange(4, 4 + cipherLength))
        if (plaintext.isNotEmpty()) {
            val padding = plaintext[plaintext.size - 1].toInt() and 0xFF
            if (padding in 1..16 && padding <= plaintext.size) {
                plaintext = plaintext.copyOfRange(0, plaintext.size - padding)
            }
        }
        while (plaintext.isNotEmpty() && plaintext[plaintext.size - 1] == 0.toByte()) {
            plaintext = plaintext.copyOfRange(0, plaintext.size - 1)
        }
        return String(plaintext, Charsets.UTF_8)
    }
}