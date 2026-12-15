import { useEffect, useRef, useState } from 'react';
import OtherPlayer from '../components/OtherPlayer.jsx';

/**
 * 其他源页面。
 *
 * 与红果完全分开：自己的分类、自己的详情、自己的播放器；
 * 播放全程不调用 history.save，所以不会出现在「观看记录」里。
 *
 * 源列表来自主进程注册表（sources/index.js），这里只负责渲染与切换。
 */
export default function OtherSourcePage({ onClose }) {
  const [sources, setSources] = useState([]);
  const [sourceId, setSourceId] = useState('');
  const [categoryId, setCategoryId] = useState('');
  const [items, setItems] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [detail, setDetail] = useState(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [playing, setPlaying] = useState(null);
  const [progress, setProgress] = useState(null);
  const [hint, setHint] = useState('');
  const [slow, setSlow] = useState(false);
  // 部分源的封面 CDN 返回加密二进制（浏览器解不出来），加载失败就退化成标题首字。
  const [brokenCovers, setBrokenCovers] = useState({});
  const pendingRef = useRef(null);
  const listToken = useRef(0);

  useEffect(() => {
    if (!loading) { setSlow(false); return undefined; }
    const timer = setTimeout(() => setSlow(true), 6000);
    return () => clearTimeout(timer);
  }, [loading]);

  const activeSource = sources.find(source => source.id === sourceId) || null;
  const categories = activeSource?.categories || [];

  useEffect(() => {
    window.api.other.sources()
      .then(list => {
        const available = Array.isArray(list) ? list : [];
        setSources(available);
        const first = available[0];
        if (!first) {
          setError('没有可用的其他源');
          setLoading(false);
          return null;
        }
        setSourceId(first.id);
        const category = first.categories?.[0]?.id || '';
        setCategoryId(category);
        return window.api.other.list({ source: first.id, category });
      })
      .then(result => {
        if (!result) return;
        setItems(result.items || []);
        setLoading(false);
      })
      .catch(err => {
        setError(err.message || '其他源加载失败');
        setLoading(false);
      });
  }, []);

  useEffect(() => window.api.other.onProgress(info => {
    const pending = pendingRef.current;
    if (!pending) return;
    if (String(info.id) !== String(pending.id) || Number(info.index) !== Number(pending.index)) return;
    setProgress(typeof info.progress === 'number' ? info.progress : 0);
  }), []);

  async function loadList(nextSource, nextCategory) {
    setLoading(true);
    setError('');
    setDetail(null);
    setHint('');
    const token = ++listToken.current;
    try {
      const result = await window.api.other.list({ source: nextSource, category: nextCategory });
      if (token !== listToken.current) return;
      setItems(result?.items || []);
    } catch (err) {
      if (token === listToken.current) setError(err.message || '加载失败');
    } finally {
      if (token === listToken.current) setLoading(false);
    }
  }

  function switchSource(nextId) {
    if (nextId === sourceId) return;
    const next = sources.find(source => source.id === nextId);
    const category = next?.categories?.[0]?.id || '';
    setSourceId(nextId);
    setCategoryId(category);
    setBrokenCovers({});
    loadList(nextId, category);
  }

  function switchCategory(nextCategory) {
    if (nextCategory === categoryId) return;
    setCategoryId(nextCategory);
    loadList(sourceId, nextCategory);
  }

  async function openDetail(item) {
    setDetailLoading(true);
    setError('');
    setHint('');
    try {
      const info = await window.api.other.detail({ source: sourceId, id: item.id });
      setDetail({ ...item, ...info });
    } catch (err) {
      setError(err.message || '详情加载失败');
    } finally {
      setDetailLoading(false);
    }
  }

  // 左键：实时播放（m3u8 走本机代理交给 hls.js，不落盘、秒开）
  async function playEpisode(target, episode) {
    const index = Number(episode?.index) || 1;
    const label = episode?.label || `第${index}集`;
    setError('');
    setHint('');
    try {
      const result = await window.api.other.play({ source: sourceId, id: target.id, index });
      setPlaying({ url: result.url, kind: result.kind || 'hls', title: target.title, index, episodes: target.episodes || [] });
    } catch (err) {
      setError(err.message || '播放失败');
    }
  }

  // 右键：无损缓存成本地 mp4（离线可看）；Ctrl+右键删掉这一集的缓存
  async function cacheEpisode(target, episode, { clear = false } = {}) {
    const index = Number(episode?.index) || 1;
    if (clear) {
      try {
        const removed = await window.api.other.clear({ source: sourceId, id: target.id, index });
        setHint(removed ? '已删除本地缓存' : '这一集还没有本地缓存');
      } catch (err) {
        setError(err.message);
      }
      return;
    }
    pendingRef.current = { id: target.id, index };
    setProgress(0);
    setError('');
    try {
      const result = await window.api.other.cache({ source: sourceId, id: target.id, index, title: target.title });
      setHint(result.cached ? '已在缓存里，直接用本地文件播放' : '已缓存到「_其他源」目录');
      setPlaying({ url: result.url, kind: 'file', title: target.title, index, episodes: target.episodes || [] });
    } catch (err) {
      setError(err.message || '缓存失败');
    } finally {
      pendingRef.current = null;
      setProgress(null);
    }
  }

  async function resetPassword() {
    if (!window.confirm('重置后本机不再保存其他源密码，下次进入需要重新设置。继续？')) return;
    await window.api.other.resetPassword();
    onClose?.();
  }

  return (
    <div className="other-page">
      <div className="other-head">
        <div>
          <h1 className="page-title">其他源</h1>
          <p className="page-desc">独立片源，播放不写入观看记录；首次播放会先缓存到本地。</p>
        </div>
        <div className="other-head-actions">
          <button className="btn small ghost" onClick={() => window.api.other.openFolder(sourceId)}>缓存目录</button>
          <button className="btn small ghost" onClick={resetPassword} title="清掉本机保存的其他源密码">重置密码</button>
          <button className="btn small" onClick={onClose}>返回红果</button>
        </div>
      </div>

      {sources.length > 1 && (
        <div className="chips other-sources">
          {sources.map(source => (
            <button
              key={source.id}
              className={`chip ${sourceId === source.id ? 'active' : ''}`}
              onClick={() => switchSource(source.id)}
            >
              {source.name}
            </button>
          ))}
        </div>
      )}

      <div className="chips">
        {categories.map(category => (
          <button
            key={category.id}
            className={`chip ${categoryId === category.id ? 'active' : ''}`}
            onClick={() => switchCategory(category.id)}
          >
            {category.name}
          </button>
        ))}
      </div>

      {error && (
        <div className="error">
          {error}
          <button className="mini-link" onClick={() => loadList(sourceId, categoryId)}>重试</button>
        </div>
      )}
      {hint && <div className="hintline">{hint}</div>}

      {loading && (
        <div className="empty">
          正在加载…
          {slow && <span className="hintline">源站响应较慢，超过 20 秒会报错并可以点重试</span>}
        </div>
      )}

      {!loading && !detail && (
        <div className="grid">
          {items.map(item => (
            <div key={item.id} className="card" onClick={() => openDetail(item)} title={item.desc || item.title}>
              <div className="cover">
                {item.cover && !brokenCovers[item.id]
                  ? (
                    <img
                      src={item.cover}
                      alt=""
                      loading="lazy"
                      referrerPolicy="no-referrer"
                      onError={() => setBrokenCovers(prev => ({ ...prev, [item.id]: true }))}
                    />
                  )
                  : <div className="other-cover-fallback">{item.title.slice(0, 1)}</div>}
                {item.episodes > 1 && <span className="badge">{item.episodes} 集</span>}
              </div>
              <div className="name" title={item.title}>{item.title}</div>
              <div className="sub">{item.score || item.tags?.slice(0, 2).join(' · ') || item.note || ''}</div>
            </div>
          ))}
          {!items.length && <div className="empty">这个分类暂时没有内容。</div>}
        </div>
      )}

      {detail && (
        <div className="other-detail">
          <button className="btn small ghost" onClick={() => setDetail(null)}>‹ 返回列表</button>
          <div className="other-detail-body">
            {detail.cover && !brokenCovers[detail.id]
              ? (
                <img
                  className="other-detail-cover"
                  src={detail.cover}
                  alt=""
                  referrerPolicy="no-referrer"
                  onError={() => setBrokenCovers(prev => ({ ...prev, [detail.id]: true }))}
                />
              )
              : <div className="other-detail-cover other-cover-fallback">{detail.title.slice(0, 1)}</div>}
            <div className="other-detail-info">
              <h2>{detail.title}</h2>
              <div className="meta-row">
                {detail.tags?.map(tag => <span key={tag} className="meta-pill">{tag}</span>)}
                {detail.episodes?.length > 1 && <span className="meta-pill">共 {detail.episodes.length} 集</span>}
              </div>
              {detail.desc && <p className="desc">{detail.desc}</p>}
              <div className="other-episodes">
                {detail.episodes.map(episode => (
                  <button
                    key={episode.index}
                    className="ep other-ep"
                    title={`播放 ${episode.label}`}
                    onContextMenu={event => { event.preventDefault(); cacheEpisode(detail, episode, { clear: event.ctrlKey }); }}
                    onClick={() => playEpisode(detail, episode)}
                  >
                    {episode.label}
                  </button>
                ))}
              </div>
              <div className="hintline">左键实时播放（秒开、不占磁盘）；右键缓存到本地（可离线），Ctrl+右键删掉该集缓存。</div>
            </div>
          </div>
        </div>
      )}

      {detailLoading && <div className="empty">正在读取详情…</div>}

      {progress !== null && (
        <div className="other-progress-mask">
          <div className="other-progress">
            <div className="phase">正在缓存这一集（无损封装，不转码）</div>
            <div className="bar"><i style={{ width: `${Math.round((progress || 0) * 100)}%` }} /></div>
            <div className="phase">{Math.round((progress || 0) * 100)}%</div>
          </div>
        </div>
      )}

      {playing && (
        <OtherPlayer
        src={playing.url}
        kind={playing.kind}
        title={playing.title}
        index={playing.index}
        episodes={playing.episodes}
        onSwitch={episode => playEpisode({ ...detail, ...playing, episodes: playing.episodes }, episode)}
        onClose={() => setPlaying(null)}
      />
      )}
    </div>
  );
}
