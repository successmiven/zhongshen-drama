package com.zhongshen.hongguotv

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import coil.load
import com.zhongshen.hongguotv.net.AccountSeries
import com.zhongshen.hongguotv.net.ContentCache
import com.zhongshen.hongguotv.net.Feed
import com.zhongshen.hongguotv.net.FeedItem
import com.zhongshen.hongguotv.net.SeriesApi
import com.zhongshen.hongguotv.ui.DetailActivity
import com.zhongshen.hongguotv.ui.LoginActivity
import com.zhongshen.hongguotv.ui.PosterCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 首页（Leanback 风格）：账号头像昵称 + 分类（真人/漫剧/电影）推荐流 + 四个独立个人区块。
 * 历史、收藏、点赞、预约分别来自各自官方接口；遥控方向键在卡片行间移动，确认键进详情。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var rowsContainer: LinearLayout
    private lateinit var personalContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var accountText: TextView
    private lateinit var accountAvatar: ImageView
    private lateinit var accountChip: LinearLayout
    private val categoryTabs = LinkedHashMap<String, TextView>()

    private val seenSeries = mutableListOf<String>()
    private var currentGenre = "short_play"
    private var sessionId = ""
    private var loading = false
    private var initialFocusDone = false
    private var feedRequestSeq = 0
    private var feedJob: Job? = null
    private var personalRefreshJob: Job? = null
    private var avatarLoadedUrl: String? = null
    /** 启动首屏焦点：仅在窗口真正拿到焦点后仍未成功时补一次，之后绝不再抢用户焦点。 */
    private var pendingInitialFocus: PosterCard? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        accountAvatar = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#2A3140"))
            }
            contentDescription = "账号头像"
            setImageResource(R.drawable.app_icon)
        }
        accountText = TextView(this).apply {
            setTextColor(getColor(R.color.hg_text))
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            maxWidth = dp(520)
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
        }
        accountChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(20), dp(8))
            background = getDrawable(R.drawable.card_bg)
            isClickable = true
            isFocusable = true
            contentDescription = "账号与登录管理"
            setOnClickListener { startActivity(Intent(this@MainActivity, LoginActivity::class.java)) }
            addView(accountAvatar, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(accountText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(14) })
        }
        statusText = TextView(this).apply {
            setTextColor(getColor(R.color.hg_text_dim))
            textSize = 16f
            setPadding(dp(32), dp(8), dp(32), dp(8))
        }
        rowsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        personalContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }

        val header = TextView(this).apply {
            text = "众神短剧 TV"
            setTextColor(getColor(R.color.hg_text))
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(32), dp(24), dp(32), dp(8))
        }

        val searchButton = TextView(this).apply {
            text = "🔍 搜索"
            setTextColor(getColor(R.color.hg_text))
            textSize = 16f
            setPadding(dp(32), dp(12), dp(32), dp(12))
            background = getDrawable(R.drawable.card_bg)
            isClickable = true
            isFocusable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, com.zhongshen.hongguotv.ui.SearchActivity::class.java)) }
        }

        val updateButton = TextView(this).apply {
            text = "⟳ 检查更新"
            setTextColor(getColor(R.color.hg_text))
            textSize = 16f
            setPadding(dp(32), dp(12), dp(32), dp(12))
            background = getDrawable(R.drawable.card_bg)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                com.zhongshen.hongguotv.net.UpdateChecker.checkForUpdate(this@MainActivity, interactive = true) { message ->
                    // 推荐流加载成功后 statusText 会被隐藏；手动检查更新必须重新显示，否则日志有结果但界面像没反应
                    runOnUiThread { statusText.visibility = View.VISIBLE; statusText.text = message }
                }
            }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), dp(8), dp(32), dp(4))
            addView(accountChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(16) })
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(searchButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
            addView(updateButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        }

        // 分类按钮：真人短剧 / 漫剧走现有推荐分发接口，电影走官方书城「电影」频道。
        val categoryBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), dp(6), dp(32), dp(8))
        }
        for ((genre, label) in CATEGORY_TABS) {
            val tab = TextView(this).apply {
                text = label
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(30), dp(10), dp(30), dp(10))
                isFocusable = true
                isClickable = true
                contentDescription = "${label}分类"
                setOnClickListener { selectCategory(genre) }
                setOnFocusChangeListener { _, _ -> updateCategoryTabStyles() }
            }
            categoryTabs[genre] = tab
            categoryBar.addView(tab, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            addView(header)
            addView(topBar)
            addView(categoryBar)
            addView(statusText)
            addView(rowsContainer)
            addView(personalContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(24) })
        }
        val scroll = ScrollView(this).apply {
            isFocusable = false
            clipChildren = false
            addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)

        updateCategoryTabStyles()
        refreshAccountHeader()
        renderPersonalBlocks()
        loadFeed(reset = true, moveFocusToFirst = true)
        // 启动时静默检查一次更新（开发机 publish.ps1 在跑才会生效）
        com.zhongshen.hongguotv.net.UpdateChecker.checkForUpdate(this) { message ->
            runOnUiThread { statusText.visibility = View.VISIBLE; statusText.text = message }
        }
        handleSearchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSearchIntent(intent)
    }

    /** 可选深链：am start ... --es query "闪婚" 直接打开搜索页并搜索（不影响正常使用）。 */
    private fun handleSearchIntent(source: Intent?) {
        val query = source?.getStringExtra(EXTRA_SEARCH_QUERY)?.trim().orEmpty()
        if (query.isEmpty()) return
        source?.removeExtra(EXTRA_SEARCH_QUERY)
        startActivity(Intent(this, com.zhongshen.hongguotv.ui.SearchActivity::class.java).apply {
            putExtra(com.zhongshen.hongguotv.ui.SearchActivity.EXTRA_QUERY, query)
        })
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val card = pendingInitialFocus ?: return
        if (currentFocus == null) {
            val ok = card.requestFocus()
            if (card.isFocused) pendingInitialFocus = null
            if (!ok) {
                // onWindowFocusChanged 早于首帧布局完成时 requestFocus 会返回 false；等一帧布局后再补一次。
                // 仅当用户仍未把焦点放到任何控件上才补，已开始遥控操作则放弃，绝不再抢焦点。
                card.postDelayed({
                    if (pendingInitialFocus === card && currentFocus == null) {
                        val retry = card.requestFocus()
                        android.util.Log.i("HgTV", "首屏焦点补焦 retry=$retry focused=${card.isFocused}")
                        if (card.isFocused) pendingInitialFocus = null
                    } else if (pendingInitialFocus === card) {
                        pendingInitialFocus = null
                    }
                }, 350)
            }
        } else {
            // 已有焦点说明用户已经在操作，首屏补焦只做一次，不能抢焦点。
            pendingInitialFocus = null
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAccountHeader()
        // 先用现有数据/本地兜底立即重绘，随后并行读取接口，回来再更新一次（保留卡片焦点）。
        renderPersonalBlocks()
        personalRefreshJob?.cancel()
        personalRefreshJob = lifecycleScope.launch {
            try {
                AppState.refreshPersonalData()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("HgTV", "个人区块刷新异常", e)
            }
            refreshAccountHeader()
            renderPersonalBlocks()
        }
    }

    // ==================== 账号展示 ====================

    private fun displayableName(name: String): Boolean =
        name.isNotEmpty() && name != "红果用户" && !Regex("^用户[0-9]{5,}$").matches(name)

    private fun refreshAccountHeader() {
        if (!AppState.isSignedIn) {
            accountText.text = "未登录 · 点击扫码登录"
            if (avatarLoadedUrl != null) {
                avatarLoadedUrl = null
                accountAvatar.setImageResource(R.drawable.app_icon)
            }
            return
        }
        val profile = AppState.currentProfile()
        val name = profile?.name.orEmpty().trim()
        accountText.text = if (displayableName(name)) "$name · 已登录" else "已登录 · 点击管理"
        val avatarUrl = profile?.avatarUrl.orEmpty()
        if (avatarUrl.isEmpty()) {
            if (avatarLoadedUrl != null) {
                avatarLoadedUrl = null
                accountAvatar.setImageResource(R.drawable.app_icon)
            }
        } else if (avatarLoadedUrl != avatarUrl) {
            avatarLoadedUrl = avatarUrl
            accountAvatar.load(avatarUrl) {
                crossfade(true)
                placeholder(R.drawable.app_icon)
                error(R.drawable.app_icon)
            }
        }
    }

    // ==================== 分类切换 ====================

    private fun updateCategoryTabStyles() {
        for ((genre, tab) in categoryTabs) {
            val selected = genre == currentGenre
            val focused = tab.isFocused
            if (selected) {
                tab.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(26).toFloat()
                    setColor(getColor(R.color.hg_accent))
                    if (focused) setStroke(dp(3), Color.WHITE)
                }
                tab.setTextColor(Color.WHITE)
            } else {
                tab.background = getDrawable(R.drawable.card_bg)
                tab.setTextColor(if (focused) Color.WHITE else getColor(R.color.hg_text))
            }
        }
    }

    private fun selectCategory(genre: String) {
        if (genre == currentGenre) return
        currentGenre = genre
        updateCategoryTabStyles()
        // 把焦点留在刚点的分类按钮上，遥控器可继续左右切换，按↓再进入对应推荐行。
        loadFeed(reset = true, moveFocusToFirst = false)
    }

    // ==================== 分类推荐流 ====================

    private fun genreLabel(genre: String): String = when (genre) {
        "comic_series" -> "漫剧"
        Feed.MOVIE_GENRE -> "电影"
        "ai_series" -> "AI剧"
        else -> "真人"
    }

    /**
     * 加载当前分类。reset 时取消上一分类的迟到请求；每次响应带序号校验，旧分类结果绝不会覆盖新分类。
     * 分类点击传 moveFocusToFirst=false，保持焦点在分类按钮；首次启动才自动聚焦推荐第一张卡。
     */
    private fun loadFeed(reset: Boolean, moveFocusToFirst: Boolean = reset) {
        if (!reset && loading) return
        val genre = currentGenre
        val seq = ++feedRequestSeq
        feedJob?.cancel()
        loading = true
        var cachedShown = false
        if (reset) {
            // 0) 先同步读业务数据缓存直接出卡片（图片另有 Coil 磁盘缓存，二级配合才是真正的秒开）
            val cached = ContentCache.loadFeed(applicationContext, genre)
            if (cached != null) {
                val ageMs = System.currentTimeMillis() - cached.savedAt
                seenSeries.clear()
                sessionId = cached.page.sessionId
                rowsContainer.removeAllViews()
                initialFocusDone = false
                addFeedRow(cached.page.items, genre, moveFocusToFirst)
                statusText.visibility = View.GONE
                cachedShown = true
                android.util.Log.i("HgTV", "启动命中推荐缓存 genre=$genre items=${cached.page.items.size} ageMs=$ageMs 直接渲染")
                if (genre != Feed.MOVIE_GENRE) warmDetailsInBackground(cached.page.items)
                if (ageMs in 0..ContentCache.FEED_TTL_MS) {
                    android.util.Log.i("HgTV", "推荐缓存仍新鲜（TTL 10分钟），本次启动跳过网络请求 genre=$genre")
                    loading = false
                    return
                }
                android.util.Log.i("HgTV", "推荐缓存已过期，保留旧内容并后台刷新 genre=$genre")
            }
        }
        if (reset && !cachedShown) {
            seenSeries.clear()
            sessionId = ""
            rowsContainer.removeAllViews()
            initialFocusDone = false
        }
        if (!cachedShown) {
            statusText.visibility = View.VISIBLE
            statusText.text = if (reset) "加载${genreLabel(genre)}分类中…" else "加载中…"
        }
        // 协程在主线程启动：Feed.fetch / AppState 内部已自行切 IO；拿回结果后要用主线程建卡片
        feedJob = lifecycleScope.launch {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val identity = AppState.identity()
                val page = try {
                    Feed.fetch(genre, if (reset) 0 else lastOffset(), if (reset) "" else sessionId, if (reset) emptyList() else seenSeries.toList(), identity)
                } catch (e: Exception) {
                    // 身份可能被上游限流（空响应/业务码），换一个身份重试一次
                    android.util.Log.w("HgTV", "推荐流失败，轮换身份重试 genre=$genre：${e.message}")
                    val next = AppState.rotateIdentity()
                    Feed.fetch(genre, if (reset) 0 else lastOffset(), if (reset) "" else sessionId, if (reset) emptyList() else seenSeries.toList(), next)
                }
                if (seq != feedRequestSeq) return@launch
                if (reset && cachedShown) {
                    // 网络新内容到达：替换旧缓存行（不叠加）；焦点策略与本次加载一致
                    seenSeries.clear()
                    rowsContainer.removeAllViews()
                    initialFocusDone = false
                }
                if (reset) seenSeries.clear()
                sessionId = page.sessionId
                if (page.items.isNotEmpty()) {
                    seenSeries.addAll(page.items.map { it.seriesId })
                    addFeedRow(page.items, genre, if (reset) moveFocusToFirst else false)
                    if (reset) {
                        ContentCache.saveFeed(applicationContext, genre, page)
                        if (genre != Feed.MOVIE_GENRE) warmDetailsInBackground(page.items)
                    }
                }
                if (seq == feedRequestSeq) {
                    statusText.visibility = View.GONE
                    android.util.Log.i("HgTV", "推荐网络刷新完成 genre=$genre items=${page.items.size} 耗时=${SystemClock.elapsedRealtime() - t0}ms")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (seq == feedRequestSeq) {
                    android.util.Log.e("HgTV", "推荐加载失败 genre=$genre", e)
                    if (!cachedShown) statusText.text = "${genreLabel(genre)}分类加载失败：${e.message ?: e.javaClass.simpleName}"
                }
            } finally {
                if (seq == feedRequestSeq) loading = false
            }
        }
    }

    /** 首页数据一出来就在后台预热前 8 张卡的详情（全量分集+元数据写入 ContentCache），点进去直接命中缓存。 */
    private fun warmDetailsInBackground(items: List<FeedItem>) {
        val targets = items.take(8).map { it.seriesId }.distinct().filter { !ContentCache.isDetailFresh(applicationContext, it) }
        if (targets.isEmpty()) {
            android.util.Log.i("HgTV", "首屏详情预热：前8张均已缓存")
            return
        }
        lifecycleScope.launch {
            val tAll = SystemClock.elapsedRealtime()
            var ok = 0
            try {
                val identity = AppState.identity()
                for (id in targets) {
                    if (ContentCache.isDetailFresh(applicationContext, id)) continue
                    try {
                        val t0 = SystemClock.elapsedRealtime()
                        val d = SeriesApi.fetchSeriesDetail(id, identity)
                        ContentCache.saveDetail(applicationContext, d)
                        ok++
                        android.util.Log.i("HgTV", "首屏详情预热 $id「${d.title}」全${d.total}集 耗时=${SystemClock.elapsedRealtime() - t0}ms")
                    } catch (e: Exception) {
                        android.util.Log.w("HgTV", "首屏详情预热失败 id=$id：${e.message}")
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("HgTV", "首屏详情预热中断：${e.message}")
            }
            android.util.Log.i("HgTV", "首屏详情预热结束 $ok/${targets.size} 总耗时=${SystemClock.elapsedRealtime() - tAll}ms")
        }
    }

    private fun lastOffset(): Int = seenSeries.size

    private fun addFeedRow(items: List<FeedItem>, genre: String, shouldFocusFirst: Boolean) {
        val title = TextView(this).apply {
            text = "${genreLabel(genre)} · 推荐"
            setTextColor(getColor(R.color.hg_text))
            textSize = 19f
            setPadding(dp(32), dp(16), dp(32), dp(8))
        }
        val row = HorizontalScrollView(this).apply {
            isFillViewport = true
            clipChildren = false
            clipToPadding = false
            isFocusable = false
        }
        val rowInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(32), 0, dp(32), dp(16))
            clipChildren = false
            clipToPadding = false
        }
        var firstCard: PosterCard? = null
        for (item in items) {
            val card = PosterCard(this)
            val badge = when {
                genre == Feed.MOVIE_GENRE -> if (item.duration >= 60) "${((item.duration + 30) / 60)}分钟" else "电影"
                item.episodes > 0 -> "${item.episodes}集全"
                else -> null
            }
            card.bind(item.title, item.cover, badge)
            card.tag = item.seriesId
            card.setOnClickListener { openDetail(item.seriesId) }
            if (firstCard == null) firstCard = card
            rowInner.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        }
        row.addView(rowInner)
        rowsContainer.addView(title)
        rowsContainer.addView(row)
        if (!initialFocusDone) {
            initialFocusDone = true
            val fc = firstCard
            pendingInitialFocus = if (shouldFocusFirst) fc else null
            if (shouldFocusFirst && fc != null) fc.post {
                if (pendingInitialFocus === fc) {
                    val ok = fc.requestFocus()
                    android.util.Log.i("HgTV", "首屏焦点 post 请求 ok=$ok focused=${fc.isFocused} attached=${fc.isAttachedToWindow} windowFocused=${fc.hasWindowFocus()}")
                    if (fc.isFocused) pendingInitialFocus = null
                }
            }
        }
    }

    // ==================== 四个独立的个人区块 ====================

    private fun localHistorySection(): AccountSection {
        val local = App.store.loadLocalHistory().values.sortedByDescending { it.updatedAtMs }
        return AccountSection(
            items = local.map { AccountSeries(it.bookId, it.bookName, it.thumbUrl, "看到第${it.vidIndex}集") },
            total = local.size,
            loaded = true,
        )
    }

    /** 历史优先云端接口；未登录、接口未回或账号暂无云端记录时仍可用本机观看记录兜底。 */
    private fun historyForDisplay(): AccountSection {
        val remote = AppState.historySection
        if (!AppState.isSignedIn) return localHistorySection()
        if (remote.loaded && remote.items.isNotEmpty()) return remote
        val local = localHistorySection()
        if (local.items.isNotEmpty()) return local
        return remote
    }

    private fun findPosterCard(root: View, tag: String): PosterCard? {
        if (root is PosterCard && root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findPosterCard(root.getChildAt(i), tag)?.let { return it }
        }
        return null
    }

    private fun isInside(child: View?, parent: View): Boolean {
        var cur: Any? = child
        while (cur is View) {
            if (cur === parent) return true
            cur = cur.parent
        }
        return false
    }

    /**
     * 重绘四个独立区块：观看历史 / 我的收藏 / 我的点赞 / 我的预约。
     * 若遥控焦点原先在某张个人卡片上，更新数据后按 seriesId 恢复焦点，避免刷新把焦点拉回顶部。
     */
    private fun renderPersonalBlocks() {
        val focused = currentFocus
        val focusWasPersonal = focused != null && isInside(focused, personalContainer)
        val focusTag = if (focused is PosterCard) focused.tag as? String else null
        personalContainer.removeAllViews()

        addPersonalSection(
            "观看历史", historyForDisplay(), "还没有观看记录",
            loadingText = "正在读取观看历史…", signedOutText = null,
        )
        addPersonalSection("我的收藏", AppState.favoritesSection, "还没有收藏的短剧", "正在读取收藏…", "登录后查看收藏")
        addPersonalSection("我的点赞", AppState.likesSection, "还没有点赞记录", "正在读取点赞…", "登录后查看点赞")
        addPersonalSection("我的预约", AppState.reservationsSection, "还没有预约的短剧", "正在读取预约…", "登录后查看预约")

        if (focusWasPersonal && focusTag != null) {
            findPosterCard(personalContainer, focusTag)?.let { card -> card.post { if (card.isAttachedToWindow) card.requestFocus() } }
        }
    }

    private fun addPersonalSection(
        label: String,
        section: AccountSection,
        emptyText: String,
        loadingText: String,
        signedOutText: String?,
    ) {
        val heading = TextView(this).apply {
            text = if (section.loaded && section.total > 0) "$label  ·  ${section.total} 部" else label
            setTextColor(getColor(R.color.hg_text))
            textSize = 19f
            setPadding(dp(32), dp(16), dp(32), dp(8))
        }
        personalContainer.addView(heading)

        val message = when {
            section.items.isNotEmpty() -> "" // 有数据时优先展示；后台刷新短暂失败保留旧内容
            !AppState.isSignedIn && signedOutText != null -> signedOutText
            section.error.isNotEmpty() -> "读取失败：${section.error}（回到首页会自动重试）"
            !section.loaded -> loadingText
            else -> emptyText
        }
        if (message.isNotEmpty()) {
            personalContainer.addView(TextView(this).apply {
                text = message
                setTextColor(getColor(R.color.hg_text_dim))
                textSize = 16f
                setPadding(dp(32), dp(2), dp(32), dp(14))
            })
            return
        }

        val row = HorizontalScrollView(this).apply {
            isFillViewport = true
            clipChildren = false
            clipToPadding = false
            isFocusable = false
        }
        val rowInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(32), 0, dp(32), dp(16))
            clipChildren = false
            clipToPadding = false
        }
        for (entry in section.items) {
            val card = PosterCard(this)
            card.bind(entry.title, entry.cover, entry.badge.ifEmpty { null })
            card.tag = entry.seriesId
            card.setOnClickListener { openDetail(entry.seriesId) }
            rowInner.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        }
        row.addView(rowInner)
        personalContainer.addView(row)
    }

    private fun openDetail(seriesId: String) {
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra(DetailActivity.EXTRA_SERIES_ID, seriesId)
        })
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()

    companion object {
        const val EXTRA_SEARCH_QUERY = "query"
        private val CATEGORY_TABS = listOf(
            "short_play" to "真人",
            "comic_series" to "漫剧",
            Feed.MOVIE_GENRE to "电影",
        )
    }
}
