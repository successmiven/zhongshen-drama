package com.zhongshen.hongguotv

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.widget.ProgressBar
import android.widget.SeekBar
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat

/**
 * Android 4.4.2 兼容层：平台 getColor/getDrawable（API21/23）改用 AndroidX 回移实现。
 * 这些扩展只能在 Android 4.4 兼容线上替代 `Context.getColor/getDrawable`。
 */

fun Context.hgColor(@ColorRes id: Int): Int = ContextCompat.getColor(this, id)

fun Context.hgDrawable(@DrawableRes id: Int): Drawable =
    AppCompatResources.getDrawable(this, id) ?: ColorDrawable(Color.TRANSPARENT)

/**
 * Android 4.4 的 BitmapFactory 不认识 HEIC（不少红果封面签名地址以 ~tplv-...heic 结尾）。
 * 只对字节域名改为官方公开 CDN 同路径的 JPEG 模板（实测 HTTP200 image/jpeg）；其它域名/普通图片原样返回。
 */
fun legacySafeImageUrl(url: String, sdkInt: Int = Build.VERSION.SDK_INT): String {
    if (sdkInt >= 20) return url
    val text = url.trim()
    if (text.isEmpty() || !text.contains("~tplv-")) return text
    return try {
        val uri = java.net.URI(text)
        val host = uri.host?.lowercase().orEmpty()
        if (!Regex("(^|\\.)(fqnovelpic\\.com|byteimg\\.com)$").containsMatchIn(host)) return text
        val path = uri.rawPath.orEmpty()
        val base = path.substringBefore("~")
        if (base.isEmpty()) return text
        "https://p3-novel.byteimg.com$base~tplv-shrink:400:0.jpeg"
    } catch (_: Exception) {
        text
    }
}

/** API21 的 ProgressBar tint List 在 KitKat 不存在：运行时分支，API19 改为给 drawable 上色。 */
fun tintIndeterminate(bar: ProgressBar, color: Int) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        bar.indeterminateTintList = ColorStateList.valueOf(color)
        return
    }
    val raw = bar.indeterminateDrawable?.mutate() ?: return
    val wrapped = DrawableCompat.wrap(raw)
    DrawableCompat.setTintList(wrapped, ColorStateList.valueOf(color))
    bar.indeterminateDrawable = wrapped
}

/**
 * SeekBar 获焦轻提亮样式。API21+ 直接设置三类 tintList；
 * API19 没有这些 setter，按 LayerDrawable 的 progress/background/thumb 子层分别上色。
 */
@Suppress("DEPRECATION")
fun tintSeekBar(bar: SeekBar, progressColor: Int, trackColor: Int, thumbColor: Int, alpha: Float) {
    bar.alpha = alpha
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        bar.progressTintList = ColorStateList.valueOf(progressColor)
        bar.progressBackgroundTintList = ColorStateList.valueOf(trackColor)
        bar.thumbTintList = ColorStateList.valueOf(thumbColor)
        return
    }
    val original = bar.progressDrawable
    val layers = original?.mutate() as? LayerDrawable
    if (layers != null) {
        fun tintLayer(id: Int, color: Int) {
            val layer = layers.findDrawableByLayerId(id) ?: return
            val wrapped = DrawableCompat.wrap(layer.mutate())
            DrawableCompat.setTintList(wrapped, ColorStateList.valueOf(color))
            layers.setDrawableByLayerId(id, wrapped)
        }
        tintLayer(android.R.id.background, trackColor)
        tintLayer(android.R.id.progress, progressColor)
        tintLayer(android.R.id.secondaryProgress, progressColor)
        bar.progressDrawable = layers
    } else if (original != null) {
        // 极少数 ROM 的 SeekBar 绘制不是分层 Drawable：至少保证进度整体可见。
        val wrapped = DrawableCompat.wrap(original.mutate())
        DrawableCompat.setTintList(wrapped, ColorStateList.valueOf(progressColor))
        bar.progressDrawable = wrapped
    }
    val thumb = bar.thumb
    if (thumb != null) {
        val wrapped = DrawableCompat.wrap(thumb.mutate())
        DrawableCompat.setTintList(wrapped, ColorStateList.valueOf(thumbColor))
        bar.thumb = wrapped
    }
}
