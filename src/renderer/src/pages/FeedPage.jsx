import { useCallback, useEffect, useRef, useState } from 'react';

/**
 * 推荐流：一屏一部剧，进屏即播第一集。
 *
 * 与普通播放器的区别（有意为之）：
 *   普通播放器：滚轮 = 下一集
 *   这里    ：滚轮 = 下一部剧（整部切换）
 *
 * 红果的片源是 CENC 加密的，浏览器不能直接放，所以每部剧进屏时按现有链路
 * prepare（取流+下载+解密）后本地播放；下一部会在后台预取，切换时不至于干等。
 */
export default function FeedPage({ onOpenSeries }) {
  const [genres, setGenres] = useState([]);
  const [genre, setGenre] = useState('short_play');
  const [items, setItems] = useState([]);
  const [sessionId, setSessionId] = useState('');
  const [offset, setOffset] = useState(0);
  const [hasMore, setHasMore] = useState(true);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [active, setActive] = useState(0);
  const [sources, setSources] = useState({});
  const [preparing, setPreparing] = useState(false);
  const [prepError, setPrepError] = useState('');
  const [paused, setPaused] = useState(false);

  const busyRef = useRef(false);
  const firstBatchRef = useRef(false);
  const seenRef = useRef(new Set());
  const listRef = useRef(null);
  const videoRefs = useRef({});
  const wheelLock = useRef(0);
  const sourcesRef = useRef({});

  const ensureSource = useCallback(async item => {
    if (!item) return null;
    const cached = sourcesRef.current[item.seriesId];
    if (cached) return cached;
    setPreparing(true);
    setPrepError('');
    try {
      const episode = { vid: item.vid, index: 1 };
      const brief = { seriesId: item.seriesId, title: item.title, cover: item.cover, total: item.episodes || 1 };
      await window.api.play.prepare({ series: brief, episode, quality: 'auto', requestId: `feed-${item.seriesId}` });
      const local = await window.api.play.local({ series: brief, episode, canPlayHevc: true });
      const entry = { url: local.url };
      sourcesRef.current[item.seriesId] = entry;
      setSources(prev => ({ ...prev, [item.seriesId]: entry }));
      return entry;
    } catch (err) {
      setPrepError(err.message || '这一部准备失败');
      return null;
    } finally {
      setPreparing(false);
    }
  }, []);

  const load = useCallback(async (nextOffset, nextGenre, reset = false) => {
    if (busyRef.current) return;
    busyRef.current = true;
    setLoading(true);
    setError('');
    try {
      const result = await window.api.feed.get({
        genre: nextGenre,
        offset: nextOffset,
        sessionId: reset ? '' : sessionId,
        seen: reset ? [] : [...seenRef.current],
      });
      const fresh = (result.items || []).filter(item => {
        if (seenRef.current.has(item.seriesId)) return false;
        seenRef.current.add(item.seriesId);
        return true;
      });
      // 首屏多抓两页再打乱：同一份池子也能每次顺序不同，避免“每次打开都一样”。
      if (reset && fresh.length && !firstBatchRef.current) {
        firstBatchRef.current = true;
        const pool = [...fresh];
        let cursor = result.nextOffset || 18;
        let session = result.sessionId || '';
        for (let round = 0; round < 2; round++) {
          const more = await window.api.feed.get({ genre: nextGenre, offset: cursor, sessionId: session, seen: [...seenRef.current] }).catch(() => null);
          if (!more?.items?.length) break;
          for (const item of more.items) {
            if (seenRef.current.has(item.seriesId)) continue;
            seenRef.current.add(item.seriesId);
            pool.push(item);
          }
          cursor = more.nextOffset || cursor + more.items.length;
          session = more.sessionId || session;
        }
        for (let i = pool.length - 1; i > 0; i--) {
          const j = Math.floor(Math.random() * (i + 1));
          [pool[i], pool[j]] = [pool[j], pool[i]];
        }
        setItems(pool);
        setSessionId(session);
        setOffset(cursor);
        setHasMore(result.hasMore !== false);
        return;
      }
      setItems(prev => (reset ? fresh : [...prev, ...fresh]));
      setSessionId(result.sessionId || '');
      setOffset(result.nextOffset || nextOffset + fresh.length);
      if (!reset && fresh.length === 0 && result.hasMore) {
        setHasMore(true);
        setTimeout(() => load(result.nextOffset || nextOffset + 18, nextGenre), 200);
        return;
      }
      setHasMore(result.hasMore !== false && fresh.length > 0);
    } catch (err) {
      setError(err.message || '推荐加载失败');
    } finally {
      setLoading(false);
      busyRef.current = false;
    }
  }, [sessionId]);

  useEffect(() => {
    firstBatchRef.current = false;
    window.api.feed.genres().then(list => setGenres(list || [])).catch(() => {});
    load(0, 'short_play', true);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 当前这部：准备片源 + 播放；同时把后面 3 部在后台依次准备好。
  // 这样滚轮切过去时片源已在本地，不会出现「正在准备这一部」的等待。
  useEffect(() => {
    const item = items[active];
    if (!item) return undefined;
    let alive = true;

    (async () => {
      // 先播当前，再按顺序预取后面几部（串行，避免抢带宽）。
      const entry = await ensureSource(item);
      if (alive && entry) {
        const video = videoRefs.current[item.seriesId];
        if (video) {
          video.play().catch(() => {
            video.muted = true;
            video.play().catch(() => {});
          });
          setPaused(false);
        }
      }
      for (let offset = 1; offset <= 3; offset++) {
        if (!alive) return;
        const next = items[active + offset];
        if (!next || sourcesRef.current[next.seriesId]) continue;
        await ensureSource(next).catch(() => null);
      }
    })();

    return () => { alive = false; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [active, items.length]);

  // src 是异步挂上去的：等它到位再播，否则 play() 会打在还没 src 的元素上被拒。
  useEffect(() => {
    const item = items[active];
    const url = item ? sources[item.seriesId]?.url : '';
    if (!url) return;
    const video = videoRefs.current[item.seriesId];
    if (!video) return;
    video.play().catch(() => {
      video.muted = true;
      video.play().catch(() => {});
    });
    setPaused(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sources, active]);

  // 非当前项一律暂停
  useEffect(() => {
    for (const [id, video] of Object.entries(videoRefs.current)) {
      if (!video) continue;
      if (id !== items[active]?.seriesId) video.pause();
    }
  }, [active, items]);

  function jumpTo(index) {
    const box = listRef.current;
    if (!box || index < 0 || index >= items.length) return;
    box.scrollTo({ top: index * box.clientHeight, behavior: 'smooth' });
    if (index >= items.length - 2 && hasMore && !busyRef.current) load(offset, genre);
  }

  // 滚轮 = 换一部剧（不是换集）。用原生监听并按屏滚动，snap 容器上更可靠。
  useEffect(() => {
    const box = listRef.current;
    if (!box) return undefined;
    const handle = event => {
      event.preventDefault();
      if (Date.now() < wheelLock.current) return;
      wheelLock.current = Date.now() + 650;
      const dir = event.deltaY > 0 ? 1 : -1;
      const current = Math.round(box.scrollTop / box.clientHeight);
      const target = Math.min(items.length - 1, Math.max(0, current + dir));
      if (target === current) return;
      box.scrollTo({ top: target * box.clientHeight, behavior: 'smooth' });
    };
    box.addEventListener('wheel', handle, { passive: false });
    return () => box.removeEventListener('wheel', handle);
  }, [items.length]);

  function switchGenre(id) {
    if (id === genre) return;
    setGenre(id);
    seenRef.current = new Set();
    sourcesRef.current = {};
    setItems([]);
    setSources({});
    setActive(0);
    setOffset(0);
    setHasMore(true);
    load(0, id, true);
  }

  function onScroll() {
    const box = listRef.current;
    if (!box) return;
    const index = Math.round(box.scrollTop / box.clientHeight);
    if (index !== active) setActive(index);
    if (index >= items.length - 2 && hasMore && !busyRef.current) load(offset, genre);
  }

  return (
    <div className="feed-wrap">
      <div className="feed-top">
        <h1 className="page-title">推荐</h1>
        <div className="chips feed-genres">
          {genres.map(item => (
            <button key={item.id} className={`chip ${genre === item.id ? 'active' : ''}`} onClick={() => switchGenre(item.id)}>
              {item.name}
            </button>
          ))}
        </div>
        <span className="muted feed-tip">滚轮切换下一部 · 与普通播放的「下一集」区分</span>
      </div>

      {error && <div className="error feed-error">{error}</div>}

      <div className="feed-stage" ref={listRef} onScroll={onScroll}>
        {items.map((item, index) => {
          const source = sources[item.seriesId];
          const isActive = index === active;
          return (
            <section key={item.seriesId} className="feed-slide">
              <video
                ref={node => { videoRefs.current[item.seriesId] = node; }}
                className="feed-video"
                onLoadedMetadata={event => {
                  const video = event.currentTarget;
                  video.dataset.shape = video.videoWidth && video.videoHeight && video.videoWidth < video.videoHeight ? 'portrait' : 'landscape';
                }}
                onLoadedMetadata={event => {
                  const video = event.currentTarget;
                  video.dataset.shape = video.videoWidth && video.videoHeight && video.videoWidth < video.videoHeight ? 'portrait' : 'landscape';
                }}
                src={source?.url || undefined}
                playsInline
                muted={false}
                onClick={() => {
                  const video = videoRefs.current[item.seriesId];
                  if (!video) return;
                  video.muted = false;
                  if (video.paused) { video.play().catch(() => {}); setPaused(false); }
                  else { video.pause(); setPaused(true); }
                }}
              />
              {isActive && !source && (
                <div className="feed-status">
                  {prepError ? prepError : '正在准备这一部（取流 + 解密）…'}
                </div>
              )}
              <div className="feed-overlay">
                <div className="feed-title">{item.title}</div>
                <div className="feed-meta">
                  {item.episodes > 0 && <span>{item.episodes} 集</span>}
                  {item.plays > 0 && <span>· {(item.plays / 10000).toFixed(1)} 万播放</span>}
                  {item.tags.length > 0 && <span>· {item.tags.slice(0, 2).join(' / ')}</span>}
                </div>
                <div className="feed-actions">
                  <button className="btn small" onClick={() => onOpenSeries(item)}>看选集</button>
                  <button className="btn small ghost" onClick={() => {
                    const video = videoRefs.current[item.seriesId];
                    if (!video) return;
                    if (video.paused) { video.play().catch(() => {}); setPaused(false); }
                    else { video.pause(); setPaused(true); }
                  }}>{paused && isActive ? '继续' : '暂停'}</button>
                </div>
              </div>
              <div className="feed-side">
                <button className="side-btn" onClick={() => jumpTo(index - 1)} disabled={index === 0} title="上一部">↑</button>
                <button className="side-btn" onClick={() => jumpTo(index + 1)} disabled={index >= items.length - 1} title="下一部">↓</button>
              </div>
            </section>
          );
        })}
        {loading && <div className="feed-loading">正在加载…</div>}
        {!loading && !items.length && !error && <div className="feed-loading">暂无推荐</div>}
      </div>
    </div>
  );
}
