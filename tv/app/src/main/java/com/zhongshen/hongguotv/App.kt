package com.zhongshen.hongguotv

import android.app.Application
import android.util.Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.zhongshen.hongguotv.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class App : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    /** 封面图片缓存：内存 20% + 磁盘 256MB（cache/image_cache），签名 URL 查询参数会变所以不按 HTTP 头禁用缓存。 */
    override fun newImageLoader(): ImageLoader {
        val diskDir = File(cacheDir, "image_cache").apply { mkdirs() }
        Log.i("HgTV", "封面图片缓存启用 memory=20% disk=${diskDir.absolutePath} max=256MB")
        return ImageLoader.Builder(this)
            .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.20).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(diskDir)
                    .maxSizeBytes(256L * 1024 * 1024)
                    .build()
            }
            .respectCacheHeaders(false)
            .crossfade(true)
            .build()
    }

    companion object {
        lateinit var store: Store
            private set

        /** 全局后台作用域（自更新下载等）。 */
        lateinit var scope: CoroutineScope
            private set
    }
}