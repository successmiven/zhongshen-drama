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

    init {
        // 自定义 View 必须显式允许绘制；某些 ROM/主题下默认 willNotDraw 会导致 invalidate 后 onDraw 永不回调
        setWillNotDraw(false)
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 40f }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
    }

    /** 播放器当前位置提供者（主线程调用）。之前只在状态变化时读取一次 position，导致弹幕时钟永远停在 0。 */
    var timeProvider: (() -> Long)? = null

    private var items: List<DanmakuItem> = emptyList()
    private var enabled: Boolean = true
    private var opacity: Float = 0.85f
    private var textSizePx: Float = 40f
    /** 用户字号倍率：小 0.82 / 中 1.0 / 大 1.24，在自动基准字号上缩放。 */
    private var textScale: Float = 1f

    private var positionMs: Long = 0
    private var playing: Boolean = false
    private var lastFrameNs: Long = System.nanoTime()
    private var lastTimeSec: Double = -1.0

    private var nextIndex = 0 // 下一条待发射的弹幕（按时间有序）
    private var spawnLogCount = 0
    private var drawLogCount = 0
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
        if (enabled == value) return
        enabled = value
        active.clear()
        if (value) lastTimeSec = -1.0
        invalidate()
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

    fun isDanmakuEnabled(): Boolean = enabled

    fun reset() {
        nextIndex = 0
        active.clear()
        // 不能清空 scrollLanes 列表本身！车道只在 onSizeChanged 按画布高度创建；setData/reset 只要把占用状态归零。
        // 原实现这里 clear 后 setData→reset 把车道清没了，spawn 永远找不到 lane，日志有“发射”但 active 始终 0。
        scrollLanes.forEach { it.readyAtSec = 0f; it.widthPx = 0f; it.speed = 0f }
        topLanes.clear()
        bottomLanes.clear()
        lastTimeSec = -1.0
        lastFrameNs = System.nanoTime()
    }

    fun updatePosition(ms: Long, isPlaying: Boolean) {
        positionMs = ms
        playing = isPlaying
        if (isPlaying && !isAttachedToWindow) post(frameListener)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameNs = System.nanoTime()
        post(frameListener)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameListener)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeMetrics(w, h)
        topLanes.clear()
        bottomLanes.clear()
    }

    private fun recomputeMetrics(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        textSizePx = max(34f, minOf(w, h) * 0.052f) * textScale
        paint.textSize = textSizePx
        strokePaint.textSize = textSizePx
        strokePaint.strokeWidth = max(3.5f, textSizePx * 0.13f)
        val line = textSizePx * 1.42f
        val scrollCount = max(1, (h * 0.7f / line).toInt())
        // 保留已有 Lane 对象只调整数量；reset 不再清空列表，setTextScale 时也按新字号重建车道
        if (scrollLanes.size != scrollCount) {
            scrollLanes.clear()
            repeat(scrollCount) { scrollLanes.add(Lane()) }
        }
    }

    /** 字号档位切换：清屏并让当前时间窗内弹幕按新字号重新发射。 */
    fun setTextScale(scale: Float) {
        val value = scale.coerceIn(0.7f, 1.5f)
        if (kotlin.math.abs(value - textScale) < 0.001f) return
        textScale = value
        if (width <= 0 || height <= 0) return
        recomputeMetrics(width, height)
        active.clear()
        scrollLanes.forEach { it.readyAtSec = 0f; it.widthPx = 0f; it.speed = 0f }
        topLanes.clear()
        bottomLanes.clear()
        lastTimeSec = -1.0
        spawnLogCount = 0
        drawLogCount = 0
        invalidate()
        android.util.Log.i("HgTV", "弹幕字号切换 scale=$textScale 文字=${textSizePx}px 车道=${scrollLanes.size}")
    }

    private fun tick() {
        val nowNs = System.nanoTime()
        val dtSec = ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.1f)
        lastFrameNs = nowNs
        val latest = timeProvider?.invoke() ?: positionMs
        positionMs = latest
        if (!enabled || width == 0 || !playing) return
        val timeSec = latest / 1000.0

        // seek：大幅跳变时清屏并从新位置重新发射，避免快退后弹幕再也不出现 / 快进后整屏补发
        if (lastTimeSec < 0.0 || timeSec < lastTimeSec - 0.75 || timeSec > lastTimeSec + 3.0) {
            active.clear()
            scrollLanes.forEach { it.readyAtSec = 0f; it.speed = 0f; it.widthPx = 0f }
            topLanes.clear()
            bottomLanes.clear()
            // 保留已经过了时间但仍在 2.5 秒宽容窗口内的弹幕：数据往往比首帧晚到几百毫秒，不能因此吞掉最早几条
            val target = timeSec - 2.5
            var lo = 0; var hi = items.size
            while (lo < hi) { val mid = (lo + hi) / 2; if (items[mid].time < target) lo = mid + 1 else hi = mid }
            nextIndex = lo
            spawnLogCount = 0
            android.util.Log.i("HgTV", "弹幕时钟从 ${String.format("%.2f", timeSec)}s 发射，起始索引=$nextIndex/${items.size} 画布=${width}x$height playing=$playing")
        }
        lastTimeSec = timeSec

        // 发射：time <= 当前播放时间的弹幕进入活跃队列（落后超过 2.5 秒的丢弃）
        while (nextIndex < items.size) {
            val item = items[nextIndex]
            if (item.time > timeSec) break
            nextIndex++
            if (timeSec - item.time > 2.5) continue
            spawn(item)
        }

        // 用真实帧间隔推进（之前固定 1/60 会随掉帧不同步）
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
        if (spawnLogCount < 6) {
            spawnLogCount++
            android.util.Log.i("HgTV", "弹幕发射 t=${"%.2f".format(item.time)}s mode=${item.mode} color=${item.color} text=${item.text.take(24)}")
        }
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
                val line = textSizePx * 1.42f
                val y = 10f + lane * line
                active.add(ActiveDanmaku(item.text, color, "scroll", width.toFloat(), y, textWidth, speed, -1f))
                if (spawnLogCount <= 6) android.util.Log.i("HgTV", "弹幕入队 active=${active.size} lane=$lane lanes=${scrollLanes.size} x=$width y=$y textSize=$textSizePx widthPx=$textWidth speed=$speed")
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
        if (drawLogCount < 6 && active.isNotEmpty()) {
            drawLogCount++
            val d = active.first()
            android.util.Log.i("HgTV", "弹幕onDraw active=${active.size} enabled=$enabled willNotDraw=${willNotDraw()} view=${width}x$height first=(${"%.1f".format(d.x)},${"%.1f".format(d.y)}) ${d.text.take(12)} paintColor=${Integer.toHexString(paint.color)} alpha=${paint.alpha}")
        }
        if (!enabled) return
        paint.alpha = (opacity * 255).toInt()
        strokePaint.alpha = (opacity * 210).toInt()
        for (d in active) {
            paint.color = d.color
            // 先描黑边再填充，亮场景/白底也能看清
            canvas.drawText(d.text, d.x, d.y + textSizePx, strokePaint)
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