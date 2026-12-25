package com.zhongshen.hongguotv.ui.player

import androidx.media3.common.C
import androidx.media3.datasource.AesFlushingCipher
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec

/**
 * CENC（cbcs/cenc）样本级解密数据源。移植自 media3 的 AesCipherDataSource 思路：
 * 用 dataSpec.position 对应的块号初始化 AES-CTR，流式原地解密。
 *
 * 红果的加密片源是整段 MP4 单密钥 CTR 流，不是逐样本 pssh，所以直接在数据源层
 * 对流做 CTR 解密即可，ExoPlayer 拿到的就是明文样本。
 *
 * @param key 16 字节 AES key（spade deriveContentKey 的产物）
 * @param upstream 真实网络数据源
 */
class CencDecryptDataSource(
    private val key: ByteArray,
    private val upstream: androidx.media3.datasource.DataSource,
) : BaseDataSource(true) {
    private var cipher: AesFlushingCipher? = null

    override fun open(dataSpec: DataSpec): Long {
        val total = upstream.open(dataSpec)
        // 与 AesCipherDataSource 一致：mode=2（CTR），nonce 取 dataSpec.key（无则空串），
        // offset 取当前读取位置，保证 seek 后块对齐。
        cipher = AesFlushingCipher(C.CRYPTO_MODE_AES_CTR, key, dataSpec.key ?: "", dataSpec.position)
        return total
    }

    override fun read(buf: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val count = upstream.read(buf, offset, length)
        if (count == -1) return -1
        cipher?.updateInPlace(buf, offset, count)
        return count
    }

    override fun getUri(): android.net.Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        cipher = null
        upstream.close()
    }
}