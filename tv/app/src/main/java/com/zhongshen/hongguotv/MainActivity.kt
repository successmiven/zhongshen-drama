package com.zhongshen.hongguotv

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.zhongshen.hongguotv.net.CloudSync
import com.zhongshen.hongguotv.net.Feed
import com.zhongshen.hongguotv.net.FeedItem
import com.zhongshen.hongguotv.net.SeriesApi
import com.zhongshen.hongguotv.ui.DetailActivity
import com.zhongshen.hongguotv.ui.LoginActivity
import com.zhongshen.hongguotv.ui.PosterCard
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 首页（Leanback 风格）：顶部导航 + 推荐流横向卡片行 + 观看记录 + 搜索。
 * 遥控器方向键在卡片行间移动，确认键进详情。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var rowsContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var accountText: TextView

    private val seenSeries = mutableListOf<String>()
    private var currentGenre = "short_play"
    private var sessionId = ""
    private var loading = false
    private var initialFocusDone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        accountText = TextView(this).apply {
            setTextColor(getColor(R.color.hg_text_dim))
            textSize = 15f
            setPadding(32, 24, 32, 8)
            isClickable = true
            isFocusable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, LoginActivity::class.java)) }
        }
        statusText = TextView(this).apply {
            setTextColor(getColor(R.color.hg_text_dim))
            textSize = 16f
            setPadding(32, 8, 32, 8)
        }
        rowsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }

        val header = TextView(this).apply {
            text = "众神短剧 TV"
            setTextColor(getColor(R.color.hg_text))
            textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(32, 24, 32, 8)
        }

        val searchButton = TextView(this).apply {
            text = "🔍 搜索"
            setTextColor(getColor(R.color.hg_text))
            textSize = 16f
            setPadding(32, 12, 32, 12)
            background = getDrawable(R.drawable.card_bg)
            isClickable = true
            isFocusable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, com.zhongshen.hongguotv.ui.SearchActivity::class.java)) }
        }

        val updateButton = TextView(this).apply {
            text = "⟳ 检查更新"
            setTextColor(getColor(R.color.hg_text))
            textSize = 16f
            setPadding(32, 12, 32, 12)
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
            setPadding(32, 8, 32, 0)
            addView(accountText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(searchButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
            addView(updateButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(topBar)
            addView(statusText)
            addView(rowsContainer)
        }
        val scroll = ScrollView(this).apply {
            isFocusable = false
            addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)

        refreshAccountText()
        loadFeed(reset = true)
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

    override fun onResume() {
        super.onResume()
        refreshAccountText()
        // 回到首页时刷新云端记录（登录后可能已同步）
        if (AppState.isSignedIn) lifecycleScope.launch { AppState.refreshCloudHistory() }
    }

    private fun refreshAccountText() {
        accountText.text = if (AppState.isSignedIn) "已登录 · 点击管理" else "未登录 · 点击扫码登录（同步手机观看记录）"
    }

    private fun loadFeed(reset: Boolean) {
        if (loading) return
        loading = true
        if (reset) {
            seenSeries.clear()
            sessionId = ""
            rowsContainer.removeAllViews()
        }
        statusText.visibility = View.VISIBLE
        statusText.text = "加载中…"
        // 协程在主线程启动：Feed.fetch / AppState 内部已自行切 IO；拿回结果后要用主线程建卡片
        lifecycleScope.launch {
            try {
                val identity = AppState.identity()
                val page = try {
                    Feed.fetch(currentGenre, if (reset) 0 else lastOffset(), sessionId, seenSeries.toList(), identity)
                } catch (e: Exception) {
                    // 身份可能被上游限流（空响应/业务码），换一个身份重试一次
                    android.util.Log.w("HgTV", "推荐流失败，轮换身份重试：${e.message}")
                    val next = AppState.rotateIdentity()
                    Feed.fetch(currentGenre, if (reset) 0 else lastOffset(), sessionId, seenSeries.toList(), next)
                }
                sessionId = page.sessionId
                if (page.items.isNotEmpty()) {
                    seenSeries.addAll(page.items.map { it.seriesId })
                    addFeedRow(page.items)
                }
                statusText.visibility = View.GONE
            } catch (e: Exception) {
                android.util.Log.e("HgTV", "推荐加载失败", e)
                statusText.text = "推荐加载失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                loading = false
            }
        }
    }

    private fun lastOffset(): Int = seenSeries.size

    private fun addFeedRow(items: List<FeedItem>) {
        val title = TextView(this).apply {
            text = "为你推荐"
            setTextColor(getColor(R.color.hg_text))
            textSize = 19f
            setPadding(32, 16, 32, 8)
        }
        val row = HorizontalScrollView(this).apply {
            isFillViewport = true
            clipChildren = false
            clipToPadding = false
        }
        val rowInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(32, 0, 32, 16)
            clipChildren = false
            clipToPadding = false
        }
        var firstCard: PosterCard? = null
        for (item in items) {
            val card = PosterCard(this)
            card.bind(item.title, item.cover, if (item.episodes > 0) "${item.episodes}集全" else null)
            card.setOnClickListener { openDetail(item.seriesId) }
            if (firstCard == null) firstCard = card
            rowInner.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        }
        row.addView(rowInner)
        rowsContainer.addView(title)
        rowsContainer.addView(row)
        // 先给「为你推荐」第一张卡设初始焦点，再补观看记录行；否则历史行会抢走初始焦点
        if (!initialFocusDone) {
            initialFocusDone = true
            firstCard?.post { firstCard?.requestFocus() }
        }
        addHistoryRowIfNeeded()
    }

    /** 观看记录行：云端优先，本地兜底。 */
    private fun addHistoryRowIfNeeded() {
        val cloud = AppState.cloudHistory
        val local = App.store.loadLocalHistory().values.sortedByDescending { it.updatedAtMs }
        val source = if (cloud.isNotEmpty()) cloud.map { HistoryEntry(it.bookId, it.bookName, it.thumbUrl, "看到第${it.vidIndex}集") }
        else local.map { HistoryEntry(it.bookId, it.bookName, it.thumbUrl, "看到第${it.vidIndex}集") }
        if (source.isEmpty()) return

        val title = TextView(this).apply {
            text = "继续观看"
            setTextColor(getColor(R.color.hg_text))
            textSize = 19f
            setPadding(32, 16, 32, 8)
        }
        val row = HorizontalScrollView(this).apply {
            isFillViewport = true
            clipChildren = false
            clipToPadding = false
        }
        val rowInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(32, 0, 32, 16)
            clipChildren = false
            clipToPadding = false
        }
        var firstHistoryCard: PosterCard? = null
        for (entry in source.take(20)) {
            val card = PosterCard(this)
            card.bind(entry.title, entry.cover, entry.badge)
            card.setOnClickListener { openDetail(entry.seriesId) }
            if (firstHistoryCard == null) firstHistoryCard = card
            rowInner.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        }
        row.addView(rowInner)
        rowsContainer.addView(title)
        rowsContainer.addView(row)
        if (!initialFocusDone) {
            initialFocusDone = true
            firstHistoryCard?.post { firstHistoryCard?.requestFocus() }
        }
    }

    private data class HistoryEntry(val seriesId: String, val title: String, val cover: String, val badge: String)

    private fun openDetail(seriesId: String) {
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra(DetailActivity.EXTRA_SERIES_ID, seriesId)
        })
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()

    companion object {
        const val EXTRA_SEARCH_QUERY = "query"
    }
}