package com.zhongshen.hongguotv

import com.zhongshen.hongguotv.core.DeviceRegister
import com.zhongshen.hongguotv.core.Identity
import com.zhongshen.hongguotv.data.StoredIdentity
import com.zhongshen.hongguotv.net.CloudHistory
import com.zhongshen.hongguotv.net.CloudSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 全局应用状态：身份保证（懒注册 + 持久化）、登录态、云同步协调。
 * 对应 PC 版 service.ensureIdentity + store 的角色。
 *
 * 注意：本对象所有 suspend 方法内部都已切到 Dispatchers.IO，
 * 调用方在主线程上下文（lifecycleScope.launch 默认 Main）调用也安全。
 */
object AppState {
    private var identity: Identity? = null
    private val lock = Mutex()

    /** 云端观看记录（登录后拉取）。 */
    @Volatile
    var cloudHistory: List<CloudHistory> = emptyList()
        private set

    val isSignedIn: Boolean get() = App.store.accountCookie.isNotEmpty()

    /** 保证一个可用身份：优先用已持久化的，否则注册新设备。内部已切 IO 线程。 */
    suspend fun ensureIdentity(force: Boolean = false): Identity = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!force && identity != null) return@withLock identity!!
            val stored = App.store.identity
            if (!force && stored != null && stored.deviceId.isNotEmpty() && stored.iid.isNotEmpty()) {
                identity = Identity(stored.deviceId, stored.iid, stored.cdid, stored.ttreq)
                return@withLock identity!!
            }
            val registered = DeviceRegister.register()
            identity = registered
            App.store.identity = StoredIdentity(registered.deviceId, registered.iid, registered.cdid, registered.ttreq)
            registered
        }
    }

    /** 换一个新身份（上游按设备限流时的兜底，对齐 PC 版 rotateIdentity）。内部已切 IO 线程。 */
    suspend fun rotateIdentity(): Identity = withContext(Dispatchers.IO) {
        val registered = DeviceRegister.register()
        identity = registered
        App.store.identity = StoredIdentity(registered.deviceId, registered.iid, registered.cdid, registered.ttreq)
        android.util.Log.i("HgTV", "身份已轮换 device_id=${registered.deviceId}")
        registered
    }

    /** 供云同步调用：当前身份。 */
    suspend fun identity(): Identity = ensureIdentity()

    /** 登录成功后：保存 Cookie 并立即拉一次云端记录。 */
    suspend fun onSignedIn(cookie: String) {
        App.store.accountCookie = cookie
        refreshCloudHistory()
    }

    fun onSignedOut() {
        App.store.accountCookie = ""
        cloudHistory = emptyList()
    }

    /** 拉取云端观看记录（登录后）。失败静默（保留本地）。内部已切 IO 线程。 */
    suspend fun refreshCloudHistory() = withContext(Dispatchers.IO) {
        val cookie = App.store.accountCookie
        if (cookie.isEmpty()) return@withContext
        try {
            cloudHistory = CloudSync.pullHistory(ensureIdentity(), cookie)
        } catch (_: Exception) {
            // 云端拉取失败不打扰用户，本地历史仍在
        }
    }

    /** 上报一条进度到云端（未登录时静默跳过）。同时写本地。内部已切 IO 线程。 */
    suspend fun reportProgress(item: CloudHistory) = withContext(Dispatchers.IO) {
        // 本地始终记一份（离线兜底 + 未登录用户）
        val local = App.store.loadLocalHistory().toMutableMap()
        local[item.bookId] = item
        App.store.saveLocalHistory(local.values)

        val cookie = App.store.accountCookie
        if (cookie.isEmpty()) return@withContext
        try {
            CloudSync.reportProgress(ensureIdentity(), cookie, item)
        } catch (_: Exception) {
            // 上报失败不阻塞播放
        }
    }

    /** 收藏/取消收藏（登录时同步云端，本地始终记录）。内部已切 IO 线程。 */
    suspend fun setFavorite(seriesId: String, favorite: Boolean) = withContext(Dispatchers.IO) {
        val favorites = App.store.loadFavorites().toMutableSet()
        if (favorite) favorites.add(seriesId) else favorites.remove(seriesId)
        App.store.saveFavorites(favorites)
        val cookie = App.store.accountCookie
        if (cookie.isEmpty()) return@withContext
        try {
            CloudSync.setFavorite(ensureIdentity(), cookie, seriesId, favorite)
        } catch (_: Exception) {
            // 云端收藏失败不阻塞
        }
    }
}