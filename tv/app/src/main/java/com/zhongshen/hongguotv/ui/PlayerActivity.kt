package com.zhongshen.hongguotv.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import android.graphics.Color
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import com.zhongshen.hongguotv.App
import com.zhongshen.hongguotv.AppState
import com.zhongshen.hongguotv.R
import com.zhongshen.hongguotv.core.Bytes
import com.zhongshen.hongguotv.net.CloudHistory
import com.zhongshen.hongguotv.net.Danmaku
import com.zhongshen.hongguotv.net.Episode
import com.zhongshen.hongguotv.net.Playback
import com.zhongshen.hongguotv.net.SeriesApi
import com.zhongshen.hongguotv.net.SeriesDetail
import com.zhongshen.hongguotv.net.Variant
import kotlinx.coroutines.launch
import java.util.UUID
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

    private var player: ExoPlayer? = null
    private var episodeIndex = 0
    private var detail: SeriesDetail? = null
    private var seriesId = ""
    private var pendingStartPositionMs = 0L
    private var danmakuLoadedVid = ""
    /** 当前已交给 ExoPlayer 的 vid。数据源的 open() 在播放器加载线程调用，不能再读 player.currentMediaItem（会触发 wrong thread）。 */
    @Volatile
    private var activeVid = ""
    /** 与 activeVid 同一时刻确定的内容密钥；明文公开源为 null。DRM 回调/加载线程只读这份快照。 */
    @Volatile
    private var activeContentKey: ByteArray? = null
    /** 同一变体的 CENC KID（16 字节）。 */
    @Volatile
    private var activeKeyId: ByteArray? = null

    /** vid -> 片源变体（预取结果缓存，切集时直接取）。 */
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

        root = FrameLayout(this).apply { setBackgroundColor(getColor(R.color.hg_bg)) }
        surfaceView = SurfaceView(this)
        danmakuView = DanmakuView(this)
        statusText = TextView(this).apply {
            setTextColor(getColor(R.color.hg_text))
            textSize = 18f
            setPadding(48, 48, 48, 48)
            visibility = android.view.View.GONE
        }
        // 等比适配容器：竖屏手机剧按高度撑满、左右留黑边；横屏/超宽视频按宽度撑满、上下留黑边，绝不强行拉宽
        aspectFrame = AspectRatioFrameLayout(this).apply {
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
        }
        root.addView(aspectFrame, FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        aspectFrame.addView(surfaceView, FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        aspectFrame.addView(danmakuView, FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(statusText, FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                player?.setVideoSurfaceView(surfaceView)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                player?.clearVideoSurface()
            }
        })

        buildPlayer()
        loadDetailAndPlay()
    }

    private fun buildPlayer() {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)

        // App v5 的 bytevc1 流是标准 CENC(cenc-aes-ctr) MP4。给 ExoPlayer 接 Media3 的 ClearKey DRM：
        // 样本级解密由播放器/MediaCodec 完成（TV 固件自带 libdrmclearkeyplugin.so），数据源只送原始加密字节。
        val drmCallback = object : MediaDrmCallback {
            override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): ByteArray {
                throw UnsupportedOperationException("ClearKey 不需要 provision")
            }

            override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): ByteArray {
                val key = activeContentKey ?: throw IllegalStateException("ClearKey 请求时没有内容密钥")
                val kid = activeKeyId ?: throw IllegalStateException("ClearKey 请求时没有 KID")
                val flags = android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                val keyB64 = android.util.Base64.encodeToString(key, flags)
                val kidB64 = android.util.Base64.encodeToString(kid, flags)
                // W3C ClearKey license（base64url）；Android 8+ 的 ClearKey 插件直接吃这个格式
                val license = """{"keys":[{"kty":"oct","kid":"$kidB64","k":"$keyB64"}],"type":"temporary"}"""
                android.util.Log.i("HgTV", "ClearKey license 生成 uuid=$uuid kid=$kidB64 keyBytes=${key.size} keyHex=${Bytes.toHex(key)}")
                return license.toByteArray(Charsets.UTF_8)
            }
        }
        val drmSessionManager = DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
            .setMultiSession(true)
            .build(drmCallback)
        val mediaSourceFactory = DefaultMediaSourceFactory(httpFactory)
            .setDrmSessionManagerProvider { drmSessionManager }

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

    /** 把 32 位 hex 解成字节；失败返回 null。 */
    private fun hexToBytesOrNull(hex: String): ByteArray? = try {
        if (hex.length % 2 != 0) null else ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    } catch (_: Exception) {
        null
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) onEpisodeEnded()
            updateDanmakuPlaybackState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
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
            statusText.text = "播放出错：${error.errorCodeName}，按返回键重试"
            statusText.visibility = android.view.View.VISIBLE
        }
    }

    private fun loadDetailAndPlay() {
        statusText.text = "加载中…"
        statusText.visibility = android.view.View.VISIBLE
        // 主线程启动：SeriesApi / AppState 内部切 IO，ExoPlayer 与视图必须在主线程操作
        lifecycleScope.launch {
            try {
                val id = seriesId
                val identity = AppState.identity()
                val detail = SeriesApi.fetchSeriesDetail(id, identity)
                this@PlayerActivity.detail = detail
                if (episodeIndex !in detail.episodes.indices) episodeIndex = 0
                // 批量预取：当前集 + 邻居集（无感切集的关键）
                prefetchNeighborhood(episodeIndex)
                playEpisode(episodeIndex, pendingStartPositionMs)
                statusText.visibility = android.view.View.GONE
                // 后台预拉弹幕
                preloadDanmaku(detail, episodeIndex)
            } catch (e: Exception) {
                android.util.Log.e("HgTV", "播放加载失败", e)
                statusText.text = "加载失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    /** 预取当前集与前后各一集的片源（进详情页/切集时调用）。 */
    private fun prefetchNeighborhood(index: Int) {
        val episodes = detail?.episodes ?: return
        val neighbors = listOf(index - 1, index, index + 1).filter { it in episodes.indices }
        val vids = neighbors.map { episodes[it].vid }.filter { it.isNotEmpty() }
        if (vids.isEmpty()) return
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val identity = AppState.identity()
                val result = Playback.fetchBatch(vids, identity)
                prefetch.putAll(result)
            } catch (_: Exception) {
                // 预取失败不阻塞播放，播放时会即时取流
            }
        }
    }

    private fun playEpisode(index: Int, startPositionMs: Long) {
        val episodes = detail?.episodes ?: return
        if (index !in episodes.indices) return
        episodeIndex = index
        val episode = episodes[index]
        // 取流是阻塞网络调用，放到 IO；拿到结果后回到主线程操作 ExoPlayer / 弹幕视图
        lifecycleScope.launch {
            val variant = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { resolveVariant(episode.vid) }
            if (variant == null) {
                statusText.text = "第${index + 1}集片源获取失败"
                statusText.visibility = android.view.View.VISIBLE
                return@launch
            }
            val p = player ?: return@launch
            activeVid = episode.vid
            activeContentKey = variant.contentKey?.let { hexToBytesOrNull(it) }
            activeKeyId = variant.keyId?.let { hexToBytesOrNull(it) }
            android.util.Log.i("HgTV", "开始播放 vid=${episode.vid} quality=${variant.quality} codec=${variant.codec} ${variant.width}x${variant.height} encrypted=${variant.encrypted} hasKey=${activeContentKey != null} kid=${variant.keyId}")
            val item = MediaItem.Builder()
                .setMediaId(episode.vid)
                .setUri(variant.url)
                .setMimeType(MimeTypes.APPLICATION_MP4)
                .build()
            p.setMediaItem(item)
            p.prepare()
            if (startPositionMs > 0 && startPositionMs < variant.estimateDurationMs()) {
                p.seekTo(startPositionMs)
            }
            danmakuView.reset()
            danmakuLoadedVid = ""
            // 预取邻居集（为无感切集做准备）
            prefetchNeighborhood(index)
        }
    }

    /**
     * 取某集片源：优先预取缓存，没有就即时取流。
     * 取流是匿名设备身份放行的；旧身份被上游风控后会返回 HTTP 200 空 body（不是网络错误），
     * 此时自动换一个新身份重试一次（登录 Cookie 与身份无关，保留），仍失败才退官网公开兜底。
     */
    /**
     * 取某集片源：走最新 App v5 路线（openhongguo v0.4.2 同款签名），全量集数、多清晰度（最高 1080p HEVC/CENC）。
     * 取流是匿名设备身份放行的；旧身份被风控会返回 HTTP 200 空 body，此时自动换新身份重试一次（登录 Cookie 保留）。
     * 只有 v5 两次都拿不到片源时才退回官网公开明文预览源（仅部分集可用）。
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
        lifecycleScope.launch {
            // 下一集片源已预取则直接切换，否则现取（IO）；playEpisode 自己会回主线程切播放器
            val variant = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { resolveVariant(episodes[nextIndex].vid) }
            if (variant == null) return@launch
            playEpisode(nextIndex, 0L)
            preloadDanmaku(detail!!, nextIndex)
        }
    }

    private fun updateDanmakuPlaybackState() {
        danmakuView.updatePosition(player?.currentPosition ?: 0L, player?.isPlaying == true)
    }

    private fun preloadDanmaku(detail: SeriesDetail, index: Int) {
        val episodes = detail.episodes
        if (index !in episodes.indices) return
        val episode = episodes[index]
        if (episode.vid.isEmpty() || !Regex("^\\d{6,30}$").matches(episode.vid)) return
        // Danmaku.fetch 内部切 IO；setData 需要回到主线程
        lifecycleScope.launch {
            try {
                val result = Danmaku.fetch(detail.seriesId, episode.vid, null, null)
                if (result.items.isNotEmpty()) danmakuView.setData(result.items)
            } catch (_: Exception) {
                // 弹幕失败不影响播放
            }
        }
    }

    /** 退出/切集时上报当前进度。 */
    private fun reportProgressNow() {
        val p = player ?: return
        val episodes = detail?.episodes ?: return
        if (episodeIndex !in episodes.indices) return
        val position = p.currentPosition
        if (position <= 0) return
        val duration = p.duration.takeIf { it > 0 } ?: 0L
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
        player?.pause()
    }

    override fun onResume() {
        super.onResume()
        player?.play()
    }

    override fun onDestroy() {
        reportProgressNow()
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