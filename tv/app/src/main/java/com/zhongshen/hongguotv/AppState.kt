package com.zhongshen.hongguotv

import com.zhongshen.hongguotv.core.DeviceRegister
import com.zhongshen.hongguotv.core.Identity
import com.zhongshen.hongguotv.data.StoredIdentity
import com.zhongshen.hongguotv.net.AccountCenter
import com.zhongshen.hongguotv.net.AccountCollection
import com.zhongshen.hongguotv.net.AccountProfile
import com.zhongshen.hongguotv.net.AccountSeries
import com.zhongshen.hongguotv.net.CloudHistory
import com.zhongshen.hongguotv.net.CloudSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 首页某个个人区块的只读状态。loaded=true 才能把空列表解释为“确实没有记录”。 */
data class AccountSection(
    val items: List<AccountSeries> = emptyList(),
    val total: Int = 0,
    val loaded: Boolean = false,
    val error: String = "",
)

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
    private val personalLock = Mutex()

    /** 云端观看记录（登录后拉取）。详情/播放继续用此列表做续播。 */
    @Volatile
    var cloudHistory: List<CloudHistory> = emptyList()
        private set

    // ---------- 首页：账号展示资料 + 四类个人记录（只读接口快照） ----------
    @Volatile private var profileMemory: AccountProfile? = null
    private var profileMemoryInitialized = false

    @Volatile var accountProfile: AccountProfile? = null
        private set
    @Volatile var historySection: AccountSection = AccountSection()
        private set
    @Volatile var favoritesSection: AccountSection = AccountSection()
        private set
    @Volatile var likesSection: AccountSection = AccountSection()
        private set
    @Volatile var reservationsSection: AccountSection = AccountSection()
        private set

    /** 每次个人区块刷新完成递增，首页据此重绘；只用于进程内通知，不持久化。 */
    @Volatile var personalRevision: Long = 0L
        private set

    val isSignedIn: Boolean get() = App.store.accountCookie.isNotEmpty()

    /** 同步取得启动时缓存资料（已登录旧版本可能只有账号名占位，网络刷新后更新）。 */
    @Synchronized
    fun currentProfile(): AccountProfile? {
        if (!profileMemoryInitialized) {
            profileMemory = App.store.accountProfile
            accountProfile = profileMemory
            profileMemoryInitialized = true
        }
        return profileMemory
    }

    private fun usableName(name: String): Boolean =
        name.isNotEmpty() && name != "红果用户" && !Regex("^用户[0-9]{5,}$").matches(name)

    private fun mergeRefreshedProfile(incoming: AccountProfile, old: AccountProfile?): AccountProfile {
        if (old == null) return incoming
        // 迟到的旧账号资料不能覆盖刚切换后的新账号。
        if (old.uid.isNotEmpty() && incoming.uid.isNotEmpty() && old.uid != incoming.uid) return incoming
        val name = if (usableName(incoming.name)) incoming.name else if (usableName(old.name)) old.name else incoming.name.ifEmpty { old.name }
        val avatar = incoming.avatarUrl.ifEmpty { old.avatarUrl }
        return AccountProfile(incoming.uid.ifEmpty { old.uid }, name, avatar)
    }

    private fun clearPersonalState() {
        cloudHistory = emptyList()
        historySection = AccountSection()
        favoritesSection = AccountSection()
        likesSection = AccountSection()
        reservationsSection = AccountSection()
    }

    private fun sectionFrom(current: AccountSection, result: Result<AccountCollection>): AccountSection =
        result.fold(
            onSuccess = { AccountSection(it.items, it.total, true, "") },
            onFailure = { AccountSection(current.items, current.total, current.loaded && current.items.isNotEmpty(), it.message ?: it.javaClass.simpleName) },
        )

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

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

    /** 登录成功后：保存 Cookie，重置上个账号的展示快照，再拉资料与四类记录。 */
    suspend fun onSignedIn(cookie: String) {
        App.store.accountCookie = cookie
        App.store.accountProfile = null
        profileMemory = null
        profileMemoryInitialized = true
        accountProfile = null
        clearPersonalState()
        refreshPersonalData()
    }

    fun onSignedOut() {
        App.store.accountCookie = ""
        App.store.accountProfile = null
        profileMemory = null
        profileMemoryInitialized = true
        accountProfile = null
        clearPersonalState()
        personalRevision++
    }

    /** 仅拉取云端观看记录（旧调用方保留）。失败静默保留本地。内部已切 IO 线程。 */
    suspend fun refreshCloudHistory() = withContext(Dispatchers.IO) {
        val cookie = App.store.accountCookie
        if (cookie.isEmpty()) return@withContext
        try {
            cloudHistory = CloudSync.pullHistory(ensureIdentity(), cookie)
        } catch (_: Exception) {
            // 云端拉取失败不打扰用户，本地历史仍在
        }
    }

    /**
     * 首页账号区刷新：资料、观看历史、收藏、点赞、预约来自各自接口，任一失败不拖累其它区块。
     * 四个区块的读取并行进行；收藏需要资料里的 UID 做 target_user_id，因此等资料先回。
     */
    suspend fun refreshPersonalData() = withContext(Dispatchers.IO) {
        personalLock.withLock {
            val cookie = App.store.accountCookie
            if (cookie.isEmpty()) {
                accountProfile = null
                clearPersonalState()
                personalRevision++
                return@withLock
            }
            val identity = ensureIdentity()
            val oldProfile = currentProfile()
            var newProfile: AccountProfile? = null
            var newHistory: List<CloudHistory>? = null
            var historyResult: Result<List<CloudHistory>>? = null
            var favoritesResult: Result<AccountCollection>? = null
            var likesResult: Result<AccountCollection>? = null
            var reservationsResult: Result<AccountCollection>? = null

            coroutineScope {
                val profileTask = async { attempt { AccountCenter.fetchProfile(identity, cookie) } }
                val historyTask = async { attempt { CloudSync.pullHistory(identity, cookie) } }
                val likesTask = async { attempt { AccountCenter.fetchLikes(identity, cookie) } }
                val reservationsTask = async { attempt { AccountCenter.fetchReservations(identity, cookie) } }

                val profileResult = profileTask.await()
                newProfile = profileResult.getOrNull()
                // 资料失败/较慢不拖住收藏：已有缓存 UID 仍可传入；空 UID 时官方列表也可按当前会话读取。
                val uid = newProfile?.uid ?: oldProfile?.uid.orEmpty()
                val favoritesTask = async { attempt { AccountCenter.fetchFavorites(identity, cookie, uid) } }

                historyResult = historyTask.await()
                newHistory = historyResult?.getOrNull()
                likesResult = likesTask.await()
                reservationsResult = reservationsTask.await()
                favoritesResult = favoritesTask.await()
            }

            newProfile?.let { p ->
                val merged = mergeRefreshedProfile(p, oldProfile)
                profileMemory = merged
                profileMemoryInitialized = true
                accountProfile = merged
                App.store.accountProfile = merged
            }
            newHistory?.let { h ->
                cloudHistory = h
                historySection = AccountSection(
                    items = h.map { AccountSeries(it.bookId, it.bookName, it.thumbUrl, "看到第${it.vidIndex}集") },
                    total = h.size,
                    loaded = true,
                )
            } ?: run {
                val err = historyResult?.exceptionOrNull()
                historySection = historySection.copy(loaded = false, error = err?.message ?: err?.javaClass?.simpleName.orEmpty())
            }
            favoritesResult?.let { favoritesSection = sectionFrom(favoritesSection, it) }
            likesResult?.let { likesSection = sectionFrom(likesSection, it) }
            reservationsResult?.let { reservationsSection = sectionFrom(reservationsSection, it) }

            personalRevision++
            android.util.Log.i(
                "HgTV",
                "个人区块刷新完成 profile=${newProfile != null} history=${newHistory?.size ?: -1} " +
                    "favorites=${favoritesResult?.getOrNull()?.total ?: -1} likes=${likesResult?.getOrNull()?.total ?: -1} " +
                    "reservations=${reservationsResult?.getOrNull()?.total ?: -1}",
            )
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
