package com.zhongshen.hongguotv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.zhongshen.hongguotv.net.DanmakuItem
import kotlin.math.max

/**
 * 弹幕覆盖层（TV 版不做 ASS 烧录，直接在播放器上层渲染）。
 * 滚动弹幕从右到左、顶部/底部固定弹幕，车道防重叠，语义对齐 PC 版 ass.js：
 * 滚动 9 秒横穿、固定 4 秒、滚动区占高度 70%、固定区最多 3 条。
 */
class DanmakuView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private class ActiveDanmaku(
        val text: String,
        val color: Int,
        val mode: String,
        var x: Float,
        var y: Float,
        val widthPx: Float,
        val speedPxPerSec: Float,
        var lifeSec: Float, // 固定弹幕用；滚动弹幕为 -1
    )

    private data class Lane(var readyAtSec: Float = 0f, var widthPx: Float = 0f, var speed: Float = 0f)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 40f }

    private var items: List<DanmakuItem> = emptyList()
    private var enabled: Boolean = true
    private var opacity: Float = 0.85f
    private var textSizePx: Float = 40f

    private var positionMs: Long = 0
    private var playing: Boolean = false

    private var nextIndex = 0 // 下一条待发射的弹幕（按时间有序）
    private val active = mutableListOf<ActiveDanmaku>()
    private val scrollLanes = mutableListOf<Lane>()
    private val topLanes = mutableListOf<Float>() // 占用结束时间
    private val bottomLanes = mutableListOf<Float>()

    private val frameListener = object : Runnable {
        override fun run() {
            tick()
            postOnAnimation(this)
        }
    }

    fun setDanmakuEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            active.clear()
            invalidate()
        }
    }

    fun setOpacity(value: Float) {
        opacity = value.coerceIn(0.1f, 1f)
        invalidate()
    }

    fun setData(data: List<DanmakuItem>) {
        items = data.sortedBy { it.time }
        reset()
        invalidate()
    }

    fun reset() {
        nextIndex = 0
        active.clear()
        scrollLanes.clear()
        topLanes.clear()
        bottomLanes.clear()
    }

    fun updatePosition(ms: Long, isPlaying: Boolean) {
        positionMs = ms
        playing = isPlaying
        if (playing && !isAttachedToWindow) post(frameListener)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post(frameListener)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameListener)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        textSizePx = max(28f, minOf(w, h) * 0.038f)
        paint.textSize = textSizePx
        val line = textSizePx * 1.35f
        val scrollCount = max(1, (h * 0.7f / line).toInt())
        scrollLanes.clear()
        repeat(scrollCount) { scrollLanes.add(Lane()) }
        topLanes.clear()
        bottomLanes.clear()
    }

    private fun tick() {
        if (!enabled || width == 0) return
        val dtSec = 1f / 60f // 近似帧间隔（postOnAnimation ~60fps）
        val timeSec = positionMs / 1000.0

        // 发射：time <= 当前播放时间的弹幕进入活跃队列（落后超过 3 秒的丢弃）
        while (nextIndex < items.size) {
            val item = items[nextIndex]
            if (item.time > timeSec) break
            nextIndex++
            if (timeSec - item.time > 3.0) continue
            spawn(item)
        }

        // 推进
        var i = active.size - 1
        while (i >= 0) {
            val d = active[i]
            if (d.mode == "scroll") {
                d.x -= d.speedPxPerSec * dtSec
                if (d.x + d.widthPx < 0) active.removeAt(i)
            } else {
                d.lifeSec -= dtSec
                if (d.lifeSec <= 0) active.removeAt(i)
            }
            i--
        }
        invalidate()
    }

    private fun spawn(item: DanmakuItem) {
        val textWidth = measureText(item.text)
        val color = parseColor(item.color)
        when (item.mode) {
            "top", "bottom" -> {
                val isTop = item.mode == "top"
                val pool = if (isTop) topLanes else bottomLanes
                val line = textSizePx * 1.35f
                val maxLanes = 3
                var lane = pool.indexOfFirst { it <= positionMs / 1000.0 }
                if (lane < 0 && pool.size < maxLanes) {
                    lane = pool.size
                    pool.add(0f)
                }
                if (lane < 0) return
                pool[lane] = (positionMs / 1000.0 + 4.0).toFloat()
                val y = if (isTop) 10f + lane * line else height - 10f - (lane + 1) * line
                active.add(ActiveDanmaku(item.text, color, item.mode, (width - textWidth) / 2f, y, textWidth, 0f, 4f))
            }
            else -> {
                // 滚动：找一条能让路的道
                val speed = max(70f, (width + textWidth) / 9f)
                val timeSec = positionMs / 1000.0
                var lane = -1
                for (idx in scrollLanes.indices) {
                    val l = scrollLanes[idx]
                    val tailClear = if (l.speed > 0) l.readyAtSec else 0f
                    val noCatchUp = if (l.speed > 0) {
                        l.readyAtSec + (width + l.widthPx) / l.speed - width / speed
                    } else 0f
                    if (max(tailClear, noCatchUp) <= timeSec) {
                        lane = idx
                        break
                    }
                }
                if (lane < 0) return
                val l = scrollLanes[lane]
                l.readyAtSec = timeSec.toFloat()
                l.widthPx = textWidth
                l.speed = speed
                val line = textSizePx * 1.35f
                val y = 10f + lane * line
                active.add(ActiveDanmaku(item.text, color, "scroll", width.toFloat(), y, textWidth, speed, -1f))
            }
        }
    }

    private fun measureText(text: String): Float {
        // 全角按 1、半角按 0.55 估算（对齐 ass.js textWidth）
        var units = 0.0
        for (ch in text) units += if (isFullWidth(ch.code)) 1.0 else 0.55
        return (units * textSizePx).toFloat()
    }

    private fun isFullWidth(code: Int): Boolean {
        for (r in FULL_WIDTH_RANGES) if (code in r) return true
        return false
    }

    private fun parseColor(value: String): Int = try {
        Color.parseColor(value)
    } catch (_: Exception) {
        Color.WHITE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!enabled) return
        paint.alpha = (opacity * 255).toInt()
        for (d in active) {
            paint.color = d.color
            canvas.drawText(d.text, d.x, d.y + textSizePx, paint)
        }
    }

    private companion object {
        // CJK 全角字符区段（对齐 ass.js FULL_WIDTH 正则）
        val FULL_WIDTH_RANGES = listOf(
            0x1100..0x115F, 0x2E80..0x303E, 0x3041..0x33FF, 0x3400..0x4DBF,
            0x4E00..0x9FFF, 0xA000..0xA4CF, 0xAC00..0xD7A3, 0xF900..0xFAFF,
            0xFE30..0xFE4F, 0xFF00..0xFF60, 0xFFE0..0xFFE6,
        )
    }
}