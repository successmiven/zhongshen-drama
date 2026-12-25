package com.zhongshen.hongguotv.core

/**
 * 签名自检：固定输入下与 PC 版 Node 实现逐字节比对（开发期用，release 不触发）。
 * 期望值由 scripts/selftest-sign.mjs 用仓库内 JS 源码生成。
 */
object SignSelfTest {
    data class Result(val name: String, val ok: Boolean, val expected: String, val actual: String)

    fun run(): List<Result> {
        val results = mutableListOf<Result>()
        fun check(name: String, expected: String, actual: () -> String) {
            val a = try { actual() } catch (t: Throwable) { "EX:${t.message}" }
            results.add(Result(name, a == expected, expected, a))
        }

        // SM3（标准向量）
        check("sm3.abc", "66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0") {
            Bytes.toHex(Sm3.digest("abc".toByteArray()))
        }
        check("sm3.empty", "1ab21d8355cfa17f8e61194831e81a8f22bec8c728fefb747ed035eb5082aa2b") {
            Bytes.toHex(Sm3.digest(ByteArray(0)))
        }
        check("sm3.64bytes", "93566f236d157aae078d1ddb5cebdbba1520b5142e22a8915564345ba2ae1d63") {
            Bytes.toHex(Sm3.digest(ByteArray(64) { it.toByte() }))
        }

        // hashF13（固定 query/body/khronos，与 Node 实现比对）
        val q = "a=1&b=2"
        val b = "hello-body"
        val ts = 1765000000
        check("hashF13.v3", "a9a48d55c11e66d7412152baa4b701da75537691") { PureSign.hashF13Hex(q, b, ts) }
        check("hashF13v5", "a6eb1f7f4164ced4afc9b7a15f70c277ff9d0a76") {
            Bytes.toHex(SignV5.hashF13V5(Sm3.digest(Bytes.utf8(q)), Bytes.md5(Bytes.utf8(b)), ts))
        }

        // 弹幕签名（向量由 scripts/danmaku-verify.mjs 生成）
        val dmQuery = "_rticket=1765000000123&ac=wifi&aid=8662&app_name=novelread&channel=update_64&device_brand=Redmi&device_id=1234567890123456789&device_platform=android&device_type=25053RT47C&dpi=520&iid=9876543210987654321&language=zh&manifest_version_code=73532&os=android&os_api=36&os_version=16&resolution=1280%2A2772&ssmix=a&update_version_code=73532&version_code=73532&version_name=7.3.5.32"
        check("danmaku.buildQuery", dmQuery) {
            DanmakuSign.buildQuery(1765000000123, "1234567890123456789", "9876543210987654321")
        }
        val fixedNonce = byteArrayOf(3, 14, 0x11.toByte(), 0x22.toByte(), 0x33.toByte(), 0x44.toByte(), 0x55.toByte(), 0x66.toByte(), 0x77.toByte(), 0x88.toByte(), 0x99.toByte())
        check("danmaku.gorgon", "840480ee0000b5a5ad39fdc4a4076feac450e542fc04d8adcff8") {
            DanmakuSign.commentXGorgon(dmQuery, 1765000000, fixedNonce)
        }
        check("danmaku.ladon", "ESIzRMw91I7moijlyC9mIV91OksVn1SD/yyTcUbeUUHUR5cj") {
            DanmakuSign.commentLadon("8662", 1765000000, fixedNonce.copyOfRange(2, 6))
        }
        check("danmaku.argus", "PMxhgUKIXtho/6stSub0VASKJDoVY13IeJ5USEZ0fLHWQZ1BQyls0wrCsGme/qRpCHIutZ/kBu7bL6uVRe0lDbHO0zG/OVDGfnM0rAv2ozscIEwAWQpLqrnl79ioWVLpEWX/qPYY27IaDIDP4NmrIQEMShRPughfm243hHTxInWXQkYhmJq3vG7uoGMZknS63l0jmzDBPRsdRASMqasyhFS+GKb8epwap8r9pIAaMWxvcQ==") {
            DanmakuSign.commentArgus(dmQuery, 1765000000, fixedNonce)
        }

        return results
    }
}