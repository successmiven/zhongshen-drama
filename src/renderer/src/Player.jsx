import { useEffect, useRef, useState } from 'react';
import DanmakuLayer from './DanmakuLayer.jsx';
import { canPlayHevc, formatTime, phaseLabel } from './utils.js';

const SERIES_FIELDS = series => ({
  seriesId: series.seriesId,
  title: series.title,
  cover: series.cover,
  total: series.total,
});

const RATES = [0.75, 1, 1.25, 1.5, 2];
const clamp = (value, min, max) => Math.max(min, Math.min(max, value));

/** 上游限流类错误：等窗口过去会自己好，适合自动退避重试。 */
const isUpstreamBusy = message => /空响应|判重|限流|未发货/.test(String(message || ''));

export default function Player({
  series,
  startIndex,
  resumeAt = 0,
  quality = 'auto',
  autoNext = true,
  settings = {},
  onClose,
  onOpenDetail,
  toast,
}) {
  const [index, setIndex] = useState(startIndex);
  const [phase, setPhase] = useState({ phase: 'resolve', progress: 0 });
  const [src, setSrc] = useState('');
  const [error, setError] = useState('');
  const [drawer, setDrawer] = useState(false);
  // 评论区：左侧按钮 + 右侧抽屉（不写观看记录，和弹幕互不影响）
  const [commentsOpen, setCommentsOpen] = useState(false);
  const [comments, setComments] = useState([]);
  const [commentsCursor, setCommentsCursor] = useState('');
  const [commentsMore, setCommentsMore] = useState(false);
  const [commentsLoading, setCommentsLoading] = useState(false);
  const [commentsError, setCommentsError] = useState('');
  const [forcedH264, setForcedH264] = useState(false);
  const [transcoded, setTranscoded] = useState(false);
  const [tip, setTip] = useState('滚轮或左右拖动切换集数');
  const [playing, setPlaying] = useState(false);
  const [time, setTime] = useState(0);
  const [duration, setDuration] = useState(0);
  const [buffered, setBuffered] = useState(0);
  const [volume, setVolume] = useState(settings.volume ?? 0.8);
  const [muted, setMuted] = useState(!!settings.muted);
  const [rate, setRate] = useState(1);
  const [fullscreen, setFullscreen] = useState(false);
  const [fit, setFit] = useState('contain');
  const [danmakuOn, setDanmakuOn] = useState(settings.danmaku !== false);
  const [danmakuItems, setDanmakuItems] = useState([]);
  const [danmakuNote, setDanmakuNote] = useState('');
  const [uiVisible, setUiVisible] = useState(true);

  const videoRef = useRef(null);
  const stageRef = useRef(null);
  const overlayRef = useRef(null);
  const progressRef = useRef(null);
  const reqRef = useRef(0);
  const indexRef = useRef(startIndex);
  const hevcRef = useRef(canPlayHevc());
  const resumeRef = useRef({ index: startIndex, at: resumeAt });
  const savedAtRef = useRef(0);
  const wheelRef = useRef(0);
  const dragRef = useRef(null);
  const suppressClickRef = useRef(false);
  const clickTimerRef = useRef(null);
  const seekDragRef = useRef(false);
  const hideTimerRef = useRef(null);
  const tipTimerRef = useRef(null);
  const drawerRef = useRef(null);
  const commentsSentinelRef = useRef(null);
  const retryRef = useRef(0);
  const retryIndexRef = useRef(startIndex);
  const stateRef = useRef({ playing: false, drawer: false });

  stateRef.current = { playing, drawer };

  useEffect(() => window.api.play.onProgress(info => {
    if (info.requestId !== reqRef.current) return;
    if (info.phase === 'done') return;
    setPhase(info);
  }), []);

  useEffect(() => {
    load(startIndex);
    return () => saveHistory(videoRef.current);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    flashTip('滚轮或左右拖动切换集数', 5000);
    return () => {
      clearTimeout(tipTimerRef.current);
      clearTimeout(hideTimerRef.current);
      clearTimeout(clickTimerRef.current);
    };
  }, []);

  useEffect(() => {
    let alive = true;
    setDanmakuItems([]);
    setDanmakuNote('');
    const episode = series.episodes.find(item => item.index === index);
    if (!episode) return undefined;
    window.api.danmaku.get({ series: SERIES_FIELDS(series), episode })
      .then(result => {
        if (!alive) return;
        setDanmakuItems(result.items || []);
        setDanmakuNote(result.error || '');
      })
      .catch(() => {});
    return () => { alive = false; };
  }, [index, series]);

  useEffect(() => {
    const onFullscreen = () => setFullscreen(Boolean(document.fullscreenElement));
    document.addEventListener('fullscreenchange', onFullscreen);
    return () => document.removeEventListener('fullscreenchange', onFullscreen);
  }, []);

  useEffect(() => {
    if (!playing) {
      clearTimeout(hideTimerRef.current);
      setUiVisible(true);
      return undefined;
    }
    poke();
    return () => clearTimeout(hideTimerRef.current);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [playing]);

  useEffect(() => {
    if (!drawer) return;
    const active = drawerRef.current?.querySelector('.ep.current');
    active?.scrollIntoView({ block: 'center' });
  }, [drawer, index]);

  useEffect(() => {
    const onKey = event => {
      const tag = event.target?.tagName;
      if (tag === 'INPUT' || tag === 'SELECT' || tag === 'TEXTAREA') return;
      const actions = actionsRef.current;
      switch (event.key) {
        case ' ': event.preventDefault(); actions.togglePlay(); break;
        case 'ArrowLeft': event.preventDefault(); actions.seekBy(-5); break;
        case 'ArrowRight': event.preventDefault(); actions.seekBy(5); break;
        case 'ArrowUp': event.preventDefault(); actions.changeVolume(0.1); break;
        case 'ArrowDown': event.preventDefault(); actions.changeVolume(-0.1); break;
        case 'f': case 'F': actions.toggleFullscreen(); break;
        case 'm': case 'M': actions.toggleMute(); break;
        case 'd': case 'D': actions.toggleDanmaku(); break;
        case 'Escape':
          if (document.fullscreenElement) break;
          if (stateRef.current.drawer) actions.closeDrawer();
          else actions.close();
          break;
        default: {
          // 评论快捷键（默认 C，可在设置里改）
          const commentKey = String(settings.commentShortcut || 'c').toLowerCase();
          if (commentKey && event.key.toLowerCase() === commentKey) {
            event.preventDefault();
            actions.toggleComments();
          }
        }
      }
    };
    window.addEventListener('keydown', onKey, true);
    return () => window.removeEventListener('keydown', onKey, true);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  function flashTip(message, delay = 2200) {
    setTip(message);
    clearTimeout(tipTimerRef.current);
    tipTimerRef.current = setTimeout(() => setTip(''), delay);
  }

  function poke() {
    setUiVisible(true);
    clearTimeout(hideTimerRef.current);
    hideTimerRef.current = setTimeout(() => {
      if (stateRef.current.playing && !stateRef.current.drawer && !seekDragRef.current) setUiVisible(false);
    }, 2600);
  }

  function saveHistory(video) {
    if (!video) return;
    window.api.history.save({
      seriesId: series.seriesId,
      title: series.title,
      cover: series.cover,
      total: series.total,
      index: indexRef.current,
      position: video.currentTime || 0,
      duration: video.duration || 0,
    }).catch(() => {});
  }

  async function load(targetIndex, opts = {}) {
    const episode = series.episodes.find(item => item.index === targetIndex);
    if (!episode) return;
    // 换到别的集就把自动重试计数清零，别让上一集的失败次数拖累这一集。
    if (retryIndexRef.current !== targetIndex) {
      retryIndexRef.current = targetIndex;
      retryRef.current = 0;
    }
    const requestId = ++reqRef.current;
    const brief = SERIES_FIELDS(series);
    indexRef.current = targetIndex;
    setIndex(targetIndex);
    setSrc('');
    setError('');
    setTranscoded(false);
    setPlaying(false);
    setTime(0);
    setDuration(0);
    setBuffered(0);
    setPhase({ phase: 'resolve', progress: 0 });
    try {
      // 顺带把后面几集的片源一起批量取回来（一次请求最多 10 集）：
      // 上游对每个设备身份只放行约 2 次取流，逐集请求很快就会把身份打空。
      const neighbours = series.episodes
        .filter(item => item.index > targetIndex)
        .slice(0, 9)
        .map(item => item.vid);
      await window.api.play.prepare({ series: brief, episode, quality, requestId, neighbours });
      if (requestId !== reqRef.current) return;
      setPhase({ phase: 'transcode', progress: 0 });
      const local = await window.api.play.local({
        series: brief,
        episode,
        canPlayHevc: hevcRef.current && !forcedH264 && !opts.forceH264,
        requestId,
      });
      if (requestId !== reqRef.current) return;
      retryRef.current = 0;
      setTranscoded(!!local.transcoded);
      setPhase({ phase: 'ready', progress: 1 });
      setSrc(local.url);
      prefetch(targetIndex + 1);
    } catch (err) {
      if (requestId !== reqRef.current) return;
      const message = err.message || String(err);
      // 上游限流/判重是「等一会儿就好」的，自动退避重试，别逼用户重启软件。
      if (isUpstreamBusy(message) && retryRef.current < 3) {
        retryRef.current += 1;
        const wait = 15000 * retryRef.current;
        setError(`${message}\n上游限流，${Math.round(wait / 1000)} 秒后自动重试（第 ${retryRef.current} 次）`);
        setTimeout(() => {
          if (reqRef.current === requestId) load(targetIndex, opts);
        }, wait);
        return;
      }
      setError(message);
    }
  }

  function prefetch(targetIndex) {
    const episode = series.episodes.find(item => item.index === targetIndex);
    if (!episode) return;
    window.api.play.prepare({
      series: SERIES_FIELDS(series),
      episode,
      quality,
      requestId: 'prefetch',
    }).catch(() => {});
  }

  function go(delta) {
    const target = index + delta;
    if (target < 1 || target > series.total) {
      flashTip(delta > 0 ? '已经是最后一集' : '已经是第一集');
      return;
    }
    saveHistory(videoRef.current);
    flashTip(`第 ${target} 集`);
    setForcedH264(false);
    resumeRef.current = { index: -1, at: 0 };
    load(target);
  }

  function jumpTo(target) {
    if (target === index) {
      setDrawer(false);
      return;
    }
    saveHistory(videoRef.current);
    setForcedH264(false);
    resumeRef.current = { index: -1, at: 0 };
    setDrawer(false);
    load(target);
  }

  function onEnded() {
    if (!autoNext) return;
    if (index < series.total) {
      saveHistory(videoRef.current);
      setForcedH264(false);
      resumeRef.current = { index: -1, at: 0 };
      load(index + 1);
    }
  }

  function onVideoError() {
    if (!transcoded && !forcedH264) {
      toast('当前环境无法直接解码该片源，正在转码为 H.264（首次会慢一些）');
      setForcedH264(true);
      load(index, { forceH264: true });
      return;
    }
    setError('播放失败：视频解码错误，可尝试重新下载该集。');
  }

  function handleMetadata(event) {
    const video = event.currentTarget;
    setDuration(video.duration || 0);
    video.volume = clamp(volume, 0, 1);
    video.muted = muted;
    video.playbackRate = rate;
    const wanted = resumeRef.current.index === index ? resumeRef.current.at : 0;
    resumeRef.current = { index: -1, at: 0 };
    if (wanted > 3 && (!video.duration || wanted < video.duration - 5)) video.currentTime = wanted;
    video.play().catch(() => {});
  }

  function onTimeUpdate(event) {
    const video = event.currentTarget;
    setTime(video.currentTime || 0);
    setBuffered(video.buffered?.length ? video.buffered.end(video.buffered.length - 1) : 0);
    if (Date.now() - savedAtRef.current < 5000) return;
    savedAtRef.current = Date.now();
    saveHistory(video);
  }

  function togglePlay() {
    const video = videoRef.current;
    if (!video) return;
    if (video.paused) video.play().catch(() => {});
    else video.pause();
  }

  function seekBy(delta) {
    const video = videoRef.current;
    if (!video) return;
    video.currentTime = clamp(video.currentTime + delta, 0, video.duration || 0);
    poke();
  }

  function seekToEvent(event) {
    const bar = progressRef.current;
    const video = videoRef.current;
    if (!bar || !video || !video.duration) return;
    const rect = bar.getBoundingClientRect();
    const ratio = clamp((event.clientX - rect.left) / rect.width, 0, 1);
    video.currentTime = ratio * video.duration;
    setTime(video.currentTime);
  }

  function startSeek(event) {
    event.currentTarget.setPointerCapture?.(event.pointerId);
    seekDragRef.current = true;
    seekToEvent(event);
  }

  function moveSeek(event) {
    if (seekDragRef.current) seekToEvent(event);
  }

  function endSeek() {
    seekDragRef.current = false;
    poke();
  }

  function changeVolume(delta) {
    const next = clamp(volume + delta, 0, 1);
    setVolume(next);
    const video = videoRef.current;
    if (video) {
      video.volume = next;
      if (next > 0 && muted) {
        video.muted = false;
        setMuted(false);
      }
    }
  }

  function setVolumeDirect(event) {
    const next = Number(event.target.value);
    setVolume(next);
    const video = videoRef.current;
    if (video) {
      video.volume = next;
      video.muted = false;
    }
    setMuted(false);
  }

  function toggleMute() {
    const video = videoRef.current;
    if (!video) return;
    const next = !muted;
    video.muted = next;
    setMuted(next);
  }

  function changeRate(event) {
    const next = Number(event.target.value);
    setRate(next);
    if (videoRef.current) videoRef.current.playbackRate = next;
  }

  function toggleDanmaku() {
    setDanmakuOn(value => {
      flashTip(value ? '弹幕已关闭' : '弹幕已开启');
      return !value;
    });
  }

  async function toggleFullscreen() {
    try {
      if (document.fullscreenElement) await document.exitFullscreen();
      else await overlayRef.current?.requestFullscreen?.();
    } catch {
      toast('当前环境不支持全屏');
    }
    poke();
  }

  async function close() {
    saveHistory(videoRef.current);
    if (document.fullscreenElement) await document.exitFullscreen().catch(() => {});
    onClose();
  }

  function onWheel(event) {
    wheelRef.current += event.deltaY;
    if (Math.abs(wheelRef.current) < 240) return;
    const delta = wheelRef.current > 0 ? 1 : -1;
    wheelRef.current = 0;
    go(delta);
  }

  function onPointerDown(event) {
    dragRef.current = { x: event.clientX, y: event.clientY };
  }

  function onPointerUp(event) {
    const start = dragRef.current;
    dragRef.current = null;
    if (!start) return;
    const dx = event.clientX - start.x;
    const dy = event.clientY - start.y;
    if (Math.abs(dx) > 110 && Math.abs(dx) > Math.abs(dy) * 1.4) {
      suppressClickRef.current = true;
      setTimeout(() => { suppressClickRef.current = false; }, 320);
      go(dx < 0 ? 1 : -1);
    }
  }

  function onStageClick() {
    if (suppressClickRef.current) {
      suppressClickRef.current = false;
      return;
    }
    clearTimeout(clickTimerRef.current);
    clickTimerRef.current = setTimeout(() => togglePlay(), 180);
  }

  function onStageDouble() {
    clearTimeout(clickTimerRef.current);
    toggleFullscreen();
  }

  const episode = series.episodes.find(item => item.index === index);
  const progressPercent = duration ? clamp((time / duration) * 100, 0, 100) : 0;
  const bufferPercent = duration ? clamp((buffered / duration) * 100, 0, 100) : 0;

  const actionsRef = useRef({});
  actionsRef.current = {
    togglePlay, seekBy, changeVolume, toggleMute, toggleFullscreen, toggleDanmaku, toggleComments, close,
    closeDrawer: () => setDrawer(false),
  };

  useEffect(() => {
    // 切集就清空：左侧「评」上的数字不能留着上一集的。
    setComments([]);
    setCommentsCursor('');
    setCommentsMore(false);
    setCommentsError('');
    if (commentsOpen) loadComments(true);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [index, commentsOpen]);

  async function loadComments(reset = false) {
    const episode = series.episodes.find(item => item.index === index);
    if (!episode || commentsLoading) return;
    setCommentsLoading(true);
    setCommentsError('');
    try {
      const result = await window.api.comments.get({
        seriesId: series.seriesId,
        vid: episode.vid,
        cursor: reset ? '' : commentsCursor,
      });
      setComments(prev => (reset ? result.items : [...prev, ...result.items]));
      setCommentsCursor(result.nextCursor || '');
      setCommentsMore(result.hasMore === true);
    } catch (err) {
      setCommentsError(err.message || '评论加载失败');
    } finally {
      setCommentsLoading(false);
    }
  }

  useEffect(() => {
    const node = commentsSentinelRef.current;
    if (!node || !commentsOpen) return undefined;
    const observer = new IntersectionObserver(entries => {
      if (entries[0]?.isIntersecting && commentsMore && !commentsLoading) loadComments(false);
    }, { root: node.closest('.comments-list'), rootMargin: '120px' });
    observer.observe(node);
    return () => observer.disconnect();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [commentsMore, commentsOpen, commentsCursor, commentsLoading]);

  function toggleComments() {
    const next = !commentsOpen;
    setCommentsOpen(next);
    if (next && !comments.length) loadComments(true);
  }

  return (
    <div
      ref={overlayRef}
      className={`player-overlay ${uiVisible ? 'ui-on' : 'ui-off'} ${fullscreen ? 'is-fullscreen' : ''} ${commentsOpen ? 'comments-open' : ''}`}
      onMouseMove={poke}
      onPointerDown={poke}
    >
      <div
        className="player-stage"
        ref={stageRef}
        onWheel={onWheel}
        onPointerDown={onPointerDown}
        onPointerUp={onPointerUp}
        onDoubleClick={onStageDouble}
      >
        {src && (
          <video
            ref={videoRef}
            className={`fit-${fit}`}
            src={src}
            autoPlay
            playsInline
            onClick={onStageClick}
            onLoadedMetadata={handleMetadata}
            onPlay={() => setPlaying(true)}
            onPause={() => setPlaying(false)}
            onEnded={onEnded}
            onError={onVideoError}
            onTimeUpdate={onTimeUpdate}
            onVolumeChange={event => setMuted(event.currentTarget.muted)}
          />
        )}
        {src && (
          <DanmakuLayer
            videoRef={videoRef}
            stageRef={stageRef}
            items={danmakuItems}
            enabled={danmakuOn}
            opacity={settings.danmakuOpacity ?? 0.85}
            fontSize={settings.danmakuSize || 22}
          />
        )}
        {!src && !error && (
          <div className="preparing">
            <div className="phase">
              {phase.phase === 'transcode' ? '正在转码为 H.264（首次播放较慢）' : phaseLabel(phase)}
            </div>
            <div className="bar">
              <i style={{ width: `${Math.round((phase.progress || 0) * 100)}%` }} />
            </div>
            {phase.quality && <div className="phase">{phase.quality} · {phase.codec}</div>}
          </div>
        )}
        {error && (
          <div className="preparing">
            <div className="error">{error}</div>
            <div className="row-actions">
              <button className="btn" onClick={() => load(index)}>重试</button>
              <button className="btn ghost" onClick={close}>返回</button>
            </div>
          </div>
        )}
        {!playing && src && !error && uiVisible && (
          <div className="player-bigplay" onClick={togglePlay}>▶</div>
        )}
        {tip && src && <div className="swipe-tip">{tip}</div>}
        {danmakuOn && danmakuNote && src && <div className="dm-note">{danmakuNote}</div>}
      </div>

      <header className="player-top">
        <button className="icon-btn" onClick={close} title="返回">‹</button>
        <button className="player-info" onClick={onOpenDetail} title="查看详情">
          <div className="title">{series.title}</div>
          <div className="sub">
            第 {index} 集 / 共 {series.total} 集
            {transcoded ? ' · 已转码 H.264' : ''}
            {episode?.title ? ` · ${episode.title}` : ''}
          </div>
        </button>
        <div className="player-top-spacer" />
        <button className="btn small" onClick={() => go(-1)} disabled={index <= 1}>上一集</button>
        <button className="btn small" onClick={() => go(1)} disabled={index >= series.total}>下一集</button>
        <button className="btn small" onClick={() => setDrawer(value => !value)}>选集</button>
      </header>

      <footer className="player-controls">
        <div
          className="pc-progress"
          ref={progressRef}
          onPointerDown={startSeek}
          onPointerMove={moveSeek}
          onPointerUp={endSeek}
          onPointerCancel={endSeek}
        >
          <div className="pc-buffer" style={{ width: `${bufferPercent}%` }} />
          <div className="pc-played" style={{ width: `${progressPercent}%` }}>
            <i />
          </div>
        </div>
        <div className="pc-row">
          <button className="pc-btn play" onClick={togglePlay} title="播放/暂停（空格）">
            {playing ? '❚❚' : '▶'}
          </button>
          <button className="pc-btn" onClick={() => go(-1)} title="上一集" disabled={index <= 1}>⏮</button>
          <button className="pc-btn" onClick={() => go(1)} title="下一集" disabled={index >= series.total}>⏭</button>
          <span className="pc-time">{formatTime(time)} / {formatTime(duration)}</span>
          <div className="pc-spacer" />
          <button
            className={`pc-btn ${danmakuOn ? 'on' : ''}`}
            onClick={toggleDanmaku}
            title="弹幕开关（D）"
          >弹</button>
          <select className="pc-rate" value={rate} onChange={changeRate} title="倍速">
            {RATES.map(value => <option key={value} value={value}>{value}x</option>)}
          </select>
          <button className="pc-btn" onClick={() => setFit(value => (value === 'contain' ? 'cover' : 'contain'))} title="适应/填充">
            {fit === 'contain' ? '适应' : '填充'}
          </button>
          <button className="pc-btn" onClick={toggleMute} title="静音（M）">{muted ? '静音' : '声音'}</button>
          <input
            className="pc-volume"
            type="range"
            min="0"
            max="1"
            step="0.05"
            value={muted ? 0 : volume}
            onChange={setVolumeDirect}
            title="音量"
          />
          <button className="pc-btn" onClick={toggleFullscreen} title="全屏（F）">
            {fullscreen ? '退出全屏' : '全屏'}
          </button>
        </div>
      </footer>

      <div className="player-side">
          <button className={`side-btn ${commentsOpen ? 'on' : ''}`} onClick={toggleComments} title="评论">
            <span>评</span>
            <i>{comments.length || ''}</i>
          </button>
        </div>

        {commentsOpen && (
          <div className="comments-panel">
            <div className="comments-head">
              <h3>评论 {comments.length ? `· ${comments.length}` : ''}</h3>
              <button className="pc-btn" onClick={() => setCommentsOpen(false)}>收起</button>
            </div>
            {commentsError && <div className="error comments-error">{commentsError}</div>}
            <div className="comments-list">
              {comments.map(item => (
                <div key={item.id} className="comment-item">
                  <div className="comment-avatar">{item.avatar ? <img src={item.avatar} alt="" referrerPolicy="no-referrer" /> : (item.nickname || item.userId || '?').slice(0, 1)}</div>
                  <div className="comment-body">
                    <div className="comment-name">{item.nickname || `用户${String(item.userId).slice(-4)}`}</div>
                    <div className="comment-text">{item.text}</div>
                    <div className="comment-meta">{item.likes ? `${item.likes} 赞` : ''}</div>
                  </div>
                </div>
              ))}
              {!comments.length && !commentsLoading && !commentsError && <div className="comments-empty">还没有评论</div>}
              {commentsMore && <div ref={commentsSentinelRef} className="comments-sentinel">{commentsLoading ? '加载中…' : ''}</div>}
            </div>
          </div>
        )}

      {drawer && (
        <div className="player-drawer" ref={drawerRef}>
          <h3>选集（{series.total} 集）</h3>
          <div className="episode-grid">
            {series.episodes.map(item => (
              <button
                key={item.vid}
                className={`ep ${item.index === index ? 'current' : ''}`}
                onClick={() => jumpTo(item.index)}
              >
                {item.index}
              </button>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}
