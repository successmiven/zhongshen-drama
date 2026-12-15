import { useEffect, useMemo, useState } from 'react';
import { formatBytes } from '../utils.js';

const STATUS_TEXT = {
  queued: '排队中',
  running: '下载中',
  paused: '已暂停',
  done: '已完成',
  error: '失败',
};

const REASON_TEXT = {
  preview: '预告片',
  short: '时长过短',
  tiny: '文件过小',
};

export default function DownloadsPage({ onOpenSeries, toast }) {
  const [tasks, setTasks] = useState([]);
  const [audit, setAudit] = useState(null);
  const [auditing, setAuditing] = useState(false);
  const [now, setNow] = useState(Date.now());

  useEffect(() => {
    window.api.downloads.tasks().then(setTasks).catch(() => {});
    return window.api.downloads.onUpdate(setTasks);
  }, []);

  // 有任务在「等上游配额自动重试」时，每秒刷新倒计时。
  useEffect(() => {
    if (!tasks.some(task => task.status === 'queued' && task.retryAt > Date.now())) return undefined;
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [tasks]);

  const groups = useMemo(() => {
    const map = new Map();
    for (const task of tasks) {
      if (!map.has(task.seriesId)) {
        map.set(task.seriesId, { seriesId: task.seriesId, title: task.title, cover: task.cover, total: task.total, items: [] });
      }
      map.get(task.seriesId).items.push(task);
    }
    return [...map.values()]
      .map(group => {
        group.items.sort((a, b) => a.index - b.index);
        const done = group.items.filter(item => item.status === 'done').length;
        const active = group.items.filter(item => item.status === 'running' || item.status === 'queued').length;
        const paused = group.items.filter(item => item.status === 'paused').length;
        const error = group.items.filter(item => item.status === 'error').length;
        const latest = Math.max(...group.items.map(item => item.createdAt || 0));
        return { ...group, done, active, paused, error, latest };
      })
      .sort((a, b) => b.latest - a.latest);
  }, [tasks]);

  async function clear(statuses, label) {
    const next = await window.api.downloads.clear(statuses);
    setTasks(next);
    toast(`已清空${label}任务（不会删除已下载的视频）`);
  }

  async function resumeAll() {
    const count = await window.api.downloads.resumeAll();
    toast(count ? `已继续 ${count} 个任务` : '没有可继续的任务');
  }

  async function runAudit() {
    setAuditing(true);
    try {
      const result = await window.api.downloads.audit();
      setAudit(result);
      if (!result.broken.length) toast(`已检查 ${result.scanned} 集，没有发现异常`);
    } catch (error) {
      toast(`体检失败：${error.message}`);
    } finally {
      setAuditing(false);
    }
  }

  async function removeBroken() {
    const entries = audit?.broken || [];
    if (!entries.length) return;
    if (!window.confirm(`将删除 ${entries.length} 个残缺文件（不影响其他集），删除后可重新下载。继续？`)) return;
    const removed = await window.api.downloads.removeEpisodes(entries);
    toast(`已删除 ${removed} 集残缺文件`);
    setAudit(null);
    const result = await window.api.downloads.audit().catch(() => null);
    if (result) setAudit(result.broken.length ? result : null);
  }

  const running = tasks.filter(task => task.status === 'running' || task.status === 'queued').length;
  const finished = tasks.filter(task => task.status === 'done').length;
  const failed = tasks.filter(task => task.status === 'error').length;
  const paused = tasks.filter(task => task.status === 'paused').length;

  return (
    <div className="page">
      <h1 className="page-title">下载管理</h1>
      <p className="page-desc">
        正在处理 {running} · 已暂停 {paused} · 已完成 {finished} · 失败 {failed}。中断的下载会保留分片，继续时从断点续传。
      </p>
      <div className="chips">
        <button className="chip" onClick={resumeAll}>全部继续</button>
        <button className="chip" onClick={runAudit} disabled={auditing}>{auditing ? '体检中…' : '体检已缓存'}</button>
        <button className="chip" onClick={() => clear(['done'], '已完成')}>清空已完成</button>
        <button className="chip" onClick={() => clear(['error'], '失败')}>清空失败</button>
      </div>

      {audit && (
        <div className="audit-panel">
          <div className="audit-head">
            扫描 {audit.scanned} 集，发现 {audit.broken.length} 集异常
            <span className="muted">（时长过短的多半是官网 10 秒预告片或下载被截断）</span>
          </div>
          {audit.broken.length > 0 && (
            <>
              <div className="audit-list">
                {audit.broken.slice(0, 200).map(item => (
                  <div key={`${item.dir}-${item.index}`} className="audit-row">
                    <span className="audit-title" title={item.title}>{item.title}</span>
                    <span>第 {item.index} 集</span>
                    <span className="muted">{item.duration ? `${item.duration.toFixed(1)}s` : '时长未知'}</span>
                    <span className="muted">{formatBytes(item.size)}</span>
                    <span className={`audit-tag ${item.reason}`}>{REASON_TEXT[item.reason] || item.reason}</span>
                  </div>
                ))}
              </div>
              <div className="audit-actions">
                <button className="btn small" onClick={removeBroken}>删除这些残缺集</button>
                <button className="btn small ghost" onClick={() => setAudit(null)}>关闭</button>
              </div>
            </>
          )}
        </div>
      )}

      {groups.length === 0 && <div className="empty">暂无下载任务。在详情页点「缓存全集」或右键单集即可加入队列。</div>}

      {groups.map(group => (
        <div key={group.seriesId} className="download-group">
          <div className="download-head">
            <button className="link-title" onClick={() => onOpenSeries(group)}>{group.title}</button>
            <span className="muted">已缓存 {group.done} / {group.items.length} 集</span>
          </div>
          {group.items.map(task => (
            <div key={task.id} className="task-row">
              <div>
                <div className="task-title">第 {task.index} 集</div>
                <div className="task-sub">
                  {task.quality || '自动清晰度'}
                  {task.totalBytes ? ` · ${formatBytes(task.status === 'done' ? task.totalBytes : task.received || 0)} / ${formatBytes(task.totalBytes)}` : ''}
                  {task.path ? ` · ${task.path.split(/[\\/]/).slice(-2).join('/')}` : ''}
                </div>
              </div>
              <div className="bar">
                <i style={{ width: `${Math.round((task.status === 'done' ? 1 : task.progress || 0) * 100)}%` }} />
              </div>
              <div className={`status ${task.status === 'done' ? 'done' : ''} ${task.status === 'error' ? 'error' : ''}`}>
                <span title={task.status === 'error' || task.retryAt ? task.error : undefined}>
                  {task.status === 'running'
                    ? `${Math.round((task.progress || 0) * 100)}%`
                    : task.status === 'error' ? task.error || '失败'
                      : task.status === 'queued' && task.retryAt > now
                        ? `等待重试 ${Math.ceil((task.retryAt - now) / 1000)}s`
                        : STATUS_TEXT[task.status]}
                </span>
                {['running', 'queued'].includes(task.status) && (
                  <button className="mini-link" onClick={() => window.api.downloads.pause(task.id)}>暂停</button>
                )}
                {['error', 'paused'].includes(task.status) && (
                  <button className="mini-link" onClick={() => window.api.downloads.resume(task.id)}>继续</button>
                )}
                {task.status === 'done' && (
                  <button
                    className="mini-link"
                    onClick={() => window.api.openFolder(task.path)}
                    title="打开所在文件夹"
                  >目录</button>
                )}
              </div>
            </div>
          ))}
        </div>
      ))}
    </div>
  );
}
