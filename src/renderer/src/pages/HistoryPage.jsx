import { useEffect, useState } from 'react';
import { formatDate, formatTime } from '../utils.js';

export default function HistoryPage({ onOpenSeries, toast }) {
  const [items, setItems] = useState([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    window.api.history.list()
      .then(list => setItems(list))
      .catch(() => {})
      .finally(() => setLoading(false));
  }, []);

  async function remove(event, item) {
    event.stopPropagation();
    await window.api.history.remove(item.seriesId);
    setItems(current => current.filter(entry => entry.seriesId !== item.seriesId));
    toast('已删除该观看记录');
  }

  return (
    <div className="page">
      <h1 className="page-title">观看记录</h1>
      <p className="page-desc">只保存在本机，点击任意一条进入详情页，从上次看到的位置继续。</p>
      {loading && <div className="empty">正在读取记录…</div>}
      {!loading && items.length === 0 && <div className="empty">还没有观看记录，播放任意一集后会自动记录。</div>}
      {items.map(item => {
        const percent = item.duration ? Math.min(100, Math.round((item.position / item.duration) * 100)) : 0;
        return (
          <div key={item.seriesId} className="list-item" onClick={() => onOpenSeries(item)}>
            {item.cover ? <img src={item.cover} alt="" referrerPolicy="no-referrer" /> : <div className="list-cover-fallback" />}
            <div className="grow">
              <div className="t">{item.title}</div>
              <div className="s">
                看到第 {item.index} 集 / 共 {item.total} 集 · {formatTime(item.position)} · {formatDate(item.updatedAt)}
              </div>
              <div className="progress-line"><i style={{ width: `${percent}%` }} /></div>
            </div>
            <button className="btn small ghost" onClick={event => remove(event, item)}>删除</button>
          </div>
        );
      })}
    </div>
  );
}
