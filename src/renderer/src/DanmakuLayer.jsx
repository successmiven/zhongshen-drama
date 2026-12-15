import { useEffect, useRef } from 'react';

const CROSS_SECONDS = 9;
const FIXED_SECONDS = 4;
const RUN_DRIFT_MS = 900;
const PAUSED_DRIFT_MS = 60;

function lowerBound(list, time) {
  let low = 0;
  let high = list.length;
  while (low < high) {
    const mid = (low + high) >> 1;
    if (list[mid].time < time) low = mid + 1;
    else high = mid;
  }
  return low;
}

// 上一条弹幕的尾部让出右边缘、且新弹幕不会追尾时才可复用该轨道。
function laneReady(lane, width, speed, stageWidth) {
  if (!lane) return 0;
  const tailClear = lane.start + lane.width / lane.speed;
  const noCatchUp = lane.start + (stageWidth + lane.width) / lane.speed - stageWidth / speed;
  return Math.max(tailClear, noCatchUp);
}

export default function DanmakuLayer({ videoRef, stageRef, items, enabled, opacity, fontSize }) {
  const layerRef = useRef(null);

  useEffect(() => {
    const layer = layerRef.current;
    const video = videoRef.current;
    const stage = stageRef.current;
    if (layer) layer.replaceChildren();
    if (!layer || !video || !stage || !enabled) return undefined;

    const list = (items || []).filter(item => item && typeof item.time === 'number' && item.text);
    if (!list.length) return undefined;

    const nodes = [];
    let cursor = 0;
    let lastTime = -1;
    let lastWidth = 0;
    let lastHeight = 0;
    let lanes = { scroll: [], top: [], bottom: [], line: fontSize + 9 };
    let raf = 0;
    let resizeTimer = 0;
    let stalled = false;

    const laneSetup = () => {
      const height = stage.clientHeight;
      const line = fontSize + 9;
      lanes = {
        line,
        scroll: new Array(Math.max(1, Math.floor((height * 0.74) / line))).fill(null),
        top: new Array(Math.max(1, Math.min(3, Math.floor((height * 0.3) / line)))).fill(0),
        bottom: new Array(Math.max(1, Math.min(3, Math.floor((height * 0.3) / line)))).fill(0),
      };
    };

    const clearNodes = () => {
      for (const node of nodes) {
        node.anim?.cancel();
        node.el.remove();
      }
      nodes.length = 0;
    };

    // 窗口尺寸变化或跳转时，按当前进度重放最近一段，让仍在屏上的弹幕立刻回来，
    // 而不是清空后干等到下一条弹幕。
    const rebuild = time => {
      clearNodes();
      laneSetup();
      lanes.scroll.fill(null);
      lanes.top.fill(0);
      lanes.bottom.fill(0);
      cursor = lowerBound(list, Math.max(0, time - CROSS_SECONDS));
      while (cursor < list.length && list[cursor].time <= time + 0.01) {
        const item = list[cursor++];
        const life = item.mode === 'top' || item.mode === 'bottom' ? FIXED_SECONDS : CROSS_SECONDS;
        if (time - item.time > life) continue;
        spawn(item, item.time);
      }
      lastTime = time;
    };

    // 位移交给合成器动画（linear + fill），主线程卡顿也不会造成抖动或拖影；
    // rAF 只负责按视频时间生成、回收节点以及暂停/倍速同步。
    const spawn = (item, start) => {
      const now = video.currentTime || 0;
      const fixed = item.mode === 'top' || item.mode === 'bottom';
      const life = fixed ? FIXED_SECONDS : CROSS_SECONDS;
      const elapsed = now - start;
      if (elapsed > life) return;

      const el = document.createElement('span');
      el.className = `dm dm-${item.mode || 'scroll'}`;
      el.textContent = item.text;
      el.style.color = item.color || '#FFFFFF';
      el.style.fontSize = `${fontSize}px`;
      layer.appendChild(el);

      const textWidth = el.offsetWidth;
      const stageWidth = stage.clientWidth;
      const stageHeight = stage.clientHeight;
      const offset = Math.max(0, Math.min(life, elapsed));

      if (fixed) {
        const pool = item.mode === 'top' ? lanes.top : lanes.bottom;
        const lane = pool.findIndex(availableFrom => availableFrom <= start);
        if (lane < 0) { el.remove(); return; }
        pool[lane] = start + FIXED_SECONDS;
        const y = item.mode === 'top'
          ? 12 + lane * lanes.line
          : stageHeight - 16 - (lane + 1) * lanes.line;
        const x = Math.max(0, (stageWidth - textWidth) / 2);
        el.style.transform = `translate3d(${Math.round(x)}px, ${Math.round(y)}px, 0)`;
        nodes.push({ el, anim: null, start, life: FIXED_SECONDS });
        return;
      }

      const speed = Math.max(70, (stageWidth + textWidth) / CROSS_SECONDS);
      const lane = lanes.scroll.findIndex(entry => laneReady(entry, textWidth, speed, stageWidth) <= start + 0.05);
      if (lane < 0) { el.remove(); return; }
      lanes.scroll[lane] = { start, width: textWidth, speed };
      const y = 10 + lane * lanes.line;
      const duration = (stageWidth + textWidth) / speed;

      el.style.transform = `translate3d(${Math.round(stageWidth - offset * speed)}px, ${Math.round(y)}px, 0)`;
      const anim = el.animate(
        [
          { transform: `translate3d(${Math.round(stageWidth)}px, ${Math.round(y)}px, 0)` },
          { transform: `translate3d(${-Math.round(textWidth)}px, ${Math.round(y)}px, 0)` },
        ],
        { duration: Math.max(1, Math.round(duration * 1000)), easing: 'linear', fill: 'both' },
      );
      anim.currentTime = offset * 1000;
      if (video.paused || video.ended || stalled) anim.pause();
      if (video.playbackRate && video.playbackRate !== 1) anim.playbackRate = video.playbackRate;
      nodes.push({ el, anim, start, life: duration });
    };

    const tick = () => {
      const time = video.currentTime || 0;
      const stageWidth = stage.clientWidth;
      const stageHeight = stage.clientHeight;

      // 拖动窗口时会连续触发尺寸变化，等稳定后再重建，避免每帧重排。
      if (stageWidth !== lastWidth || Math.abs(stageHeight - lastHeight) > 40) {
        lastWidth = stageWidth;
        lastHeight = stageHeight;
        clearTimeout(resizeTimer);
        resizeTimer = setTimeout(() => {
          resizeTimer = 0;
          rebuild(video.currentTime || 0);
        }, 120);
      }

      if (lastTime < 0 || Math.abs(time - lastTime) > 0.75 || time < lastTime - 0.05) rebuild(time);

      while (cursor < list.length && list[cursor].time <= time + 0.01) {
        const item = list[cursor++];
        const life = item.mode === 'top' || item.mode === 'bottom' ? FIXED_SECONDS : CROSS_SECONDS;
        if (time - item.time > life) continue;
        spawn(item, item.time);
      }

      const running = !video.paused && !video.ended && !stalled;
      const rate = video.playbackRate || 1;
      for (let i = nodes.length - 1; i >= 0; i--) {
        const node = nodes[i];
        const elapsed = time - node.start;
        if (elapsed > node.life + 0.05) {
          node.anim?.cancel();
          node.el.remove();
          nodes.splice(i, 1);
          continue;
        }
        const anim = node.anim;
        if (!anim) continue;
        if (running) {
          if (anim.playState === 'paused') anim.play();
          if (anim.playbackRate !== rate) anim.playbackRate = rate;
          const target = Math.max(0, elapsed * 1000);
          if (Math.abs(anim.currentTime - target) > RUN_DRIFT_MS) anim.currentTime = target;
        } else {
          if (anim.playState !== 'paused') anim.pause();
          anim.playbackRate = 1;
          const target = Math.max(0, elapsed * 1000);
          if (Math.abs(anim.currentTime - target) > PAUSED_DRIFT_MS) anim.currentTime = target;
        }
      }

      lastTime = time;
      raf = requestAnimationFrame(tick);
    };

    const onWaiting = () => { stalled = true; };
    const onPlaying = () => { stalled = false; };
    video.addEventListener('waiting', onWaiting);
    video.addEventListener('playing', onPlaying);

    rebuild(video.currentTime || 0);
    raf = requestAnimationFrame(tick);

    return () => {
      cancelAnimationFrame(raf);
      clearTimeout(resizeTimer);
      video.removeEventListener('waiting', onWaiting);
      video.removeEventListener('playing', onPlaying);
      clearNodes();
      if (layer) layer.replaceChildren();
    };
  }, [items, enabled, fontSize, videoRef, stageRef]);

  return (
    <div
      ref={layerRef}
      className="dm-layer"
      style={{ opacity: enabled ? opacity : 0 }}
    />
  );
}
