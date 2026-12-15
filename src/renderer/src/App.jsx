import { useCallback, useEffect, useRef, useState } from 'react';
import SearchPage from './pages/SearchPage.jsx';
import FeedPage from './pages/FeedPage.jsx';
import DetailPage from './pages/DetailPage.jsx';
import LibraryPage from './pages/LibraryPage.jsx';
import HistoryPage from './pages/HistoryPage.jsx';
import DownloadsPage from './pages/DownloadsPage.jsx';
import SettingsPage from './pages/SettingsPage.jsx';
import Player from './Player.jsx';

const NAV = [
  { key: 'feed', icon: '荐', label: '推荐' },
  { key: 'search', icon: '搜', label: '发现短剧' },
  { key: 'library', icon: '库', label: '我的剧库' },
  { key: 'history', icon: '史', label: '观看记录' },
  { key: 'downloads', icon: '下', label: '下载管理' },
  { key: 'settings', icon: '设', label: '设置' },
];

export default function App() {
  const [nav, setNav] = useState('search');
  const [detailId, setDetailId] = useState(null);
  const [player, setPlayer] = useState(null);
  const [settings, setSettings] = useState({
    quality: 'auto', autoNext: true, downloadDir: '',
    threads: 4, concurrency: 2,
    danmaku: true, danmakuOpacity: 0.85, danmakuSize: 22,
  });
  const [appVersion, setAppVersion] = useState('');
  const [toastMsg, setToastMsg] = useState('');
  const [merge, setMerge] = useState(null);
  const toastTimer = useRef(null);

  const toast = useCallback(message => {
    setToastMsg(message);
    clearTimeout(toastTimer.current);
    toastTimer.current = setTimeout(() => setToastMsg(''), 3600);
  }, []);

  useEffect(() => {
    window.api.settings.get()
      .then(data => { setSettings(prev => ({ ...prev, ...data.settings })); if (data.version) setAppVersion(data.version); })
      .catch(() => {});
    return window.api.merge.onUpdate(info => {
      setMerge(current => ({ ...(current || {}), ...info }));
      if (info.status === 'done') {
        const skipped = info.skippedPreviews ? ` · 已跳过 ${info.skippedPreviews} 集预告片` : '';
        toast(`合集合并完成：${info.output || info.path || ''}${info.danmakuCount ? ` · 弹幕 ${info.danmakuCount} 条${info.assPath ? '（已生成 .ass 字幕）' : ''}` : ''}${skipped}`);
      }
      if (info.status === 'error') toast(`合并失败：${info.error}`);
    });
  }, [toast]);

  function openSeries(target) {
    setDetailId(String(target?.seriesId ?? target));
  }

  function renderPage() {
    if (detailId) {
      return (
        <>
          <div className="back-bar">
            <button className="btn small ghost" onClick={() => setDetailId(null)}>‹ 返回</button>
          </div>
          <DetailPage
            seriesId={detailId}
            onOpenSeries={openSeries}
            onPlay={(detail, index, resumeAt) => setPlayer({ series: detail, index, resumeAt })}
            toast={toast}
          />
        </>
      );
    }
    if (nav === 'feed') return <FeedPage onOpenSeries={openSeries} />;
    if (nav === 'search') return (
      <SearchPage
        onOpenSeries={openSeries}
      />
    );
    if (nav === 'library') return <LibraryPage onOpenSeries={openSeries} toast={toast} />;
    if (nav === 'history') return <HistoryPage onOpenSeries={openSeries} toast={toast} />;
    if (nav === 'downloads') return <DownloadsPage onOpenSeries={openSeries} toast={toast} />;
    return <SettingsPage settings={settings} onSaved={next => setSettings(prev => ({ ...prev, ...next }))} toast={toast} />;
  }

  return (
    <div className="app">
      <aside className="sidebar">
        <div className="brand">
          <div className="brand-logo">众</div>
          <div>
            <div className="brand-text">众神短剧OB</div>
            <div className="sidebar-sub">本地高清 · 弹幕 · 离线缓存</div>
          </div>
        </div>
        {NAV.map(item => (
          <button
            key={item.key}
            className={`nav-item ${!detailId && nav === item.key ? 'active' : ''}`}
            onClick={() => { setNav(item.key); setDetailId(null); }}
          >
            <span className="nav-icon">{item.icon}</span>
            {item.label}
          </button>
        ))}
        <div className="sidebar-foot">
          <div>众神短剧OB{appVersion ? ` v${appVersion}` : ''} · 本地播放器</div>
          <div>内容来自红果 App 接口，仅供个人学习与离线观看</div>
        </div>
      </aside>

      <main className="main">{renderPage()}</main>




      {player && (
        <Player
          series={player.series}
          startIndex={player.index}
          resumeAt={player.resumeAt}
          quality={settings.quality}
          autoNext={settings.autoNext}
          settings={settings}
          onClose={() => setPlayer(null)}
          onOpenDetail={() => {
            const seriesId = player.series.seriesId;
            setPlayer(null);
            setDetailId(String(seriesId));
          }}
          toast={toast}
        />
      )}

      {merge && (
        <div className="merge-banner">
          <div className="t">
            {merge.status === 'running' && `正在合并 ${merge.title || ''}（${Math.round((merge.progress || 0) * 100)}%）`}
            {merge.status === 'done' && `合并完成：${merge.output || merge.path || ''}`}
            {merge.status === 'error' && `合并失败：${merge.error}`}
          </div>
          {merge.status === 'running' && <div className="bar"><i style={{ width: `${(merge.progress || 0) * 100}%` }} /></div>}
          <div className="merge-actions">
            {merge.status === 'running' && (
              <button className="btn small" onClick={() => window.api.merge.cancel(merge.id)}>取消</button>
            )}
            {merge.status === 'done' && (
              <button className="btn small" onClick={() => window.api.openFolder(merge.path)}>打开文件夹</button>
            )}
            {merge.status !== 'running' && (
              <button className="btn small ghost" onClick={() => setMerge(null)}>关闭</button>
            )}
          </div>
        </div>
      )}

      {toastMsg && <div className="toast">{toastMsg}</div>}
    </div>
  );
}
