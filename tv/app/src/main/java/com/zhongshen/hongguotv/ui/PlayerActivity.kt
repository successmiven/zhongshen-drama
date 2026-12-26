package com.zhongshen.hongguotv.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioManager
import android.media.MediaPlayer as NativeMediaPlayer
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import com.zhongshen.hongguotv.App
import com.zhongshen.hongguotv.AppState
import com.zhongshen.hongguotv.R
import com.zhongshen.hongguotv.hgColor
import com.zhongshen.hongguotv.net.CloudHistory
import com.zhongshen.hongguotv.tintIndeterminate
import com.zhongshen.hongguotv.tintSeekBar
import com.zhongshen.hongguotv.net.Danmaku
import com.zhongshen.hongguotv.net.Episode
import com.zhongshen.hongguotv.net.Mp4CencDecryptor
import com.zhongshen.hongguotv.net.Playback
import com.zhongshen.hongguotv.net.SeriesApi
import com.zhongshen.hongguotv.net.SeriesDetail
import com.zhongshen.hongguotv.net.Variant
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 播放页：ExoPlayer 全屏播放 + 预取下一集实现无感切集 + 弹幕覆盖层 + 进度上报。
 *
 * 无感切集策略：进详情页/切集时就批量预取「当前集 + 邻居集」片源（fetchBatch 带缓存），
 * 播放结束前若下一集片源已就绪，直接切换 MediaItem 并 seek 到开头，避免起播空窗。
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var root: FrameLayout
    private lateinit var aspectFrame: AspectRatioFrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var danmakuView: DanmakuView
    private lateinit var statusText: TextView
    private lateinit var loadingOverlay: LinearLayout
    private lateinit var loadingText: TextView
    private lateinit var controlsOverlay: LinearLayout
    private lateinit var danmakuToggle: TextView
    private lateinit var danmakuSizeButton: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var currentTimeView: TextView
    private lateinit var durationTimeView: TextView
    private var controlsVisible = false
    // 控制条可见时当次返回键的 DOWN 会把控制条收起；同时吞掉紧随其后的 UP/重复事件，避免系统把同一次返回误当成退出播放。
    private var swallowedBackKeyCode = -1
    private var lastUserSeekAt = 0L
    private var loadingForVid = ""
    private val uiHandler = Handler(Looper.getMainLooper())
    private val clearTransientStatus = Runnable {
        if (statusText.text.startsWith("正在加载，") || statusText.text.startsWith("已经是")) statusText.visibility = View.GONE
    }

    private var player: ExoPlayer? = null
    /**
     * Android 4.4 的 Media3/MediaCodec 只能看见 OMX 的 AVC 组件，拿不到 Amlogic 固件里的 HEVC 硬解。
     * API19 改用系统 MediaPlayer（走厂商 amplayer 管线）播放同一个本地明文 MP4；API21+ 仍用上面的 ExoPlayer。
     */
    private var legacyPlayer: NativeMediaPlayer? = null
    private var legacyPrepared = false
    private var legacyPausedInBackground = false
    private var episodeIndex = 0
    private var detail: SeriesDetail? = null
    private var seriesId = ""
    private var pendingStartPositionMs = 0L
    private var danmakuLoadedVid = ""
    /** 当前已交给 ExoPlayer 的 vid。数据源的 open() 在播放器加载线程调用，不能再读 player.currentMediaItem（会触发 wrong thread）。 */
    @Volatile
    private var activeVid = ""
    private val prefetch = ConcurrentHashMap<String, List<Variant>>()
    /** 已上报进度的集（避免重复上报）。 */
    private val reportedEpisodes = mutableSetOf<Int>()

    private val loadController by lazy {
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(30_000, 60_000, 2_000, 5_000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        seriesId = intent.getStringExtra(EXTRA_SERIES_ID) ?: ""
        episodeIndex = intent.getIntExtra(EXTRA_EPISODE_INDEX, 0)
        pendingStartPositionMs = intent.getLongExtra(EXTRA_START_POSITION_MS, 0L)
        // 与参考工程 D:\code\安卓\安卓tv\MainActivity.kt 相同：播放页常亮，播放中不再被 TV 系统屏保打断
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        root = FrameLayout(this).apply { setBackgroundColor(hgColor(R.color.hg_bg)) }
        surfaceView = SurfaceView(this)
        danmakuView = DanmakuView(this).apply {
            setDanmakuEnabled(App.store.settings.danmaku)
            setTextScale(danmakuScaleFor(App.store.settings.danmakuSize))
        }
        buildLoadingOverlay()
        buildControlsOverlay()
        statusText = TextView(this).apply {
            setTextColor(hgColor(R.color.hg_text))
            textSize = 18f
            setPadding(48, 48, 48, 48)
            visibility = android.view.View.GONE
        }
        // 等比适配容器：竖屏手机剧按高度撑满、左右留黑边；横屏/超宽视频按宽度撑满、上下留黑边，绝不强行拉宽
        aspectFrame = AspectRatioFrameLayout(this).apply {
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
        }
        // gravity=CENTER 关键：竖屏视频 FIT 后 aspectFrame 宽约 607，父 FrameLayout 默认会把窄子 View 靠左放
        root.addView(
            aspectFrame,
            FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.Gravity.CENTER,
            ),
        )
        aspectFrame.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 弹幕必须放 root 层并排在 aspectFrame(SurfaceView) 之后：和 SurfaceView 同父同层时 SurfaceView 的独立 Surface 会盖住它
        root.addView(danmakuView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(loadingOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(controlsOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(statusText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (useLegacyPlayer()) {
                    try {
                        legacyPlayer?.setDisplay(holder)
                    } catch (e: Exception) {
                        android.util.Log.w("HgTV", "旧机 MediaPlayer 绑定画面失败：${e.javaClass.simpleName}")
                    }
                } else {
                    player?.setVideoSurfaceView(surfaceView)
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (useLegacyPlayer()) {
                    try {
                        legacyPlayer?.setDisplay(null)
                    } catch (_: Exception) {}
                } else {
                    player?.clearVideoSurface()
                }
            }
        })

        buildPlayer()
        danmakuView.timeProvider = { playbackPositionMs() }
        loadDetailAndPlay()
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()

    /** 屏幕中央的加载动效：未预加载的集从取流/解密到首帧 READY 期间显示。 */
    private fun buildLoadingOverlay() {
        val spinner = ProgressBar(this, null, android.R.attr.progressBarStyleLarge).apply {
            isIndeterminate = true
            tintIndeterminate(this, hgColor(R.color.hg_accent))
        }
        loadingText = TextView(this).apply {
            setTextColor(hgColor(R.color.hg_text))
            textSize = 24f
            gravity = Gravity.CENTER
            text = "正在加载…"
        }
        loadingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(72), dp(48), dp(72), dp(48))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(28).toFloat()
                setColor(0xE612151C.toInt())
            }
            visibility = View.GONE
            isFocusable = false
            isClickable = false
        }
        loadingOverlay.addView(spinner, LinearLayout.LayoutParams(dp(88), dp(88)))
        loadingOverlay.addView(loadingText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
    }

    /** 底部控制层：进度条 + 其上方弹幕开关。中键呼出，6 秒无操作/返回键收起。 */
    private fun buildControlsOverlay() {
        danmakuToggle = TextView(this).apply {
            id = View.generateViewId()
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(30), dp(12), dp(30), dp(12))
            isFocusable = true
            isFocusableInTouchMode = false
            setOnFocusChangeListener { _, _ -> updateDanmakuToggleStyle() }
        }
        // 弹幕开关右侧：字号档位（小/中/大），OK 循环切换并持久化
        danmakuSizeButton = TextView(this).apply {
            id = View.generateViewId()
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(30), dp(12), dp(30), dp(12))
            isFocusable = true
            isFocusableInTouchMode = false
            setOnFocusChangeListener { _, _ -> updateDanmakuSizeStyle() }
        }
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            isFocusable = false
        }
        toggleRow.addView(danmakuToggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        toggleRow.addView(danmakuSizeButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(16) })

        currentTimeView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 24f
            typeface = Typeface.MONOSPACE
            text = "00:00"
            setPadding(dp(8), 0, dp(8), 0)
        }
        durationTimeView = TextView(this).apply {
            setTextColor(Color.parseColor("#C9CED8"))
            textSize = 24f
            typeface = Typeface.MONOSPACE
            text = "00:00"
            setPadding(dp(8), 0, dp(8), 0)
        }
        seekBar = SeekBar(this).apply {
            id = View.generateViewId()
            isFocusable = true
            isFocusableInTouchMode = false
            max = 1000
            tintSeekBar(this, hgColor(R.color.hg_accent), Color.parseColor("#596170"), Color.WHITE, 1f)
            setPadding(dp(8), 0, dp(8), 0)
            setOnFocusChangeListener { _, hasFocus -> updateSeekBarStyle(hasFocus) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    lastUserSeekAt = SystemClock.uptimeMillis()
                    val dur = playbackDurationMs()
                    if (dur > 0) {
                        val target = (dur * progress / 1000L).coerceIn(0L, dur)
                        playbackSeekTo(target)
                        currentTimeView.text = formatTime(target)
                    }
                    scheduleHideControls()
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {
                    lastUserSeekAt = SystemClock.uptimeMillis()
                }

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    lastUserSeekAt = 0L
                    scheduleHideControls()
                }
            })
        }
        danmakuToggle.nextFocusRightId = danmakuSizeButton.id
        danmakuSizeButton.nextFocusLeftId = danmakuToggle.id
        danmakuToggle.nextFocusDownId = seekBar.id
        danmakuSizeButton.nextFocusDownId = seekBar.id
        seekBar.nextFocusUpId = danmakuToggle.id

        val progressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
        }
        progressRow.addView(currentTimeView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        progressRow.addView(seekBar, LinearLayout.LayoutParams(0, dp(72), 1f).apply {
            marginStart = dp(20)
            marginEnd = dp(20)
        })
        progressRow.addView(durationTimeView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        controlsOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(72), dp(32), dp(72), dp(42))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0xA6000000.toInt(), 0xEE0A0C11.toInt()),
            )
            visibility = View.GONE
            isFocusable = false
            isClickable = false
        }
        controlsOverlay.addView(toggleRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        controlsOverlay.addView(progressRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        updateDanmakuToggleStyle()
        updateDanmakuSizeStyle()
    }

    private fun normalizedDanmakuSize(value: Int): Int = when {
        value <= 19 -> 18
        value <= 23 -> 22
        else -> 26
    }

    private fun danmakuScaleFor(value: Int): Float = when (normalizedDanmakuSize(value)) {
        18 -> 0.82f
        26 -> 1.24f
        else -> 1.0f
    }

    private fun danmakuSizeLabel(value: Int): String = when (normalizedDanmakuSize(value)) {
        18 -> "小"
        26 -> "大"
        else -> "中"
    }

    /** 字号按钮：低调深色胶囊，只做轻微高亮；位置在弹幕开关右侧。 */
    private fun updateDanmakuSizeStyle() {
        if (!::danmakuSizeButton.isInitialized) return
        val label = danmakuSizeLabel(App.store.settings.danmakuSize)
        val focused = danmakuSizeButton.isFocused
        danmakuSizeButton.text = "字号  $label"
        danmakuSizeButton.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(26).toFloat()
            setColor(if (focused) 0xF03A4252.toInt() else 0xCC232936.toInt())
            setStroke(dp(if (focused) 3 else 2), if (focused) hgColor(R.color.hg_accent) else Color.parseColor("#667080"))
        }
        danmakuSizeButton.setTextColor(if (focused) Color.WHITE else Color.parseColor("#E2E6ED"))
    }

    private fun cycleDanmakuSize() {
        val cur = normalizedDanmakuSize(App.store.settings.danmakuSize)
        val next = when (cur) {
            18 -> 22
            22 -> 26
            else -> 18
        }
        App.store.settings = App.store.settings.copy(danmakuSize = next)
        danmakuView.setTextScale(danmakuScaleFor(next))
        updateDanmakuSizeStyle()
        android.util.Log.i("HgTV", "弹幕字号 -> ${danmakuSizeLabel(next)} (${next}) scale=${danmakuScaleFor(next)}")
    }

    private fun updateDanmakuToggleStyle() {
        if (!::danmakuToggle.isInitialized) return
        val on = danmakuView.isDanmakuEnabled()
        val focused = danmakuToggle.isFocused
        danmakuToggle.text = if (on) "弹幕  开" else "弹幕  关"
        danmakuToggle.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(26).toFloat()
            setColor(if (on) hgColor(R.color.hg_accent) else 0xE62A303C.toInt())
            when {
                focused && on -> setStroke(dp(3), Color.WHITE)
                focused -> setStroke(dp(3), hgColor(R.color.hg_accent))
                !on -> setStroke(dp(2), Color.parseColor("#77808F"))
            }
        }
        danmakuToggle.setTextColor(if (on) Color.WHITE else Color.parseColor("#D7DBE3"))
    }

    /**
     * 进度条获焦只“稍微提亮”：不画外框、不改背景形状，只把进度红/底轨/滑块调亮一档（参考其他 TV 播放器做法）。
     */
    private fun updateSeekBarStyle(hasFocus: Boolean) {
        if (!::seekBar.isInitialized) return
        seekBar.background = null
        if (hasFocus) {
            // API21+ 改 progress/track/thumb 三个 tint；API19 由兼容层给分层 Drawable 上色。
            tintSeekBar(seekBar, Color.parseColor("#FF7386"), Color.parseColor("#8E98A8"), Color.parseColor("#FFFFFFFF"), 1f)
        } else {
            tintSeekBar(seekBar, hgColor(R.color.hg_accent), Color.parseColor("#596170"), Color.parseColor("#F2F3F5"), 0.88f)
        }
    }

    private fun showTransientStatus(message: String) {
        statusText.text = message
        statusText.visibility = View.VISIBLE
        uiHandler.removeCallbacks(clearTransientStatus)
        uiHandler.postDelayed(clearTransientStatus, 1800L)
    }

    /** 遥控上/下键在身边直接切集：上=上一集，下=下一集。预加载命中则瞬时切换，未命中沿用中央加载动效。 */
    private fun switchEpisodeByKey(delta: Int) {
        if (loadingOverlay.visibility == View.VISIBLE) {
            showTransientStatus("正在加载，请稍候…")
            return
        }
        val episodes = detail?.episodes ?: return
        val target = episodeIndex + delta
        if (target !in episodes.indices) {
            showTransientStatus(if (delta < 0) "已经是第一集了" else "已经是最后一集了")
            return
        }
        reportProgressNow()
        android.util.Log.i(
            "HgTV",
            "遥控${if (delta < 0) "上" else "下"}键切集：第${episodeIndex + 1}集 -> 第${target + 1}集 vid=${episodes[target].vid} 预加载缓存=${Mp4CencDecryptor.cachedFile(applicationContext, episodes[target].vid) != null}",
        )
        playEpisode(target, 0L)
    }

    private fun toggleDanmaku() {
        val next = !danmakuView.isDanmakuEnabled()
        App.store.settings = App.store.settings.copy(danmaku = next)
        danmakuView.setDanmakuEnabled(next)
        updateDanmakuToggleStyle()
        android.util.Log.i("HgTV", "弹幕开关 -> ${if (next) "开" else "关"}")
    }

    private fun showControls() {
        if (!hasPlaybackEngine() || loadingOverlay.visibility == View.VISIBLE) return
        controlsVisible = true
        controlsOverlay.visibility = View.VISIBLE
        updateDanmakuToggleStyle()
        updateDanmakuSizeStyle()
        updateControlsProgress()
        seekBar.requestFocus()
        uiHandler.removeCallbacks(progressTicker)
        uiHandler.post(progressTicker)
        scheduleHideControls()
        android.util.Log.i("HgTV", "遥控中键：显示播放控制条 + 弹幕开关")
    }

    private fun hideControls() {
        if (!controlsVisible) return
        controlsVisible = false
        controlsOverlay.visibility = View.GONE
        uiHandler.removeCallbacks(hideControlsRunnable)
        uiHandler.removeCallbacks(progressTicker)
        seekBar.clearFocus()
        danmakuToggle.clearFocus()
        danmakuSizeButton.clearFocus()
        updateSeekBarStyle(false)
        updateDanmakuToggleStyle()
        updateDanmakuSizeStyle()
    }

    private fun scheduleHideControls() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        uiHandler.postDelayed(hideControlsRunnable, 6000L)
    }

    private val hideControlsRunnable = Runnable { if (controlsVisible) hideControls() }

    private val progressTicker = object : Runnable {
        override fun run() {
            if (!controlsVisible) return
            if (SystemClock.uptimeMillis() - lastUserSeekAt > 550L) updateControlsProgress()
            uiHandler.postDelayed(this, 250L)
        }
    }

    private fun updateControlsProgress() {
        val dur = playbackDurationMs()
        if (dur <= 0L || dur == C.TIME_UNSET) return
        val pos = playbackPositionMs().coerceIn(0L, dur)
        durationTimeView.text = formatTime(dur)
        currentTimeView.text = formatTime(pos)
        seekBar.progress = (pos * 1000L / dur).toInt().coerceIn(0, 1000)
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(java.util.Locale.US, "%02d:%02d", m, s)
    }

    private fun showLoading(text: String, vid: String) {
        loadingText.text = text
        loadingForVid = vid
        loadingOverlay.visibility = View.VISIBLE
        loadingOverlay.bringToFront()
    }

    private fun hideLoading(vid: String? = null) {
        if (vid != null && loadingForVid.isNotEmpty() && loadingForVid != vid) return
        loadingOverlay.visibility = View.GONE
        loadingForVid = ""
    }

    private fun showError(message: String) {
        hideLoading()
        statusText.text = message
        statusText.visibility = View.VISIBLE
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        // 回看被收起控制条消耗的那次返回键：连同 UP/长按重复事件一起消费，不能漏给 Activity 触发退出。
        if (swallowedBackKeyCode != -1) {
            if (code == swallowedBackKeyCode) {
                if (event.action == KeyEvent.ACTION_UP) swallowedBackKeyCode = -1
                return true
            }
            swallowedBackKeyCode = -1
        }
        // 控制条显示时，返回键只收起控制条，不退出播放
        if (controlsVisible && (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                hideControls()
                swallowedBackKeyCode = code
            }
            return true
        }
        // 正常观看（控制条未展开）时：上键=上一集，下键=下一集；控制条展开时上下键留给焦点在开关/字号与进度条间移动
        if (!controlsVisible && (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (event.action == KeyEvent.ACTION_UP) return true
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount > 0) return true
                switchEpisodeByKey(if (code == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                return true
            }
        }
        val confirm = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
            code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A
        if (confirm) {
            if (event.action == KeyEvent.ACTION_UP) return true
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount > 0) return true
                if (!controlsVisible) {
                    showControls()
                    return true
                }
                when {
                    danmakuToggle.isFocused -> toggleDanmaku()
                    danmakuSizeButton.isFocused -> cycleDanmakuSize()
                    seekBar.isFocused -> playbackTogglePause()
                    else -> seekBar.requestFocus()
                }
                scheduleHideControls()
                return true
            }
        }
        if (controlsVisible && event.action == KeyEvent.ACTION_DOWN) scheduleHideControls()
        return super.dispatchKeyEvent(event)
    }

    private fun useLegacyPlayer(): Boolean = android.os.Build.VERSION.SDK_INT < 21

    private fun hasPlaybackEngine(): Boolean =
        if (useLegacyPlayer()) legacyPlayer != null && legacyPrepared else player != null

    private fun playbackPositionMs(): Long =
        if (useLegacyPlayer()) runCatching { legacyPlayer?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
        else player?.currentPosition ?: 0L

    private fun playbackDurationMs(): Long =
        if (useLegacyPlayer()) runCatching { legacyPlayer?.duration?.toLong() ?: 0L }.getOrDefault(0L)
        else player?.duration ?: 0L

    private fun playbackIsPlaying(): Boolean =
        if (useLegacyPlayer()) runCatching { legacyPlayer?.isPlaying == true }.getOrDefault(false)
        else player?.isPlaying == true

    private fun playbackSeekTo(positionMs: Long) {
        if (useLegacyPlayer()) {
            runCatching { legacyPlayer?.seekTo(positionMs.coerceAtLeast(0L).toInt()) }
        } else {
            player?.seekTo(positionMs)
        }
    }

    private fun playbackTogglePause() {
        if (useLegacyPlayer()) {
            val mp = legacyPlayer ?: return
            try {
                if (mp.isPlaying) {
                    mp.pause()
                    android.util.Log.i("HgTV", "旧机原生 MediaPlayer 已暂停 vid=$activeVid position=${playbackPositionMs()}ms")
                } else {
                    mp.start()
                    android.util.Log.i("HgTV", "旧机原生 MediaPlayer 继续播放 vid=$activeVid position=${playbackPositionMs()}ms")
                }
            } catch (e: Exception) {
                android.util.Log.w("HgTV", "旧机 MediaPlayer 切换暂停失败：${e.javaClass.simpleName}")
            }
        } else {
            val p = player ?: return
            if (p.isPlaying) p.pause() else p.play()
        }
    }

    /** 释放旧机系统播放器；切集时在创建新实例前调用，回调按实例身份过滤，不会误触发下一集完成。 */
    private fun releaseLegacyPlayer() {
        val mp = legacyPlayer
        legacyPlayer = null
        legacyPrepared = false
        legacyPausedInBackground = false
        if (mp == null) return
        try { mp.setDisplay(null) } catch (_: Exception) {}
        try { mp.setOnPreparedListener(null) } catch (_: Exception) {}
        try { mp.setOnCompletionListener(null) } catch (_: Exception) {}
        try { mp.setOnErrorListener(null) } catch (_: Exception) {}
        try { mp.setOnVideoSizeChangedListener(null) } catch (_: Exception) {}
        try { mp.setOnInfoListener(null) } catch (_: Exception) {}
        try { mp.setOnSeekCompleteListener(null) } catch (_: Exception) {}
        try { mp.reset() } catch (_: Exception) {}
        try { mp.release() } catch (_: Exception) {}
    }

    private fun updateLegacyVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val ratio = width.toFloat() / height.toFloat()
        aspectFrame.setAspectRatio(ratio)
        android.util.Log.i("HgTV", "旧机原生播放器视频尺寸 ${width}x${height} -> aspect=$ratio (FIT 居中不拉伸)")
    }

    /**
     * API19 的播放入口。输入仍是同一份已解密的本地明文 MP4；只替换解码后端，业务/弹幕/切集/进度上报共用。
     * 系统 MediaPlayer 在 JmGO J6 上由 Amlogic amplayer 接管，能解 HEVC Main；ExoPlayer 的 OMX 路径看不到该组件。
     */
    private fun setLegacyMedia(vid: String, uri: android.net.Uri, startPositionMs: Long) {
        releaseLegacyPlayer()
        val mp = NativeMediaPlayer()
        legacyPlayer = mp
        try {
            if (uri.scheme == null || uri.scheme == "file") {
                mp.setDataSource(uri.path)
            } else {
                mp.setDataSource(applicationContext, uri)
            }
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
            val holder = surfaceView.holder
            if (holder.surface != null && holder.surface.isValid) mp.setDisplay(holder)
            mp.setOnPreparedListener { ready ->
                if (legacyPlayer !== ready) return@setOnPreparedListener
                legacyPrepared = true
                val dur = runCatching { ready.duration.toLong() }.getOrDefault(0L)
                if (startPositionMs > 0 && dur > 0 && startPositionMs < dur) {
                    try { ready.seekTo(startPositionMs.toInt()) } catch (_: Exception) {}
                }
                updateLegacyVideoSize(ready.videoWidth, ready.videoHeight)
                try {
                    ready.start()
                    hideLoading(vid)
                    android.util.Log.i(
                        "HgTV",
                        "旧机原生 MediaPlayer 就绪并起播 vid=$vid duration=${dur}ms ${ready.videoWidth}x${ready.videoHeight} start=${startPositionMs}ms engine=amplayer",
                    )
                } catch (e: Exception) {
                    showError("播放启动失败：${e.javaClass.simpleName}")
                    android.util.Log.e("HgTV", "旧机 MediaPlayer start 异常 vid=$vid", e)
                }
            }
            mp.setOnCompletionListener { done ->
                if (legacyPlayer !== done) return@setOnCompletionListener
                legacyPrepared = false
                android.util.Log.i("HgTV", "旧机原生 MediaPlayer 播放完成 vid=$vid，进入自动下一集")
                hideLoading()
                onEpisodeEnded()
            }
            mp.setOnErrorListener { failed, what, extra ->
                if (legacyPlayer !== failed) return@setOnErrorListener true
                legacyPrepared = false
                android.util.Log.e("HgTV", "旧机原生 MediaPlayer 错误 vid=$vid what=$what extra=$extra")
                showError("播放出错（$what/$extra），按返回键重试")
                true
            }
            mp.setOnVideoSizeChangedListener { sized, width, height ->
                if (legacyPlayer !== sized) return@setOnVideoSizeChangedListener
                updateLegacyVideoSize(width, height)
            }
            mp.setOnInfoListener { infoPlayer, what, extra ->
                if (legacyPlayer !== infoPlayer) return@setOnInfoListener false
                if (what == NativeMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    android.util.Log.i("HgTV", "旧机原生 MediaPlayer 首帧已渲染 vid=$vid what=$what")
                    hideLoading(vid)
                } else {
                    android.util.Log.i("HgTV", "旧机原生 MediaPlayer onInfo vid=$vid what=$what extra=$extra")
                }
                false
            }
            mp.setOnSeekCompleteListener { sought ->
                if (legacyPlayer !== sought) return@setOnSeekCompleteListener
                android.util.Log.i("HgTV", "旧机原生 MediaPlayer 跳转完成 vid=$vid position=${playbackPositionMs()}ms")
            }
            mp.prepareAsync()
            android.util.Log.i("HgTV", "旧机原生 MediaPlayer 开始准备 vid=$vid uri=${if (uri.scheme == null || uri.scheme == "file") "本地明文缓存" else "远程明文"} start=${startPositionMs}ms")
        } catch (e: Exception) {
            android.util.Log.e("HgTV", "旧机原生 MediaPlayer 初始化失败 vid=$vid ${e.javaClass.simpleName}", e)
            releaseLegacyPlayer()
            showError("第${episodeIndex + 1}集播放器初始化失败：${e.javaClass.simpleName}")
        }
    }

    private fun buildPlayer() {
        if (useLegacyPlayer()) {
            android.util.Log.i("HgTV", "Android 4.4 播放引擎：系统 MediaPlayer（厂商 amplayer HEVC），不走 ExoPlayer/OMX")
            return
        }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
        // App v5 的整样本 CENC 加密流由 Mp4CencDecryptor 先解成普通明文 MP4 再交给播放器；
        // 这里只负责播放普通 MP4（远程明文公开源或本地解密文件），不再让 Media3 尝试 DRM。
        // DefaultDataSource 同时支持 http(s) 与本地 file://（解密后的缓存 MP4）；直接用 Http 工厂会把 file 当 HTTP 打开失败
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadController)
            .build()
            .apply {
                setRepeatMode(Player.REPEAT_MODE_OFF)
                addListener(playerListener)
                playWhenReady = true
            }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) hideLoading(activeVid)
            if (state == Player.STATE_ENDED) onEpisodeEnded()
            updateDanmakuPlaybackState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) hideLoading(activeVid)
            updateDanmakuPlaybackState()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            val ratio = if (videoSize.height > 0) videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height else 0f
            if (ratio > 0f) {
                aspectFrame.setAspectRatio(ratio)
                android.util.Log.i("HgTV", "视频尺寸 ${videoSize.width}x${videoSize.height} pixelRatio=${videoSize.pixelWidthHeightRatio} -> aspect=$ratio (FIT 居中不拉伸)")
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            showError("播放出错：${error.errorCodeName}，按返回键重试")
        }
    }

    private fun loadDetailAndPlay() {
        statusText.visibility = View.GONE
        showLoading("正在加载剧集…", "detail")
        // 主线程启动：SeriesApi / AppState 内部切 IO，ExoPlayer 与视图必须在主线程操作
        lifecycleScope.launch {
            try {
                val id = seriesId
                val identity = AppState.identity()
                val detail = SeriesApi.fetchSeriesDetail(id, identity)
                this@PlayerActivity.detail = detail
                if (episodeIndex !in detail.episodes.indices) episodeIndex = 0
                playEpisode(episodeIndex, pendingStartPositionMs)
            } catch (e: Exception) {
                android.util.Log.e("HgTV", "播放加载失败", e)
                showError("加载失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /**
     * 后台预取当前/前后集元数据，并把「下一集」下载+解密成明文 MP4 缓存。
     * 当前集播放结束后 auto-next 直接命中缓存零等待；未命中时 playEpisode 中央转圈。
     */
    private fun prefetchNeighborhood(index: Int) {
        val detail = detail ?: return
        val episodes = detail.episodes
        val neighbors = listOf(index - 1, index, index + 1).filter { it in episodes.indices }
        val vids = neighbors.map { episodes[it].vid }.filter { it.isNotEmpty() }
        val nextIndex = index + 1
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (vids.isNotEmpty()) {
                try {
                    val result = Playback.fetchBatch(vids, AppState.identity())
                    prefetch.putAll(result)
                    android.util.Log.i("HgTV", "邻居片源预取完成 request=$vids got=${result.keys}")
                } catch (e: Exception) {
                    android.util.Log.w("HgTV", "邻居片源预取首轮失败：${e.message}")
                }
                // 进播放页时若当前集直接命中明文缓存，没有走 resolveVariant 的换身份；这里为预取补一次轮换
                val missing = vids.filter { prefetch[it] == null }
                if (missing.isNotEmpty()) {
                    try {
                        val result2 = Playback.fetchBatch(missing, AppState.rotateIdentity())
                        prefetch.putAll(result2)
                        android.util.Log.i("HgTV", "邻居片源预取换身份重试 got=${result2.keys}")
                    } catch (e: Exception) {
                        android.util.Log.w("HgTV", "邻居片源预取重试失败：${e.message}")
                    }
                }
            }
            if (nextIndex !in episodes.indices) return@launch
            try {
                val nextEp = episodes[nextIndex]
                if (Mp4CencDecryptor.cachedFile(applicationContext, nextEp.vid) != null) {
                    android.util.Log.i("HgTV", "下一集预加载：已在明文缓存 ep=${nextIndex + 1} vid=${nextEp.vid}")
                    return@launch
                }
                val variants = prefetch[nextEp.vid] ?: return@launch
                val nextVariant = Playback.pickVariant(variants) ?: return@launch
                if (!nextVariant.encrypted) return@launch
                android.util.Log.i("HgTV", "下一集预加载开始 ep=${nextIndex + 1} vid=${nextEp.vid} ${nextVariant.quality} ${nextVariant.width}x${nextVariant.height}")
                val t0 = SystemClock.elapsedRealtime()
                val file = Mp4CencDecryptor.prepare(applicationContext, nextVariant, nextEp.vid, USER_AGENT)
                android.util.Log.i("HgTV", "下一集预加载${if (file != null) "完成" else "失败"} ep=${nextIndex + 1} vid=${nextEp.vid} size=${file?.length() ?: 0} 耗时=${SystemClock.elapsedRealtime() - t0}ms")
            } catch (e: Exception) {
                android.util.Log.w("HgTV", "下一集预加载异常：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** 统一设置本地明文/远程明文 MediaItem；本地解密文件用 file://，由 DefaultDataSource 读取。API19 交给系统 MediaPlayer。 */
    private fun setMediaAndPrepare(p: ExoPlayer?, vid: String, uri: android.net.Uri, startPositionMs: Long, estimateDurationMs: Long = 300_000L) {
        if (useLegacyPlayer()) {
            setLegacyMedia(vid, uri, startPositionMs)
            return
        }
        if (p == null) return
        val item = MediaItem.Builder()
            .setMediaId(vid)
            .setUri(uri)
            .setMimeType(MimeTypes.APPLICATION_MP4)
            .build()
        p.setMediaItem(item)
        p.prepare()
        if (startPositionMs > 0 && startPositionMs < estimateDurationMs) p.seekTo(startPositionMs)
    }

    private fun playEpisode(index: Int, startPositionMs: Long) {
        val detail = detail ?: return
        val episodes = detail.episodes
        if (index !in episodes.indices) return
        episodeIndex = index
        val ep = episodes[index]
        val preloaded = Mp4CencDecryptor.cachedFile(applicationContext, ep.vid)
        if (preloaded != null) hideLoading() else showLoading("正在加载第${index + 1}集…", ep.vid)

        lifecycleScope.launch {
            // 1) 后台已预加载出明文缓存：直接起播，不等网络、不显示加载动效（无感切下一集）
            if (preloaded != null) {
                activeVid = ep.vid
                statusText.visibility = View.GONE
                danmakuView.setData(emptyList())
                danmakuLoadedVid = ""
                android.util.Log.i("HgTV", "开始播放 vid=${ep.vid} ep=${index + 1} source=预加载明文缓存命中 ${preloaded.name} ${preloaded.length()}B")
                setMediaAndPrepare(player, ep.vid, android.net.Uri.fromFile(preloaded), startPositionMs)
                preloadDanmaku(detail, index)
                prefetchNeighborhood(index)
                return@launch
            }
            // 2) 没命中预加载：中央转圈，直到 resolve -> CENC 解密 -> ExoPlayer READY 才隐藏
            try {
                val variant = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { resolveVariant(ep.vid) }
                if (variant == null) {
                    showError("第${index + 1}集片源获取失败")
                    return@launch
                }
                // 兜底远程明文/加密变体：若解密前的等待期间后台恰好完成同一集，prepare 会同步等锁后直接命中缓存
                val localFile = if (variant.encrypted) {
                    val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        Mp4CencDecryptor.prepare(applicationContext, variant, ep.vid, USER_AGENT)
                    }
                    if (file == null) {
                        showError("第${index + 1}集片源解密失败")
                        return@launch
                    }
                    file
                } else null
                activeVid = ep.vid
                statusText.visibility = View.GONE
                danmakuView.setData(emptyList())
                danmakuLoadedVid = ""
                android.util.Log.i(
                    "HgTV",
                    "开始播放 vid=${ep.vid} ep=${index + 1} quality=${variant.quality} codec=${variant.codec} ${variant.width}x${variant.height} " +
                        "source=${if (localFile != null) "App v5 CENC→本地明文 ${localFile.name} ${localFile.length()}B（未预加载）" else "远程明文 ${variant.url.take(80)}"}",
                )
                val itemUri = if (localFile != null) android.net.Uri.fromFile(localFile) else android.net.Uri.parse(variant.url)
                setMediaAndPrepare(player, ep.vid, itemUri, startPositionMs, variant.estimateDurationMs())
                preloadDanmaku(detail, index)
                prefetchNeighborhood(index)
            } catch (e: Exception) {
                android.util.Log.e("HgTV", "第${index + 1}集播放准备异常", e)
                showError("第${index + 1}集加载失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /**
     * 取某集片源：走最新 App v5 路线（openhongguo v0.4.2 同款签名），全量集数、多清晰度（最高 1080p HEVC/CENC）。
     * 取流是匿名设备身份放行的；旧身份被风控会返回 HTTP 200 空 body（不是网络错误），
     * 此时自动换一个新身份重试一次（登录 Cookie 与身份无关，保留），仍失败才退官网公开兜底。
     */
    private suspend fun resolveVariant(vid: String): Variant? {
        prefetch[vid]?.let { cached -> return Playback.pickVariant(cached) }
        var lastError: Exception? = null
        for (attempt in 0 until 2) {
            try {
                val identity = if (attempt == 0) AppState.identity() else AppState.rotateIdentity()
                val result = Playback.fetchBatch(listOf(vid), identity)
                val variants = result[vid]
                if (variants != null) {
                    prefetch[vid] = variants
                    val picked = Playback.pickVariant(variants)
                    android.util.Log.i("HgTV", "取流命中 App v5 vid=$vid 档位=${picked?.quality} ${picked?.width}x${picked?.height} codec=${picked?.codec} key=${picked?.contentKey != null} kid=${picked?.keyId}")
                    return picked
                }
                android.util.Log.w("HgTV", "取流无结果（第${attempt + 1}次） vid=$vid device=${identity.deviceId}，将换身份重试")
            } catch (e: Exception) {
                lastError = e
                android.util.Log.w("HgTV", "取流异常（第${attempt + 1}次） vid=$vid：${e.message}")
            }
        }
        // 最终兜底：官网公开明文预览（仅前几集大概率有；正常全量集不会走这里）
        val publicUrl = try {
            SeriesApi.fetchFallbackPlayInfo(vid)
        } catch (_: Exception) {
            null
        }
        if (!publicUrl.isNullOrEmpty()) {
            android.util.Log.w("HgTV", "App v5 均失败，退回官网公开明文源（可能仅预览） vid=$vid lastError=${lastError?.message}")
            val variant = Variant(vid, publicUrl, listOf(publicUrl), "h264", "public", 0, 0, 0, null)
            prefetch[vid] = listOf(variant)
            return variant
        }
        lastError?.let { android.util.Log.w("HgTV", "v5 与公开明文源都取流失败 vid=$vid：${it.message}") }
        return null
    }

    /** 本集结束：自动切下一集（若预取就绪则无感切换）。 */
    private fun onEpisodeEnded() {
        val episodes = detail?.episodes ?: return
        reportProgressNow()
        if (!App.store.settings.autoNext) return
        val nextIndex = episodeIndex + 1
        if (nextIndex >= episodes.size) return
        android.util.Log.i("HgTV", "本集播放结束，自动切下一集 ep=${nextIndex + 1}，明文缓存=${Mp4CencDecryptor.cachedFile(applicationContext, episodes[nextIndex].vid) != null}")
        // playEpisode 自己判断下一集预加载缓存并切换；未预加载会显示中央加载动效
        playEpisode(nextIndex, 0L)
    }

    private fun updateDanmakuPlaybackState() {
        danmakuView.updatePosition(playbackPositionMs(), playbackIsPlaying())
    }

    private fun preloadDanmaku(detail: SeriesDetail, index: Int) {
        val episodes = detail.episodes
        if (index !in episodes.indices) return
        val episode = episodes[index]
        if (episode.vid.isEmpty() || !Regex("^\\d{6,30}$").matches(episode.vid)) return
        // Danmaku.fetch 内部切 IO；setData 需要回到主线程
        lifecycleScope.launch {
            try {
                val stored = App.store.identity
                val result = Danmaku.fetch(detail.seriesId, episode.vid, stored?.deviceId, stored?.iid)
                android.util.Log.i(
                    "HgTV",
                    "弹幕加载 vid=${episode.vid} ok=${result.ok} total=${result.total} truncated=${result.truncated} partial=${result.partial} error=${result.error} " +
                        "first=${result.items.take(3).joinToString { "${"%.2f".format(it.time)}s:${it.text.take(12)}/${it.mode}" }}",
                )
                // 切集后旧请求才回来：不能把上一集的弹幕盖到新一集上
                if (activeVid != episode.vid || episodeIndex != index) {
                    android.util.Log.i("HgTV", "弹幕加载结果已过期跳过 vid=${episode.vid} active=$activeVid")
                    return@launch
                }
                danmakuLoadedVid = episode.vid
                danmakuView.setData(if (result.items.isNotEmpty()) result.items else emptyList())
                danmakuView.setDanmakuEnabled(App.store.settings.danmaku)
                if (result.items.isNotEmpty()) updateDanmakuPlaybackState()
            } catch (e: Exception) {
                android.util.Log.w("HgTV", "弹幕加载异常 vid=${episode.vid}：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** 退出/切集时上报当前进度。 */
    private fun reportProgressNow() {
        if (useLegacyPlayer()) {
            if (legacyPlayer == null) return
        } else if (player == null) return
        val episodes = detail?.episodes ?: return
        if (episodeIndex !in episodes.indices) return
        val position = playbackPositionMs()
        if (position <= 0) return
        val duration = playbackDurationMs().takeIf { it > 0 } ?: 0L
        val episode = episodes[episodeIndex]
        val item = CloudHistory(
            bookId = seriesId,
            bookName = detail?.title ?: "",
            thumbUrl = detail?.cover ?: "",
            vidIndex = episodeIndex + 1,
            vid = episode.vid,
            episodeCount = episodes.size,
            positionMs = position,
            durationMs = duration,
            updatedAtMs = System.currentTimeMillis(),
        )
        lifecycleScope.launch { AppState.reportProgress(item) }
    }

    override fun onBackPressed() {
        reportProgressNow()
        super.onBackPressed()
    }

    override fun onPause() {
        super.onPause()
        if (useLegacyPlayer()) {
            val mp = legacyPlayer
            if (mp != null && legacyPrepared) {
                legacyPausedInBackground = playbackIsPlaying()
                try { mp.pause() } catch (_: Exception) {}
            }
        } else {
            player?.pause()
        }
    }

    override fun onResume() {
        super.onResume()
        if (useLegacyPlayer()) {
            if (legacyPausedInBackground && legacyPrepared) {
                legacyPausedInBackground = false
                try { legacyPlayer?.start() } catch (_: Exception) {}
            }
        } else {
            player?.play()
        }
    }

    override fun onDestroy() {
        reportProgressNow()
        uiHandler.removeCallbacksAndMessages(null)
        releaseLegacyPlayer()
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_EPISODE_INDEX = "episode_index"
        const val EXTRA_START_POSITION_MS = "start_position_ms"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

        /** 粗略估算时长（取流阶段没有精确时长，用于判断起始位置是否合理）。 */
        private fun Variant.estimateDurationMs(): Long = 300_000L // 短剧单集一般 5 分钟内
    }
}