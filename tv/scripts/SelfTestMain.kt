package com.zhongshen.hongguotv.core

fun main() {
    val results = SignSelfTest.run()
    var failed = 0
    for (r in results) {
        println((if (r.ok) "PASS " else "FAIL ") + r.name)
        if (!r.ok) {
            failed++
            println("  expected=" + r.expected)
            println("  actual  =" + r.actual)
        }
    }
    if (failed > 0) {
        println("$failed 项自检未通过")
        kotlin.system.exitProcess(1)
    }
    println("签名核心自检全部通过")
}