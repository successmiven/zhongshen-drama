package com.zhongshen.hongguotv.core

import org.junit.Test

/** 签名核心自检：与 PC 版 Node 实现逐字节比对。 */
class SignSelfTestTest {
    @Test
    fun signCoreMatchesNode() {
        val results = SignSelfTest.run()
        val sb = StringBuilder()
        var failed = 0
        for (r in results) {
            sb.append("${if (r.ok) "PASS" else "FAIL"} ${r.name}")
            if (!r.ok) {
                failed++
                sb.append("\n  expected=${r.expected}\n  actual  =${r.actual}")
            }
            sb.append('\n')
        }
        println(sb)
        if (failed > 0) error("$failed 项自检未通过")
    }
}