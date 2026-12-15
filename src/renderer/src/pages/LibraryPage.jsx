import { useEffect, useState } from 'react';
import { formatDate } from '../utils.js';

export default function LibraryPage({ onOpenSeries, toast }) {
  const [items, setItems] = useState([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    window.api.library.list()
      .then(list => setItems(list))
      .catch(() => {})
      .finally(() => setLoading(false));
  }, []);

  async function remove(event, item) {
    event.stopPropagation();
    await window.api.library.toggle(item);
    setItems(current => current.filter(entry => entry.seriesId !== item.seriesId));
    toast(`已将《${item.title}》移出剧库`);
  }

  return (
    <div className="page">
      <h1 className="page-title">我的剧库</h1>
      <p className="page-desc">收藏的短剧都在这里，点击进入详情继续追。</p>
      {loading && <div className="empty">正在读取剧库…</div>}
      {!loading && items.length === 0 && <div className="empty">剧库还是空的，去「发现短剧」搜一部加入吧。</div>}
      {items.map(item => (
        <div key={item.seriesId} className="list-item" onClick={() => onOpenSeries(item)}>
          {item.cover ? <img src={item.cover} alt="" referrerPolicy="no-referrer" /> : <div className="list-cover-fallback" />}
          <div className="grow">
            <div className="t">{item.title}</div>
            <div className="s">共 {item.total} 集 · {formatDate(item.addedAt)} 加入</div>
          </div>
          <button className="btn small ghost" onClick={event => remove(event, item)}>移出</button>
        </div>
      ))}
    </div>
  );
}
