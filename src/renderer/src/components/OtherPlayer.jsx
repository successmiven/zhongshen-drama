import { useCallback, useEffect, useRef, useState } from 'react';
import { formatTime } from '../utils.js';

/**
 * 其他源播放器：外观与交互对齐红果播放器（滚轮/拖动切集、右上角选集抽屉、同款控制条），
 * 区别只有两点：源是 HLS 直播流；**不写观看记录**。
 */
export default function OtherPlayer({
  src, kind = 'hls', title, episodes = [], index = 1, onSwitch, onClose,
}) {
  const videoRef = useRef(null);
  const hlsRef = useRef(null);
  const stageRef = useRef(null);
  const drawerRef = useRef(null);
  const wheelAcc = useRef(0);
  const wheelLock = useRef(0);
  const dragRef = useRef(null);
  const hideTimer = useRef(null);

  const [playing, setPlaying] = useState(false);
  const [time, setTime] = useState(0);
  const [duration, setDuration] = useState(0);
  const [volume, setVolume] = useState(0.8);
  const [error, setError] = useState('');
  const [drawer, setDrawer] = useState(false);
  const [uiVisible, setUiVisible] = useState(true);
  const [tip, setTip] = useState('滚轮或左右拖动切换集数');
  const [fullscreen, setFullscreen] = useState(false);

  const current = episodes.find(item => Number(item.index) === Number(index)) || null;
  const hasPrev = episodes.some(item => Number(item.index) < Number(index));
  const hasNext = episodes.some(item => Number(item.index) > Number(index));

  const poke = useCallback(() => {
    setUiVisible(true);
    clearTimeout(hideTimer.current);
    hideTimer.current = setTimeout(() => {
      if (!drawerRef.current) setUiVisible(false);
    }, 2600);
  }, []);

  const flashTip = useCallback(message => {
    setTip(message);
    setTimeout(() => setTip(current => (current === message ? '' : current)), 1600);
  }, []);

  const go = useCallback(delta => {
    if (Date.now() < wheelLock.current) return;
    wheelLock.current = Date.now() + 700;
    const next = episodes.filter(item => Number(item.index) > Number(index))[0]
      || episodes.filter(item => Number(item.index) < Number(index)).pop();
    if (delta > 0) {
      if (!hasNext) return flashTip('已经是最后一集');
      const target = episodes.filter(item => Number(item.index) > Number(index))[0];
      onSwitch?.(target);
    } else {
      if (!hasPrev) return flashTip('已经是第一集');
      const prev = episodes.filter(item => Number(item.index) < Number(index)).pop();
      onSwitch?.(prev || next);
    }
  }, [episodes, index, hasNext, hasPrev, onSwitch, flashTip]);

  // 挂载/切换源：HLS 用 hls.js + 本机代理
  useEffect(() => {
    const video = videoRef.current;
    if (!video) return undefined;
    const onTime = () => setTime(video.currentTime || 0);
    const onMeta = () => setDuration(video.duration || 0);
    const onPlay = () => setPlaying(true);
    const onPause = () => setPlaying(false);
    const onError = () => setError('播放失败：片源可能已失效，返回重试');
    video.addEventListener('timeupdate', onTime);
    video.addEventListener('loadedmetadata', onMeta);
    video.addEventListener('play', onPlay);
    video.addEventListener('pause', onPause);
    video.addEventListener('error', onError);

    let cancelled = false;
    const proxied = `hg-hls://proxy/?u=${encodeURIComponent(src)}`;
    if (kind === 'hls') {
      const Hls = window.Hls;
      if (Hls?.isSupported?.()) {
        const hls = new Hls({ enableWorker: true, maxBufferLength: 30 });
        hlsRef.current = hls;
        hls.on(Hls.Events.ERROR, (_e, data) => {
          if (cancelled || !data?.fatal) return;
          setError(`直播流加载失败（${data.details || data.type || 'unknown'}）`);
        });
        hls.loadSource(proxied);
        hls.attachMedia(video);
      } else if (video.canPlayType('application/vnd.apple.mpegurl')) {
        video.src = proxied;
      } else {
        setError('当前环境不支持 HLS 播放');
      }
    } else {
      video.src = src;
    }
    video.volume = volume;
    video.play().catch(() => {});

    return () => {
      cancelled = true;
      video.removeEventListener('timeupdate', onTime);
      video.removeEventListener('loadedmetadata', onMeta);
      video.removeEventListener('play', onPlay);
      video.removeEventListener('pause', onPause);
      video.removeEventListener('error', onError);
      hlsRef.current?.destroy?.();
      hlsRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [src, kind]);

  // 全屏状态
  useEffect(() => { poke(); }, [poke]);

  useEffect(() => {
    const onChange = () => setFullscreen(Boolean(document.fullscreenElement));
    document.addEventListener('fullscreenchange', onChange);
    return () => document.removeEventListener('fullscreenchange', onChange);
  }, []);

  // 抽屉打开时把当前集滚到中间
  useEffect(() => {
    if (!drawer) return;
    drawerRef.current?.querySelector('.ep.current')?.scrollIntoView({ block: 'center' });
  }, [drawer, index]);

  // 键盘：与红果播放器一致
  useEffect(() => {
    const onKey = event => {
      if (event.target?.tagName === 'INPUT') return;
      const video = videoRef.current;
      switch (event.key) {
        case ' ': event.preventDefault(); video?.paused ? video.play().catch(() => {}) : video?.pause(); break;
        case 'ArrowRight': if (video) video.currentTime = Math.min(video.duration || 0, video.currentTime + 5); break;
        case 'ArrowLeft': if (video) video.currentTime = Math.max(0, video.currentTime - 5); break;
        case 'f': case 'F':
          if (document.fullscreenElement) document.exitFullscreen();
          else stageRef.current?.requestFullscreen?.();
          break;
        case 'Escape': if (drawer) setDrawer(false); else if (!document.fullscreenElement) onClose?.(); break;
        default: break;
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [drawer, onClose]);

  function onWheel(event) {
    if (drawer) return;
    wheelAcc.current += event.deltaY;
    if (Math.abs(wheelAcc.current) < 60) return;
    const delta = wheelAcc.current > 0 ? 1 : -1;
    wheelAcc.current = 0;
    go(delta);
  }

  function onPointerDown(event) {
    if (drawer) return;
    dragRef.current = { x: event.clientX, y: event.clientY };
  }

  function onPointerUp(event) {
    const start = dragRef.current;
    dragRef.current = null;
    if (!start) return;
    const dx = event.clientX - start.x;
    const dy = event.clientY - start.y;
    if (Math.abs(dx) < 60 || Math.abs(dx) < Math.abs(dy)) return;
    go(dx < 0 ? 1 : -1);
  }

  function toggleFullscreen() {
    if (document.fullscreenElement) document.exitFullscreen();
    else stageRef.current?.requestFullscreen?.();
  }

  function toggle() {
    const video = videoRef.current;
    if (!video) return;
    if (video.paused) video.play().catch(() => {});
    else video.pause();
  }

  function seek(event) {
    const video = videoRef.current;
    if (!video || !Number.isFinite(video.duration)) return;
    const rect = event.currentTarget.getBoundingClientRect();
    video.currentTime = Math.max(0, Math.min(1, (event.clientX - rect.left) / rect.width)) * video.duration;
  }

  return (
    <div className={`player-overlay ${uiVisible ? '' : 'ui-off'}`} ref={stageRef} onWheel={onWheel} onPointerDown={onPointerDown} onPointerUp={onPointerUp} onPointerMove={poke}>
      <div className="player-stage">
        <video
          ref={videoRef}
          className="other-player-video"
          playsInline
          onClick={toggle}
          onDoubleClick={toggleFullscreen}
        />
      </div>

      <div className="player-top">
        <div className="player-title">{title}{current ? ` · ${current.label}` : ''}</div>
        <div className="player-top-actions">
          <button className="pc-btn" onClick={() => setDrawer(true)}>选集</button>
          <button className="pc-btn" onClick={onClose}>关闭</button>
        </div>
      </div>

      <div className="player-bar">
        <button className="pc-btn play" onClick={toggle}>{playing ? '❚❚' : '▶'}</button>
        <span className="pc-time">{formatTime(time)} / {formatTime(duration)}</span>
        <div className="player-progress" onClick={seek}><i style={{ width: `${duration ? Math.min(100, (time / duration) * 100) : 0}%` }} /></div>
        <input
          className="pc-volume" type="range" min="0" max="1" step="0.02" value={volume}
          onChange={event => { const next = Number(event.target.value); setVolume(next); if (videoRef.current) videoRef.current.volume = next; }}
        />
        <button className="pc-btn" onClick={() => (document.fullscreenElement ? document.exitFullscreen() : stageRef.current?.requestFullscreen?.())}>
          {fullscreen ? '退出全屏' : '全屏'}
        </button>
      </div>

      {drawer && (
        <div className="player-drawer" ref={drawerRef}>
          <div className="drawer-head">
            <h3>选集（共 {episodes.length} 集）</h3>
            <button className="pc-btn" onClick={() => setDrawer(false)}>收起</button>
          </div>
          <div className="episode-grid drawer-grid">
            {episodes.map(episode => (
              <button
                key={episode.index}
                className={`ep ${Number(episode.index) === Number(index) ? 'current' : ''}`}
                onClick={() => { setDrawer(false); onSwitch?.(episode); }}
              >
                {episode.label || episode.index}
              </button>
            ))}
          </div>
        </div>
      )}

      {tip && <div className="swipe-tip">{tip}</div>}
      {error && <div className="other-player-error">{error}</div>}
      {!playing && !error && uiVisible && <div className="player-bigplay" onClick={toggle}>▶</div>}
    </div>
  );
}
