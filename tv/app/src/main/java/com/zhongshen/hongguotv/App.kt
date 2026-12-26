package com.zhongshen.hongguotv

import android.util.Log
import androidx.multidex.MultiDexApplication
import com.zhongshen.hongguotv.data.Store
import com.zhongshen.hongguotv.net.TlsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Android 4.4.2 兼容线：图片栈从 Coil 2.x（最低 API21）换为 Glide 4.16（最低 API14）。
 * Glide 自带内存/LRU 磁盘缓存和签名 URL 重新请求机制；业务 JSON 缓存仍由 ContentCache 独立负责。
 */
class App : MultiDexApplication() {
    override fun onCreate() {
        super.onCreate()
        TlsCompat.installGlobalForLegacy(this)
        store = Store(this)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        Log.i("HgTV", "Android 4.4 兼容版启动 sdk=${android.os.Build.VERSION.SDK_INT} 图片=Glide4.16")
    }

    companion object {
        lateinit var store: Store
            private set

        /** 全局后台作用域（自更新下载等）。 */
        lateinit var scope: CoroutineScope
            private set
    }
}
