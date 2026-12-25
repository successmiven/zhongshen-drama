package com.zhongshen.hongguotv

import android.app.Application
import com.zhongshen.hongguotv.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    companion object {
        lateinit var store: Store
            private set

        /** 全局后台作用域（自更新下载等）。 */
        lateinit var scope: CoroutineScope
            private set
    }
}