package com.zhongshen.hongguotv.core

// 由 sign-v5.js 提取的查表常量（AesV3 v5 变体专用）。
object V5Tables {
    val CON = arrayOf(
        intArrayOf(2, 0, 3, 1),
        intArrayOf(1, 3, 2, 0),
        intArrayOf(3, 2, 1, 0),
        intArrayOf(2, 3, 1, 0),
    )

    val ORDER = arrayOf(
        intArrayOf(0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11),
        intArrayOf(0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7),
        intArrayOf(0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7),
        intArrayOf(0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7),
    )
}