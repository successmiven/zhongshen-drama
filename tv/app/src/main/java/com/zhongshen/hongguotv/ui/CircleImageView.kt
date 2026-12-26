package com.zhongshen.hongguotv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.util.AttributeSet
import android.widget.ImageView

/**
 * 圆形头像：不依赖 API21 的 clipToOutline，直接在 Canvas 上裁剪圆形。
 * 用在 Android 4.4.2 兼容线（API19）的已登录账号头像。
 */
class CircleImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ImageView(context, attrs) {
    private val circularClip = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) {
            super.onDraw(canvas)
            return
        }
        circularClip.reset()
        circularClip.addCircle(w / 2f, h / 2f, minOf(w, h) / 2f, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(circularClip)
        super.onDraw(canvas)
        canvas.restoreToCount(save)
    }
}
