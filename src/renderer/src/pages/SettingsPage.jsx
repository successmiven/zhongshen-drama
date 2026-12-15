import { useEffect, useRef, useState } from 'react';

const QUALITIES = [
  { value: 'auto', label: '自动（最高画质）' },
  { value: '1080', label: '1080P' },
  { value: '720', label: '720P' },
  { value: '540', label: '540P' },
];

const THREADS = [1, 2, 3, 4, 5, 6, 8];
const CONCURRENCY = [1, 2, 3, 4, 5, 6];

export default function SettingsPage({ settings, onSaved, toast }) {
  const [downloadDir, setDownloadDir] = useState(settings.downloadDir || '');
  const [effectiveDir, setEffectiveDir] = useState(settings.downloadDir || '');
  const [quality, setQuality] = useState(settings.quality || 'auto');
  const [autoNext, setAutoNext] = useState(settings.autoNext !== false);
  const [threads, setThreads] = useState(settings.threads || 4);
  const [concurrency, setConcurrency] = useState(settings.concurrency || 2);
  const [danmaku, setDanmaku] = useState(settings.danmaku !== false);
  const [danmakuOpacity, setDanmakuOpacity] = useState(settings.danmakuOpacity ?? 0.85);
  const [danmakuSize, setDanmakuSize] = useState(settings.danmakuSize || 22);
  const [previewFallback, setPreviewFallback] = useState(settings.previewFallback === true);
  const [commentShortcut, setCommentShortcut] = useState(settings.commentShortcut || 'c');
  const [tools, setTools] = useState(null);
  const [account, setAccount] = useState({ loggedIn: false });
  const [qr, setQr] = useState(null);
  const [qrStatus, setQrStatus] = useState('');
  const qrTimerRef = useRef(null);
  const [diag, setDiag] = useState(null);
  const [diagBusy, setDiagBusy] = useState(false);

  useEffect(() => {
    window.api.account.state().then(setAccount).catch(() => {});
    window.api.settings.get()
      .then(data => {
        setDownloadDir(data.settings.downloadDir || data.downloadRoot || '');
        setEffectiveDir(data.downloadRoot || data.settings.downloadDir || '');
        setQuality(data.settings.quality || 'auto');
        setAutoNext(data.settings.autoNext !== false);
        setThreads(data.settings.threads || 4);
        setConcurrency(data.settings.concurrency || 2);
        setDanmaku(data.settings.danmaku !== false);
        setDanmakuOpacity(data.settings.danmakuOpacity ?? 0.85);
        setDanmakuSize(data.settings.danmakuSize || 22);
        setPreviewFallback(data.settings.previewFallback === true);
        setCommentShortcut(data.settings.commentShortcut || 'c');
        setTools(data.tools);
      })
      .catch(() => {});
  }, []);

  async function pick() {
    const dir = await window.api.pickDir();
    if (dir) setDownloadDir(dir);
  }

  async function save() {
    const result = await window.api.settings.set({
      downloadDir, quality, autoNext, threads, concurrency,
      danmaku, danmakuOpacity, danmakuSize, previewFallback, commentShortcut: String(commentShortcut || 'c').slice(0, 1).toLowerCase(),
    });
    setEffectiveDir(result.downloadRoot);
    onSaved(result.settings);
    toast('设置已保存');
  }

  return (
    <div className="page">
      <h1 className="page-title">设置</h1>
      <p className="page-desc">下载目录与播放偏好保存在本机。</p>

      <div className="field">
        <label>账号</label>
        <div className="row">
          <span className={account.loggedIn ? 'ok' : 'bad'}>
            {account.loggedIn ? '已登录（播放取流需要登录态）' : '未登录（匿名身份已无法取流）'}
          </span>
          <button className="btn" onClick={async () => {
            setQrStatus('正在取二维码…');
            const start = await window.api.account.qrStart();
            if (!start.ok) { setQrStatus(''); toast(start.error || '二维码获取失败'); return; }
            setQr(start);
            setQrStatus('请用手机红果 App 扫码');
            const timer = setInterval(async () => {
              const poll = await window.api.account.qrPoll(start.loginId);
              if (!poll.ok) { setQrStatus(poll.error || '扫码失败'); clearInterval(timer); return; }
              if (poll.status === 'signed-in') {
                clearInterval(timer);
                setQr(null);
                setQrStatus('');
                setAccount(await window.api.account.state());
                toast('登录成功');
              } else if (poll.status === 'expired') {
                clearInterval(timer);
                setQr(null);
                setQrStatus('二维码已过期，请重新获取');
              }
            }, 2000);
            qrTimerRef.current = timer;
          }}>扫码登录</button>
          {account.loggedIn && (
            <button className="btn ghost" onClick={async () => {
              await window.api.account.logout();
              setAccount({ loggedIn: false });
              toast('已退出登录');
            }}>退出登录</button>
          )}
        </div>
        <div className="hintline">用手机红果 App 扫码；登录信息只保存在本机。匿名身份已无法取流，登录后才能播放未缓存的剧集。</div>
        {qr && (
          <div className="qr-box">
            <img src={qr.image} alt="登录二维码" width={190} height={190} />
            <div className="muted">{qrStatus}</div>
            <button className="btn small ghost" onClick={() => { if (qrTimerRef.current) clearInterval(qrTimerRef.current); window.api.account.qrCancel(qr.loginId); setQr(null); setQrStatus(''); }}>取消</button>
          </div>
        )}
        {!qr && qrStatus && <div className="muted" style={{ marginTop: 6 }}>{qrStatus}</div>}
      </div>

      <div className="field">
        <label>下载目录</label>
        <div className="row">
          <input type="text" value={downloadDir} onChange={event => setDownloadDir(event.target.value)} placeholder="选择保存视频的文件夹" />
          <button className="btn" onClick={pick}>选择</button>
          <button className="btn ghost" onClick={() => window.api.openFolder(effectiveDir)}>打开</button>
        </div>
        <div className="hintline">实际生效：{effectiveDir || '默认视频目录'}</div>
      </div>

      <div className="field">
        <label>下载清晰度</label>
        <select value={quality} onChange={event => setQuality(event.target.value)}>
          {QUALITIES.map(item => <option key={item.value} value={item.value}>{item.label}</option>)}
        </select>
        <div className="hintline">「自动」会选择源里分辨率最高的一档；App 片源通常为 1080×1920。</div>
      </div>

      <div className="field">
        <label>下载线程与并发</label>
        <div className="row">
          <div className="inline-field">
            <span>单集分片线程</span>
            <select value={threads} onChange={event => setThreads(Number(event.target.value))}>
              {THREADS.map(value => <option key={value} value={value}>{value} 线程</option>)}
            </select>
          </div>
          <div className="inline-field">
            <span>同时下载集数</span>
            <select value={concurrency} onChange={event => setConcurrency(Number(event.target.value))}>
              {CONCURRENCY.map(value => <option key={value} value={value}>{value} 个任务</option>)}
            </select>
          </div>
        </div>
        <div className="hintline">每集按字节分片并行下载，中断后从已下载位置续传。网络不稳时建议 2~3 线程、2 个任务。</div>
      </div>

      <div className="field">
        <label>播放</label>
        <div className="check-row">
          <input id="autoNext" type="checkbox" checked={autoNext} onChange={event => setAutoNext(event.target.checked)} />
          <label htmlFor="autoNext">播完自动播放下一集</label>
        </div>
      </div>

      <div className="field">
        <label>弹幕</label>
        <div className="check-row">
          <input id="danmaku" type="checkbox" checked={danmaku} onChange={event => setDanmaku(event.target.checked)} />
          <label htmlFor="danmaku">默认显示弹幕（下载时会一并保存每集弹幕）</label>
        </div>
        <div className="slider-row">
          <span>透明度</span>
          <input type="range" min="0.2" max="1" step="0.05" value={danmakuOpacity}
            onChange={event => setDanmakuOpacity(Number(event.target.value))} />
          <b>{Math.round(danmakuOpacity * 100)}%</b>
        </div>
        <div className="slider-row">
          <span>字号</span>
          <input type="range" min="14" max="34" step="1" value={danmakuSize}
            onChange={event => setDanmakuSize(Number(event.target.value))} />
          <b>{danmakuSize}px</b>
        </div>
      </div>

      <div className="field">
        <label>取流受限时的兜底</label>
        <div className="check-row">
          <input id="previewFallback" type="checkbox" checked={previewFallback}
            onChange={event => setPreviewFallback(event.target.checked)} />
          <label htmlFor="previewFallback">允许保存官网预告片（10 秒）</label>
        </div>
        <div className="hintline">
          红果官网公开的 360p 直链只有 10 秒预告片，不是整集。默认关闭：取流被服务端限流时直接报错，
          不会再把 10 秒短片当成整集存进剧库；开启后这类分集会标注「预告片」，且不参与合集合并。
        </div>
      </div>

      <div className="field">
        <label>播放器快捷键</label>
        <div className="row">
          <div className="inline-field">
            <span>打开评论</span>
            <input
              type="text"
              value={commentShortcut}
              maxLength={1}
              onChange={event => setCommentShortcut(event.target.value.slice(0, 1))}
              style={{ width: 56, textAlign: 'center' }}
            />
          </div>
        </div>
        <div className="hintline">默认 C。播放器里按这个键打开/收起评论面板（其它键：空格播放、←→ 快进退、F 全屏、D 弹幕、Esc 退出）。</div>
      </div>

      <div className="field">
        <label>取流诊断</label>
        <div className="row">
          <button className="btn" disabled={diagBusy} onClick={async () => {
            setDiagBusy(true);
            try { setDiag(await window.api.diag.stream()); } catch (err) { setDiag({ error: err.message }); } finally { setDiagBusy(false); }
          }}>{diagBusy ? '检测中…' : '检测取流'}</button>
        </div>
        {diag && (
          <div className="tool-line" style={{ marginTop: 8 }}>
            {diag.error && <span className="bad">{diag.error}</span>}
            {!diag.error && (
              <>
                <span className={diag.ok ? 'ok' : 'bad'}>
                  {diag.ok ? '取流正常，可以播放' : '上游未发货：服务端按 IP/批次控制，稍后再试'}
                </span>
                {diag.steps?.map(step => (
                  <span key={step.name} className={step.model ? 'ok' : 'bad'}>
                    {step.name}：HTTP {step.status} · {step.bytes} 字节 · {step.ms}ms{step.error ? ` · ${step.error}` : ''}
                  </span>
                ))}
              </>
            )}
          </div>
        )}
        <div className="hintline">0 字节 = 上游没发货（服务端问题）；有字节但没片源才是客户端解析问题。</div>
      </div>

      <div className="field">
        <label>工具状态</label>
        <div className="tool-line">
          <span className={tools?.ffmpeg?.ok ? 'ok' : 'bad'}>ffmpeg：{tools?.ffmpeg?.ok ? tools.ffmpeg.path : '未找到'}</span>
          <span className={tools?.ffprobe?.ok ? 'ok' : 'bad'}>ffprobe：{tools?.ffprobe?.ok ? tools.ffprobe.path : '未找到'}</span>
        </div>
        <div className="hintline">同规格分集合并直接复制码流，不需要转码；只有旧缓存规格不一致时才会重编码。</div>
      </div>

      <button className="btn primary" onClick={save}>保存设置</button>
    </div>
  );
}
