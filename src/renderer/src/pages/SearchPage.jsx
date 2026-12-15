import { useEffect, useRef, useState } from 'react';

const RECENT_KEY = 'hg.recent';

function loadRecent() {
  try { return JSON.parse(localStorage.getItem(RECENT_KEY) || '[]'); } catch { return []; }
}

export default function SearchPage({ onOpenSeries }) {
  const [query, setQuery] = useState('');
  const [results, setResults] = useState([]);
  const [recent, setRecent] = useState(loadRecent);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [focused, setFocused] = useState(false);
  const requestId = useRef(0);

  useEffect(() => {
    const keyword = query.trim();
    if (!keyword) {
      setResults([]);
      setError('');
      setLoading(false);
      return;
    }
    const current = ++requestId.current;
    setLoading(true);
    const timer = setTimeout(async () => {
      try {
        const response = await window.api.search(keyword, 1);
        if (current !== requestId.current) return;
        setResults(response.results || []);
        setError('');
      } catch (err) {
        if (current !== requestId.current) return;
        setResults([]);
        setError(err.message);
      } finally {
        if (current === requestId.current) setLoading(false);
      }
    }, 250);
    return () => clearTimeout(timer);
  }, [query]);

  function remember(keyword) {
    const value = keyword.trim();
    if (!value) return;
    const next = [value, ...recent.filter(item => item !== value)].slice(0, 10);
    setRecent(next);
    localStorage.setItem(RECENT_KEY, JSON.stringify(next));
  }

  function open(series) {
    remember(query);
    setFocused(false);
    onOpenSeries(series);
  }

  const showSuggest = focused && query.trim() && results.length > 0;

  return (
    <div className="page">
      <h1 className="page-title">发现短剧</h1>
      <p className="page-desc">搜索红果短剧，支持边输边搜。播放与缓存走 App 高清片源。</p>

      <div className="searchbar">
        <input
          value={query}
          onChange={event => setQuery(event.target.value)}
          onFocus={() => setFocused(true)}
          onBlur={() => setTimeout(() => setFocused(false), 160)}
          onKeyDown={event => { if (event.key === 'Enter' && results[0]) open(results[0]); }}
          placeholder="输入剧名，例如：宴律、闪婚、豪门"
          autoFocus
        />
        <span className="hint">{loading ? '搜索中' : 'Enter 打开第一条'}</span>
        {showSuggest && (
          <div className="suggest">
            {results.slice(0, 6).map(item => (
              <div
                key={item.seriesId}
                className="suggest-item"
                onMouseDown={event => { event.preventDefault(); open(item); }}
              >
                {item.cover && <img src={item.cover} alt="" referrerPolicy="no-referrer" />}
                <span className="t">{item.title}</span>
                <span className="n">{item.episodeCount ? `${item.episodeCount}集` : ''}</span>
              </div>
            ))}
          </div>
        )}
      </div>


      {recent.length > 0 && !query && (
        <>
          <div className="section-title">最近搜索 <span className="muted">点击直接搜索</span></div>
          <div className="chips">
            {recent.map(item => (
              <button key={item} className="chip" onClick={() => setQuery(item)}>{item}</button>
            ))}
          </div>
        </>
      )}

      {error && <div className="error">{error}</div>}

      {!query && (
        <div className="empty">输入剧名开始搜索。搜索接口已实测可用，返回剧名、集数与封面。</div>
      )}

      {query && !loading && !error && results.length === 0 && (
        <div className="empty">没有找到“{query.trim()}”，换个关键词试试。</div>
      )}

      {results.length > 0 && (
        <div className="grid">
          {results.map(item => (
            <div key={item.seriesId} className="card" onClick={() => open(item)}>
              <div className="cover">
                {item.cover && <img src={item.cover} alt="" loading="lazy" referrerPolicy="no-referrer" />}
                {item.episodeCount > 0 && <span className="badge">{item.episodeCount} 集</span>}
              </div>
              <div className="name" title={item.title}>{item.title}</div>
              <div className="sub">
                {[item.heat, item.likes].filter(Boolean).join(' · ') || item.tags?.slice(0, 2).join(' · ') || ''}
              </div>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
