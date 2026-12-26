package com.zhongshen.hongguotv.ui

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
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
import com.bumptech.glide.Glide
import com.zhongshen.hongguotv.App
import com.zhongshen.hongguotv.AppState
import com.zhongshen.hongguotv.R
import com.zhongshen.hongguotv.hgColor
import com.zhongshen.hongguotv.hgDrawable
import com.zhongshen.hongguotv.legacySafeImageUrl
import com.zhongshen.hongguotv.net.ContentCache
import com.zhongshen.hongguotv.net.Episode
import com.zhongshen.hongguotv.net.SeriesApi
import com.zhongshen.hongguotv.net.SeriesDetail
import kotlinx.coroutines.launch

/**
 * 详情页：封面 + 简介 + 选集网格。选集点击进播放页。
 * 进入时即预取当前集与邻居集片源（由播放页接力），保证首集秒开。
 */
class DetailActivity : AppCompatActivity() {

    private var seriesId = ""
    private var detail: SeriesDetail? = null

    private lateinit var coverView: ImageView
    private lateinit var titleView: TextView
    private lateinit var metaView: TextView
    private lateinit var introView: TextView
    private lateinit var episodeContainer: LinearLayout
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        seriesId = intent.getStringExtra(EXTRA_SERIES_ID) ?: ""

        coverView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(hgColor(R.color.hg_card))
        }
        titleView = TextView(this).apply {
            setTextColor(hgColor(R.color.hg_text))
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        metaView = TextView(this).apply {
            setTextColor(hgColor(R.color.hg_text_dim))
            textSize = 15f
        }
        introView = TextView(this).apply {
            setTextColor(hgColor(R.color.hg_text_dim))
            textSize = 15f
            setMaxLines(4)
        }
        val playButton = TextView(this).apply {
            text = "▶ 播放"
            setTextColor(hgColor(android.R.color.white))
            textSize = 18f
            setPadding(48, 20, 48, 20)
            background = hgDrawable(R.drawable.card_bg)
            isClickable = true
            isFocusable = true
            setOnClickListener { playEpisode(resumeIndex()) }
        }
        episodeContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        statusText = TextView(this).apply {
            setTextColor(hgColor(R.color.hg_text_dim))
            textSize = 16f
            setPadding(32, 16, 32, 16)
        }

        val leftColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(coverView, LinearLayout.LayoutParams(dp(220), dp(300)))
        }
        val rightColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, 0, 0)
            addView(titleView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(metaView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(introView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            addView(playButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        }
        val topSection = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(32), dp(24), dp(32), dp(16))
            addView(leftColumn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(rightColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        val episodeScroll = HorizontalScrollView(this).apply {
            isFillViewport = true
            addView(episodeContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topSection)
            addView(TextView(this@DetailActivity).apply {
                text = "选集"
                setTextColor(hgColor(R.color.hg_text))
                textSize = 18f
                setPadding(dp(32), dp(8), 0, dp(8))
            })
            addView(episodeScroll)
            addView(statusText)
        }
        val scroll = ScrollView(this).apply {
            addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)

        // 详情页默认把焦点给「播放」按钮，遥控器确认即可播；方向键可下移到选集
        playButton.post { playButton.requestFocus() }
        loadDetail()
    }

    private fun loadDetail() {
        val t0 = SystemClock.elapsedRealtime()
        // 0) 同步读详情+全量分集缓存：命中直接 bind（图片命中 Coil 磁盘缓存），不再等接口/网页
        val cached = ContentCache.loadDetail(applicationContext, seriesId)
        if (cached != null) {
            val ageMs = System.currentTimeMillis() - cached.savedAt
            detail = cached.detail
            bind(cached.detail)
            statusText.visibility = View.GONE
            android.util.Log.i("HgTV", "详情命中磁盘缓存 seriesId=$seriesId 「${cached.detail.title}」全${cached.detail.episodes.size}集 ageMs=$ageMs 首屏=${SystemClock.elapsedRealtime() - t0}ms")
            if (ageMs in 0..ContentCache.DETAIL_TTL_MS) return
            android.util.Log.i("HgTV", "详情缓存过期（>6小时），保留旧内容并后台刷新 seriesId=$seriesId")
        } else {
            statusText.text = "加载详情…"
            statusText.visibility = View.VISIBLE
        }
        // 未命中或过期：网络请求；成功后写缓存并更新界面（与旧缓存完全相同则无需重绑）
        lifecycleScope.launch {
            val t1 = SystemClock.elapsedRealtime()
            try {
                val identity = AppState.identity()
                val detail = SeriesApi.fetchSeriesDetail(seriesId, identity)
                ContentCache.saveDetail(applicationContext, detail)
                android.util.Log.i("HgTV", "详情网络加载完成 seriesId=$seriesId 全${detail.episodes.size}集 耗时=${SystemClock.elapsedRealtime() - t1}ms")
                val changed = this@DetailActivity.detail != detail
                this@DetailActivity.detail = detail
                if (cached == null || changed) bind(detail)
                statusText.visibility = View.GONE
            } catch (e: Exception) {
                android.util.Log.e("HgTV", "详情加载失败", e)
                if (cached != null) {
                    statusText.visibility = View.GONE
                    android.util.Log.w("HgTV", "详情刷新失败，继续显示已有缓存 seriesId=$seriesId")
                } else {
                    statusText.visibility = View.VISIBLE
                    statusText.text = "详情加载失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    private fun bind(detail: SeriesDetail) {
        if (detail.cover.isNotEmpty()) {
            Glide.with(this).load(legacySafeImageUrl(detail.cover)).placeholder(R.drawable.app_icon).error(R.drawable.app_icon).into(coverView)
        } else {
            coverView.setImageResource(R.drawable.app_icon)
        }
        titleView.text = detail.title
        metaView.text = buildString {
            append("全 ${detail.total} 集")
            if (detail.tags.isNotEmpty()) append("  ·  ${detail.tags.joinToString(" / ")}")
        }
        introView.text = detail.description
        renderEpisodes(detail)
    }

    /** 续播位置：优先云端记录，其次本地历史。 */
    private fun resumeIndex(): Int {
        val total = detail?.total ?: 0
        val cloud = AppState.cloudHistory.firstOrNull { it.bookId == seriesId }
        if (cloud != null && cloud.vidIndex in 1..total) return cloud.vidIndex - 1
        val local = App.store.loadLocalHistory()[seriesId]
        if (local != null && local.vidIndex in 1..total) return local.vidIndex - 1
        return 0
    }

    private fun renderEpisodes(detail: SeriesDetail) {
        episodeContainer.removeAllViews()
        val episodes = detail.episodes
        val resume = resumeIndex()
        // 选集多行网格：每行最多 8 个
        for (row in episodes.chunked(8)) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(32), 0, dp(32), dp(8))
            }
            for (episode in row) {
                val cell = TextView(this).apply {
                    gravity = Gravity.CENTER
                    textSize = 16f
                    text = "${episode.index}"
                    setTextColor(hgColor(if (episode.index - 1 == resume) R.color.hg_accent else R.color.hg_text))
                    background = hgDrawable(R.drawable.card_bg)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { playEpisode(episode.index - 1) }
                }
                rowLayout.addView(cell, LinearLayout.LayoutParams(dp(96), dp(64)).apply { marginEnd = dp(8) })
            }
            episodeContainer.addView(rowLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun playEpisode(index: Int) {
        val detail = detail ?: return
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_SERIES_ID, detail.seriesId)
            putExtra(PlayerActivity.EXTRA_EPISODE_INDEX, index)
            putExtra(PlayerActivity.EXTRA_START_POSITION_MS, resumePositionFor(index))
        })
    }

    private fun resumePositionFor(index: Int): Long {
        val cloud = AppState.cloudHistory.firstOrNull { it.bookId == seriesId && it.vidIndex == index + 1 }
        if (cloud != null && cloud.positionMs > 0) return cloud.positionMs
        val local = App.store.loadLocalHistory()[seriesId]
        if (local != null && local.vidIndex == index + 1 && local.positionMs > 0) return local.positionMs
        return 0L
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()

    companion object {
        const val EXTRA_SERIES_ID = "series_id"
    }
}