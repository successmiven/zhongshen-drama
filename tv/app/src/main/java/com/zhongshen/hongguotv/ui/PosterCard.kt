package com.zhongshen.hongguotv.ui

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import coil.load
import com.zhongshen.hongguotv.R

/**
 * 剧集卡片：竖版封面 + 标题 + 集数角标。首页/详情/历史复用。
 * TV 遥控器聚焦时由外层 RowPresenter 提供放大与描边，这里只负责内容与默认态。
 */
class PosterCard @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val imageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(Color.parseColor("#1A1D24"))
    }
    private val titleView = TextView(context).apply {
        setTextColor(Color.parseColor("#F2F3F5"))
        textSize = 15f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(12, 8, 12, 8)
    }
    private val badgeView = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 12f
        setPadding(10, 4, 10, 4)
        setBackgroundColor(Color.parseColor("#CCFF2E4D"))
        visibility = GONE
    }

    init {
        background = context.getDrawable(R.drawable.card_bg)
        foreground = context.getDrawable(R.drawable.card_focus_ring)
        // 遥控器方向键能停到卡片上，并在获焦时放大 + 抬高 + 红色描边（之前只设置了 onClick，无法聚焦）
        isFocusable = true
        isFocusableInTouchMode = false
        clipToPadding = false
        layoutParams = LayoutParams(dp(160), dp(240))
        setOnFocusChangeListener { _, hasFocus ->
            animate().cancel()
            titleView.setTextColor(if (hasFocus) context.getColor(R.color.hg_accent) else Color.parseColor("#F2F3F5"))
            animate()
                .scaleX(if (hasFocus) 1.08f else 1f)
                .scaleY(if (hasFocus) 1.08f else 1f)
                .translationZ(if (hasFocus) dp(14).toFloat() else 0f)
                .setDuration(if (hasFocus) 140L else 100L)
                .start()
        }
        addView(imageView, LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))
        addView(titleView, LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
            gravity = Gravity.BOTTOM
        })
        addView(badgeView, LayoutParams(dp(56), dp(22)).apply {
            gravity = Gravity.TOP or Gravity.END
            rightMargin = dp(6)
            topMargin = dp(6)
        })
    }

    fun bind(title: String, coverUrl: String, badge: String?) {
        titleView.text = title
        if (coverUrl.isNotEmpty()) {
            imageView.load(coverUrl) {
                crossfade(true)
                placeholder(R.drawable.app_icon)
            }
        } else {
            imageView.setImageResource(R.drawable.app_icon)
        }
        if (badge.isNullOrEmpty()) {
            badgeView.visibility = GONE
        } else {
            badgeView.visibility = VISIBLE
            badgeView.text = badge
        }
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()
}