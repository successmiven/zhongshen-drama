package com.zhongshen.hongguotv.core

/**
 * 弹幕接口签名（X-Gorgon / X-Argus / X-Ladon 变体）。
 * 逐行对照移植自 PC 版 src/main/core/danmaku-sign.js。
 * 注意：X-Gorgon 的密钥调度是 box[i] = box[j] 赋值而非交换，上游就是这种写法，不要“修正”。
 */
object DanmakuSign {
    private val md5 = Bytes::md5
    private val varint = ProtoBuf::varint

    const val NONCE_BYTES = 11

    private fun rotl8N(x: Int, n: Int): Int {
        val v = x and 0xFF
        val s = n and 7
        return ((v shl s) or (v ushr ((8 - s) and 7))) and 0xFF
    }

    private fun reverse8(x: Int): Int {
        var v = x and 0xFF
        v = ((v and 0xF0) ushr 4) or ((v and 0x0F) shl 4)
        v = ((v and 0xCC) ushr 2) or ((v and 0x33) shl 2)
        v = ((v and 0xAA) ushr 1) or ((v and 0x55) shl 1)
        return v and 0xFF
    }

    private fun pad(data: ByteArray): ByteArray {
        val padding = 16 - (data.size % 16)
        return Bytes.concat(data, ByteArray(padding) { padding.toByte() })
    }

    private fun u64le(buf: ByteArray, off: Int = 0): Long = readU64Le(buf, off)

    fun newDeviceId(): String {
        val raw = readU64Le(Bytes.randomBytes(8), 0)
        return (1000000000000000000L + (raw % 8000000000000000000L)).toString()
    }

    /** 基础参数表（顺序与 JS 对象字面量一致）。 */
    private fun baseParams(deviceId: String, installId: String): LinkedHashMap<String, String> = linkedMapOf(
        "aid" to "8662",
        "app_name" to "novelread",
        "version_code" to "73532",
        "version_name" to "7.3.5.32",
        "manifest_version_code" to "73532",
        "update_version_code" to "73532",
        "channel" to "update_64",
        "device_platform" to "android",
        "os" to "android",
        "ssmix" to "a",
        "device_type" to "25053RT47C",
        "device_brand" to "Redmi",
        "language" to "zh",
        "os_api" to "36",
        "os_version" to "16",
        "resolution" to "1280*2772",
        "dpi" to "520",
        "ac" to "wifi",
        "device_id" to deviceId,
        "iid" to installId,
    )

    /** JS encodeURIComponent + !'()* 额外转义 + %20→+。 */
    private fun quotePlus(value: String): String {
        val sb = StringBuilder()
        for (b in Bytes.utf8(value)) {
            val c = b.toInt() and 0xFF
            val keep = (c in 0x41..0x5A) || (c in 0x61..0x7A) || (c in 0x30..0x39) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (keep) sb.append(c.toChar()) else sb.append('%').append("%02X".format(c))
        }
        return sb.toString().replace("!", "%21").replace("'", "%27")
            .replace("(", "%28").replace(")", "%29").replace("*", "%2A")
            .replace("%20", "+")
    }

    fun buildQuery(stampMs: Long, deviceId: String, installId: String): String {
        val params = baseParams(deviceId, installId)
        params["_rticket"] = stampMs.toString()
        return params.entries.sortedBy { it.key }
            .joinToString("&") { (k, v) -> "${quotePlus(k)}=${quotePlus(v)}" }
    }

    fun commentXGorgon(rawQuery: String, stamp: Long, nonce: ByteArray): String {
        val head2 = ((nonce[0].toInt() % 7) + 1) shl 5
        val head3 = 0xE0 or (nonce[1].toInt() and 0x0F)

        val seed = ByteArray(20)
        val q = md5(Bytes.utf8(rawQuery))
        System.arraycopy(q, 0, seed, 0, 4)
        seed[12] = 0; seed[13] = 1; seed[14] = 7; seed[15] = 4
        putBe32(seed, 16, (stamp and 0xFFFFFFFFL).toInt())

        val key = intArrayOf(0x4A, 0x00, 0x16, head3, 0x47, 0x6C, 0x00, head2)

        // RC4 式密钥调度（box[i] = box[j] 赋值语义，与 JS 一致；JS 侧是字节数组）
        val box = ByteArray(256) { it.toByte() }
        var j = 0
        for (i in 0 until 256) {
            j = (j + (box[i].toInt() and 0xFF) + key[i and 7]) and 0xFF
            box[i] = box[j]
        }

        j = 0
        for (offset in 0 until 20) {
            val i = (offset + 1) and 0xFF
            j = (j + (box[i].toInt() and 0xFF)) and 0xFF
            box[i] = box[j]
            seed[offset] = (seed[offset].toInt() xor (box[(box[i].toInt() and 0xFF) + (box[j].toInt() and 0xFF) and 0xFF].toInt())).toByte()
        }

        for (i in 0 until 20) {
            seed[i] = (reverse8(rotl8N(seed[i].toInt() and 0xFF, 4) xor seed[(i + 1) % 20].toInt()) xor 0xEB).toByte()
        }

        val head = byteArrayOf(0x84.toByte(), 0x04.toByte(), (head2 and 0xFF).toByte(), (head3 and 0xFF).toByte())
        return Bytes.toHex(Bytes.concat(head, ByteArray(2), seed))
    }

    fun commentLadon(aid: String, timestamp: Long, prefix: ByteArray): String {
        val digestHex = Bytes.toHex(md5(Bytes.concat(prefix, Bytes.utf8(aid))))
        val ascii = Bytes.latin1(digestHex)

        var left = u64le(ascii, 0)
        var right = u64le(ascii, 8)
        val queue = ArrayDeque<Long>()
        queue.addLast(u64le(ascii, 16))
        queue.addLast(u64le(ascii, 24))

        val keys = LongArray(34)
        for (i in 0 until 34) {
            keys[i] = left
            val mixed = (rotr64(right, 8) + left) xor i.toLong()
            queue.addLast(mixed)
            left = mixed xor rotl64(left, 3)
            right = queue.removeFirst()
        }

        val data = pad(Bytes.utf8("${timestamp}-1611921764-3019"))
        var offset = 0
        while (offset < data.size) {
            var bl = u64le(data, offset)
            var br = u64le(data, offset + 8)
            for (key in keys) {
                br = key xor (bl + rotr64(br, 8))
                bl = br xor rotl64(bl, 3)
            }
            writeU64Le(data, offset, bl)
            writeU64Le(data, offset + 8, br)
            offset += 16
        }

        return Bytes.base64(Bytes.concat(prefix, data))
    }

    private val ARGUS_KEY = ProtocolConstants.unhex(
        "ac1adaae95a7af94a5114ab3b3a97dd80050aa0a39314c40528caec95256c28c",
    )

    fun commentArgus(rawQuery: String, timestamp: Long, nonce: ByteArray): String {
        val key = ARGUS_KEY
        val parts = mutableListOf<ByteArray>()

        fun varintField(field: Int, value: Long) {
            parts.add(varint(field.toLong() * 8))
            parts.add(varint(value))
        }
        fun bytesField(field: Int, value: ByteArray) {
            parts.add(varint(field.toLong() * 8 + 2))
            parts.add(varint(value.size.toLong()))
            parts.add(value)
        }

        varintField(1, 0x20200929L * 2)
        varintField(2, 2L)
        varintField(3, readLe32(nonce, 6).toLong() and 0xFFFFFFFFL)
        bytesField(4, Bytes.utf8("3019"))
        bytesField(6, Bytes.utf8("1611921764"))
        bytesField(7, Bytes.utf8("6.8.1.32"))
        bytesField(8, Bytes.utf8("v04.07.01-ml-android"))
        varintField(9, 135135744L)
        bytesField(10, ByteArray(8))
        varintField(12, timestamp * 2)

        bytesField(13, Sm3.digest(ByteArray(16)).copyOfRange(0, 6))
        bytesField(14, Sm3.digest(Bytes.utf8(rawQuery)).copyOfRange(0, 6))

        val nested = mutableListOf<Byte>()
        nested.add(0x08.toByte())
        nested.add(((2 + (nonce[10].toInt() and 0xFF) % 49 * 2) and 0xFF).toByte())
        for (field in listOf(2, 3, 4)) {
            nested.addAll(varint(field.toLong() * 8).toList())
            nested.addAll(varint(1388734L).toList())
        }
        bytesField(15, nested.toByteArray())
        bytesField(20, Bytes.utf8("none"))
        varintField(21, 738L)

        val data = pad(Bytes.concat(parts))
        val derived = Sm3.digest(Bytes.concat(key, byteArrayOf(0x3C, 0xCC.toByte(), 0x56, 0x7B), key))

        val rounds = LongArray(72)
        for (i in 0 until 4) rounds[i] = u64le(derived, i * 8)
        for (i in 4 until 72) {
            var mixed = rotr64(rounds[i - 1], 3) xor rounds[i - 3]
            mixed = mixed xor rotr64(mixed, 1)
            val bit = (0x3DC94C3A046D678BL ushr ((i - 4) % 62)) and 1
            rounds[i] = rounds[i - 4].inv() xor mixed xor bit xor 3
        }

        var offset = 0
        while (offset < data.size) {
            var left = u64le(data, offset)
            var right = u64le(data, offset + 8)
            for (round in rounds) {
                val next = left xor (rotl64(right, 1) and rotl64(right, 8)) xor rotl64(right, 2) xor round
                left = right
                right = next
            }
            writeU64Le(data, offset, left)
            writeU64Le(data, offset + 8, right)
            offset += 16
        }

        val xorKey = byteArrayOf(0xD0.toByte(), 0x4F, 0xFD.toByte(), 0xFF.toByte(), 0xD0.toByte(), 0x4F, 0xFD.toByte(), 0xFF.toByte())
        for (i in data.indices) data[i] = (data[i].toInt() xor xorKey[i % 8].toInt()).toByte()
        val reversed = Bytes.concat(xorKey, data).reversedArray()

        val container = pad(Bytes.concat(
            byteArrayOf(0xA6.toByte(), 0xE7.toByte(), 0x83.toByte(), 0xEE.toByte(), 0x70, 0x01, 0x10, 0x09, 0x18),
            reversed,
            byteArrayOf(0x56, 0x7B),
        ))

        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(md5(key.copyOfRange(0, 16)), "AES"),
            javax.crypto.spec.IvParameterSpec(md5(key.copyOfRange(16, 32))),
        )
        val encrypted = cipher.doFinal(container) // container 已补齐至 16 倍数，NoPadding 与 JS setAutoPadding(false) 等价
        return Bytes.base64(Bytes.concat(byteArrayOf(0x3C, 0xCC.toByte()), encrypted))
    }

    fun signCommentHeaders(rawQuery: String, stamp: Long, nonce: ByteArray, aid: String = "8662"): Map<String, String> = mapOf(
        "X-Gorgon" to commentXGorgon(rawQuery, stamp, nonce),
        "X-Khronos" to stamp.toString(),
        "X-SS-Req-Ticket" to (stamp * 1000).toString(),
        "X-SS-STUB" to "",
        "X-Argus" to commentArgus(rawQuery, stamp, nonce),
        "X-Ladon" to commentLadon(aid, stamp, nonce.copyOfRange(2, 6)),
    )
}