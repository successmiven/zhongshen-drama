package com.zhongshen.hongguotv.core

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * 匿名设备注册（ttEncrypt）。移植自 PC 版 src/main/core/device.js。
 * 报文与请求头逐字段照抄——上游按 header 设备资料给身份打分，缺字段会被静默标记。
 */
object DeviceRegister {
    private val C = ProtocolConstants

    private fun idFrom(payload: JSONObject, name: String): String {
        val preferred = payload.optString("${name}_str", "")
        val value = if (preferred.isEmpty()) payload.optString(name, "") else preferred
        if (value.matches(Regex("^[1-9][0-9]{0,29}$"))) return value
        return ""
    }

    private fun buildBody(now: Long): Pair<ByteArray, String> {
        val cdid = UUID.randomUUID().toString()
        val header = JSONObject().apply {
            put("display_name", "红果免费短剧")
            put("update_version_code", 73932)
            put("manifest_version_code", 73932)
            put("app_version_minor", "7.3.9.32")
            put("aid", 8662)
            put("channel", "update_64")
            put("package", "com.phoenix.read")
            put("app_version", "7.3.9.32")
            put("version_code", 73932)
            put("sdk_version", "3.7.0-rc.34-fanqie-xiaoshuo")
            put("sdk_target_version", 29)
            put("git_hash", "3a88f4e")
            put("os", "Android")
            put("os_version", "16")
            put("os_api", 36)
            put("device_model", "25053RT47C")
            put("device_brand", "Redmi")
            put("device_manufacturer", "Redmi")
            put("cpu_abi", "arm64-v8a")
            put("release_build", "b5e187f")
            put("density_dpi", 520)
            put("display_density", "mdpi")
            put("resolution", "1280x2772")
            put("language", "zh")
            put("timezone", 8)
            put("access", "wifi")
            put("not_request_sender", 0)
            put("carrier", "CHINA MOBILE")
            put("mcc_mnc", "46000")
            put("rom", "eng.root.20231116.160340")
            put("rom_version", "W528JS release-keys")
            put("cdid", cdid)
            put("sig_hash", "56a962410c494bbaf0b58dba20cae56f")
            put("openudid", Bytes.toHex(Bytes.randomBytes(8)))
            put("clientudid", UUID.randomUUID().toString())
            put("ipv6_list", org.json.JSONArray())
            put("region", "CN")
            put("tz_name", "Asia/Shanghai")
            put("tz_offset", 28800)
            put("sim_region", "cn")
            put("sim_serial_number", org.json.JSONArray())
            put("oaid_may_support", false)
            put("req_id", UUID.randomUUID().toString())
            put("device_platform", "android")
            put("custom", JSONObject().apply {
                put("account_region_src", "fallback")
                put("account_region", "cn")
                put("host_bit", 64)
                put("dragon_device_type", "phone")
            })
            put("pre_installed_channel", "")
            put("apk_first_install_time", now)
            put("is_system_app", 0)
            put("sdk_flavor", "china")
            put("guest_mode", 0)
        }
        val json = JSONObject().apply {
            put("magic_tag", "ss_app_log")
            put("header", header)
            put("_gen_time", now)
        }
        val compressed = Bytes.gzip(Bytes.utf8(json.toString()))
        val random = Bytes.randomBytes(32)
        val derived = Bytes.sha512(Bytes.concat(Bytes.sha512(random), C.unhex(C.SPADE_CONSTANTS_HEX)))
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(derived.copyOfRange(0, 16), "AES"),
            javax.crypto.spec.IvParameterSpec(derived.copyOfRange(16, 32)),
        )
        val plaintext = Bytes.concat(Bytes.sha512(compressed), compressed)
        // AES-CBC 无填充需要手动补齐到 16 的倍数（PC 版用 setAutoPadding(false) + final 隐式零填充？
        // 不——node 的 createCipheriv autoPadding 默认 true，这里 plaintext 长度不固定，
        // 照抄语义：用 PKCS5 之外的零填充并不对。查看 JS：cipher.update(plaintext) + final()，
        // autoPadding 默认开启即 PKCS#7。Kotlin NoPadding 需手动 PKCS#7。
        val padLen = 16 - (plaintext.size % 16)
        val padded = Bytes.concat(plaintext, ByteArray(padLen) { padLen.toByte() })
        val data = Bytes.concat(C.unhex("746305100000"), random, cipher.doFinal(padded))
        return data to cdid
    }

    suspend fun register(timeoutMs: Int = 10000): Identity {
        val now = System.currentTimeMillis()
        val (data, cdid) = buildBody(now)
        val conn = URL(C.REGISTER_URL).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("User-Agent", C.REGISTER_UA)
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Content-Type", "application/octet-stream;tt-data=a")
        conn.setRequestProperty("log-encode-type", "gzip")
        conn.setRequestProperty("x-ss-dp", "8662")
        conn.setRequestProperty("x-ss-req-ticket", now.toString())
        conn.setRequestProperty("x-vc-bdturing-sdk-version", "4.0.3.cn")
        conn.setRequestProperty("lc", "101")
        conn.setRequestProperty("sdk-version", "2")
        conn.setRequestProperty("passport-sdk-version", "5051452")
        conn.setRequestProperty("x-neptune", "-8|50:51:59:30:40:47:49:39")
        conn.setRequestProperty("x-ss-stub", Bytes.md5HexUpper(data))
        conn.outputStream.use { it.write(data) }

        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.readBytes()?.let { String(it, Charsets.UTF_8) } ?: ""
        conn.disconnect()
        android.util.Log.d("HgTV", "设备注册响应 HTTP $status body前200=${text.take(200)}")
        val payload = JSONObject(text)
        val deviceId = idFrom(payload, "device_id")
        val installId = idFrom(payload, "install_id")
        val code = payload.optInt("code", payload.optInt("Code", 0))
        if (code != 0) throw IllegalStateException("设备注册被拒绝：${payload.optString("message", payload.optString("msg", "HTTP $status"))}")
        if (deviceId.isEmpty() || installId.isEmpty()) throw IllegalStateException("设备注册返回的身份不完整 device_id='$deviceId' install_id='$installId'")

        // lq 轻请求要带 ttreq 票，从 Set-Cookie 里捞。
        var ttreq = ""
        for (line in conn.headerFields["Set-Cookie"] ?: emptyList()) {
            val hit = Regex("""(?:^|;\s*)ttreq=([^;]+)""").find(line)
            if (hit != null) { ttreq = hit.groupValues[1]; break }
        }
        return Identity(deviceId, installId, cdid, ttreq)
    }
}