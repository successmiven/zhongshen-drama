package com.zhongshen.hongguotv.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.zhongshen.hongguotv.R
import com.zhongshen.hongguotv.hgColor
import com.zhongshen.hongguotv.hgDrawable
import com.zhongshen.hongguotv.net.SeriesApi
import kotlinx.coroutines.launch

/**
 * 搜索页：输入关键词 -> 官网搜索接口 -> 卡片网格。
 * TV 遥控器：确认键唤起输入法搜索，方向键移动焦点。
 */
class SearchActivity : AppCompatActivity() {

    private lateinit var inputView: EditText
    private lateinit var resultsContainer: LinearLayout
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        inputView = EditText(this).apply {
            setTextColor(hgColor(R.color.hg_text))
            setHintTextColor(hgColor(R.color.hg_text_dim))
            textSize = 18f
            setHint("搜索短剧…")
            setPadding(32, 20, 32, 20)
            background = hgDrawable(R.drawable.card_bg)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ ->
                doSearch()
                true
            }
        }
        val searchButton = TextView(this).apply {
            text = "搜索"
            setTextColor(hgColor(R.color.hg_text))
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(14), dp(32), dp(14))
            background = hgDrawable(R.drawable.card_bg)
            isClickable = true
            isFocusable = true
            setOnClickListener { doSearch() }
        }
        statusText = TextView(this).apply {
            setTextColor(hgColor(R.color.hg_text_dim))
            textSize = 16f
            setPadding(32, 8, 32, 8)
        }
        resultsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
            addView(inputView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(searchButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            addView(statusText)
            addView(resultsContainer)
        }
        val scroll = ScrollView(this).apply {
            clipChildren = false
            clipToPadding = false
            addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)

        inputView.requestFocus()
        // 支持从首页 intent 或 adb 预填关键词：am start ... --es query "闪婚"
        val initialQuery = intent.getStringExtra(EXTRA_QUERY)?.trim().orEmpty()
        if (initialQuery.isNotEmpty()) {
            inputView.setText(initialQuery)
            inputView.setSelection(initialQuery.length)
            doSearch()
        }
    }

    companion object {
        const val EXTRA_QUERY = "query"
    }

    private fun doSearch() {
        val keyword = inputView.text.toString().trim()
        if (keyword.isEmpty()) return
        statusText.text = "搜索中…"
        resultsContainer.removeAllViews()
        // 主线程启动，AppState.identity / SeriesApi.search 内部自行切 IO；结果回来后在主线程渲染
        lifecycleScope.launch {
            try {
                val identity = com.zhongshen.hongguotv.AppState.identity()
                val results = SeriesApi.search(keyword, identity)
                if (results.isEmpty()) {
                    statusText.text = "没有找到相关短剧"
                    return@launch
                }
                statusText.visibility = View.GONE
                renderResults(results)
            } catch (e: Exception) {
                android.util.Log.e("HgTV", "搜索失败", e)
                statusText.text = "搜索失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun renderResults(results: List<com.zhongshen.hongguotv.net.SearchResult>) {
        // 每行 4 个卡片
        var firstCard: PosterCard? = null
        for (row in results.chunked(4)) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(16))
                clipChildren = false
                clipToPadding = false
            }
            for (item in row) {
                val card = PosterCard(this)
                card.bind(item.title, item.cover, if (item.episodeCount > 0) "${item.episodeCount}集全" else item.heat)
                card.setOnClickListener {
                    startActivity(Intent(this, DetailActivity::class.java).apply {
                        putExtra(DetailActivity.EXTRA_SERIES_ID, item.seriesId)
                    })
                }
                if (firstCard == null) firstCard = card
                rowLayout.addView(card, LinearLayout.LayoutParams(dp(160), dp(240)).apply { marginEnd = dp(12) })
            }
            resultsContainer.addView(rowLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // 搜索结果出来后把遥控器焦点放到第一张卡片上，方向键即可左右选剧
        firstCard?.post { firstCard?.requestFocus() }
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()
}