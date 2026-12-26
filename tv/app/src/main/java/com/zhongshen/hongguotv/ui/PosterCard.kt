package com.zhongshen.hongguotv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.AttributeSet
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.bumptech.glide.Glide
import com.zhongshen.hongguotv.R
import com.zhongshen.hongguotv.hgColor
import com.zhongshen.hongguotv.hgDrawable
import com.zhongshen.hongguotv.legacySafeImageUrl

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
        minWidth = dp(40)
        gravity = Gravity.CENTER
        setBackgroundColor(Color.parseColor("#CCFF2E4D"))
        visibility = GONE
    }

    /** API19 没有 View.setForeground(Drawable)：自绘同样位于内容之上的焦点红环。 */
    private val focusRing: Drawable? = context.hgDrawable(R.drawable.card_focus_ring).mutate()

    init {
        background = context.hgDrawable(R.drawable.card_bg)
        // 遥控器方向键能停到卡片上，并在获焦时放大 + 红色描边。
        isFocusable = true
        // 电视也可能因触摸/系统安装器残留在 touch mode；首屏 cards 必须可由代码 requestFocus 点亮默认焦点。
        isFocusableInTouchMode = true
        clipToPadding = false
        layoutParams = LayoutParams(dp(160), dp(240))
        setOnFocusChangeListener { _, hasFocus ->
            animate().cancel()
            titleView.setTextColor(if (hasFocus) context.hgColor(R.color.hg_accent) else Color.parseColor("#F2F3F5"))
            val motion = animate()
                .scaleX(if (hasFocus) 1.08f else 1f)
                .scaleY(if (hasFocus) 1.08f else 1f)
            // translationZ 是 API21 的阴影属性；KitKat 上只保留等比放大与自绘红环。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                motion.translationZ(if (hasFocus) dp(14).toFloat() else 0f)
            }
            motion.setDuration(if (hasFocus) 140L else 100L).start()
            invalidate()
        }
        addView(imageView, LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))
        addView(titleView, LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
            gravity = Gravity.BOTTOM
        })
        // 角标随文字自适应宽度，完整显示「看到第31集 / 已赞3集 / 112分钟」，不再截成「看到第」。
        addView(badgeView, LayoutParams(LayoutParams.WRAP_CONTENT, dp(24)).apply {
            gravity = Gravity.TOP or Gravity.END
            rightMargin = dp(6)
            topMargin = dp(6)
        })
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!isFocused) return
        val ring = focusRing ?: return
        ring.setBounds(0, 0, width, height)
        ring.state = drawableState
        ring.draw(canvas)
    }

    fun bind(title: String, coverUrl: String, badge: String?) {
        titleView.text = title
        if (coverUrl.isNotEmpty()) {
            Glide.with(context).load(legacySafeImageUrl(coverUrl))
                .placeholder(R.drawable.app_icon)
                .error(R.drawable.app_icon)
                .into(imageView)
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