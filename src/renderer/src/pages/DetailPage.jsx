import { useEffect, useState } from 'react';
import { formatBytes } from '../utils.js';

export default function DetailPage({ seriesId, onOpenSeries, onPlay, toast }) {
  const [detail, setDetail] = useState(null);
  const [seasons, setSeasons] = useState([]);
  const [local, setLocal] = useState({});
  const [localCover, setLocalCover] = useState('');
  const [inLibrary, setInLibrary] = useState(false);
  const [history, setHistory] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    let alive = true;
    setLoading(true);
    setError('');
    setDetail(null);
    setLocalCover('');
    (async () => {
      try {
        const info = await window.api.detail(seriesId);
        if (!alive) return;
        setDetail(info);
        setLoading(false);
        const [seasonInfo, library, localMap, historyList] = await Promise.all([
          window.api.seasons(info.title).catch(() => ({ seasons: [] })),
          window.api.library.list().catch(() => []),
          window.api.downloads.localMap({ seriesId: info.seriesId, title: info.title, total: info.total }).catch(() => ({})),
          window.api.history.list().catch(() => []),
        ]);
        if (!alive) return;
        setSeasons(seasonInfo.seasons || []);
        setInLibrary(library.some(item => item.seriesId === info.seriesId));
        setLocal(localMap || {});
        setHistory(historyList.find(item => item.seriesId === info.seriesId) || null);
        window.api.downloads.cover({ seriesId: info.seriesId, title: info.title })
          .then(url => { if (alive) setLocalCover(url || ''); })
          .catch(() => {});
      } catch (err) {
        if (!alive) return;
        setError(err.message);
        setLoading(false);
      }
    })();
    return () => { alive = false; };
  }, [seriesId]);

  useEffect(() => {
    if (!detail) return undefined;
    let timer = 0;
    const off = window.api.downloads.onUpdate(() => {
      clearTimeout(timer);
      timer = setTimeout(async () => {
        const map = await window.api.downloads
          .localMap({ seriesId: detail.seriesId, title: detail.title, total: detail.total })
          .catch(() => ({}));
        setLocal(map || {});
      }, 600);
    });
    return () => { off?.(); clearTimeout(timer); };
  }, [detail]);

  async function toggleLibrary() {
    if (!detail) return;
    const result = await window.api.library.toggle(detail);
    setInLibrary(result.inLibrary);
    toast(result.inLibrary ? '已加入剧库' : '已移出剧库');
  }

  async function downloadAll() {
    if (!detail) return;
    if (detail.episodes.length > 20
      && !window.confirm(`将把 ${detail.episodes.length} 集全部加入下载队列，可能占用较多带宽和磁盘，继续？`)) return;
    const added = await window.api.downloads.enqueue(detail, detail.episodes);
    toast(added.length ? `已加入下载队列：${added.length} 集` : '该剧已全部在队列或已缓存');
  }

  async function downloadOne(episode) {
    if (!detail) return;
    const added = await window.api.downloads.enqueue(detail, [episode]);
    toast(added.length ? `第 ${episode.index} 集已加入下载` : `第 ${episode.index} 集已在队列或已缓存`);
  }

  async function mergeAll() {
    if (!detail) return;
    const mergedCount = Object.keys(local).length;
    if (mergedCount < 2) return toast('至少缓存 2 集才能合并');
    const job = await window.api.merge.start(detail);
    toast(`开始合并 ${mergedCount} 集（任务 ${job.id.slice(-6)}）`);
  }

  if (loading) return <div className="page"><div className="empty">正在加载详情…</div></div>;
  if (error) return <div className="page"><div className="error">{error}</div></div>;
  if (!detail) return null;

  const cachedCount = Object.keys(local).length;
  const startIndex = history?.index || 1;

  return (
    <div className="page">
      <div className="detail">
        <div className="detail-cover">
          {(detail.cover || localCover) && (
            <img
              key={detail.seriesId}
              src={detail.cover || localCover}
              alt=""
              referrerPolicy="no-referrer"
              onError={event => {
                const img = event.currentTarget;
                if (localCover && img.dataset.localCover !== '1') {
                  img.dataset.localCover = '1';
                  img.src = localCover;
                }
              }}
            />
          )}
        </div>
        <div className="detail-info">
          <h1>{detail.title}</h1>
          <div className="meta-row">
            <span className="meta-pill">共 {detail.total} 集</span>
            {detail.tags?.slice(0, 3).map(tag => <span key={tag} className="meta-pill">{tag}</span>)}
            {cachedCount > 0 && <span className="meta-pill">已缓存 {cachedCount} 集</span>}
            {history && <span className="meta-pill">上次看到第 {history.index} 集</span>}
          </div>
          {detail.description && <p className="desc">{detail.description}</p>}
          <div className="actions">
            <button
              className="btn primary"
              onClick={() => onPlay(detail, startIndex, history?.index === startIndex ? history.position : 0)}
            >
              {history ? `继续播放 第${startIndex}集` : '开始播放'}
            </button>
            <button className="btn" onClick={downloadAll}>缓存全集</button>
            <button className="btn" onClick={mergeAll} disabled={cachedCount < 2}>
              合并已缓存（{cachedCount}）
            </button>
            <button className="btn ghost" onClick={toggleLibrary}>
              {inLibrary ? '已在剧库' : '加入剧库'}
            </button>
          </div>
        </div>
      </div>

      {seasons.length > 0 && (
        <>
          <div className="section-title">系列季 <span className="muted">按标题自动归族</span></div>
          <div className="chips">
            {seasons.map(item => (
              <button key={item.seriesId} className="chip" onClick={() => onOpenSeries(item)}>
                第 {item.season.season} 季 · {item.title}
              </button>
            ))}
          </div>
        </>
      )}

      <div className="section-title">
        选集 <span className="muted">{detail.total} 集，点击播放会自动缓存</span>
      </div>
      <div className="episode-grid">
        {detail.episodes.map(episode => {
          const info = local[episode.index];
          const isLocal = !!info;
          // 10 秒预告片 / 截断文件也占着「已缓存」的位置，但绝不该被当成正常集，
          // 这里用琥珀色单独标出来，点进去仍可播放，方便用户判断后再清理。
          const short = isLocal && (info.preview || (info.duration > 0 && info.duration < 20));
          const title = short
            ? `仅 ${info.duration ? info.duration.toFixed(1) : '?'} 秒（疑似预告片或下载截断），建议到「下载管理 → 体检已缓存」清理`
            : isLocal ? `已缓存 ${formatBytes(info.size)}` : '点击播放并缓存';
          return (
            <button
              key={episode.vid}
              className={`ep ${isLocal ? 'local' : ''} ${short ? 'short' : ''}`}
              title={title}
              onClick={() => onPlay(detail, episode.index)}
              onContextMenu={event => { event.preventDefault(); downloadOne(episode); }}
            >
              {episode.index}
              {isLocal && <i className="dot" />}
            </button>
          );
        })}
      </div>
      <p className="hintline">提示：右键任意集数可单独加入下载队列；已缓存的集数带绿点，琥珀色表示该集只有 10 秒预告片或文件不完整。</p>
    </div>
  );
}
