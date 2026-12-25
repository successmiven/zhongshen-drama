// 用无头 Chrome 实测红果网页播放页的「进度上报」请求形态。
// 用法：node tv/scripts/probe-report.mjs <seriesId> [vid]
import fs from 'node:fs';

const DEBUG_PORT = 9223;
const seriesId = process.argv[2] || '';
const vid = process.argv[3] || '';

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

async function listTargets() {
  const res = await fetch(`http://127.0.0.1:${DEBUG_PORT}/json`);
  return res.json();
}

function connect(wsUrl) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl);
    ws.onopen = () => resolve(ws);
    ws.onerror = reject;
  });
}

let msgId = 0;
const pending = new Map();
const requests = [];

function send(ws, method, params = {}, sessionId) {
  return new Promise((resolve, reject) => {
    const id = ++msgId;
    pending.set(id, { resolve, reject });
    ws.send(JSON.stringify({ id, method, params, ...(sessionId ? { sessionId } : {}) }));
  });
}

function attachEvents(ws) {
  ws.onmessage = event => {
    const msg = JSON.parse(event.data);
    if (msg.id && pending.has(msg.id)) {
      const { resolve, reject } = pending.get(msg.id);
      pending.delete(msg.id);
      msg.error ? reject(new Error(msg.error.message)) : resolve(msg.result);
      return;
    }
    if (msg.method === 'Network.requestWillBeSent') {
      const { request } = msg.params;
      requests.push({ method: request.method, url: request.url, postData: request.postData || '' });
    }
  };
}

async function evalJs(ws, expression) {
  const result = await send(ws, 'Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
  return result?.result?.value;
}

async function main() {
  const targets = await listTargets();
  const page = targets.find(t => t.type === 'page') || targets[0];
  const ws = await connect(page.webSocketDebuggerUrl);
  attachEvents(ws);
  await send(ws, 'Network.enable');
  await send(ws, 'Page.enable');
  await send(ws, 'Runtime.enable');

  const data = JSON.parse(fs.readFileSync(`${process.env.APPDATA}/众神短剧OB/data/data.json`, 'utf8'));
  const cookie = data.account?.cookie || '';
  for (const pair of cookie.split(';').map(s => s.trim()).filter(Boolean)) {
    const at = pair.indexOf('=');
    if (at <= 0) continue;
    await send(ws, 'Network.setCookie', {
      name: pair.slice(0, at), value: pair.slice(at + 1),
      domain: '.hongguoduanju.com', path: '/', secure: true,
    }).catch(() => {});
  }

  const url = `https://hongguoduanju.com/player/${seriesId}${vid ? `/${vid}` : ''}`;
  console.log('打开', url);
  await send(ws, 'Page.navigate', { url });
  await sleep(9000);

  // 尝试点击播放按钮（不同站点结构，挨个试）
  const clickResult = await evalJs(ws, `(() => {
    const candidates = document.querySelectorAll('button, [class*="play"], [class*="Play"], video');
    for (const el of candidates) {
      const text = (el.textContent || '').trim();
      if (el.tagName === 'VIDEO') { el.click(); return 'video clicked'; }
      if (/播放|立即播放|开始播放|继续播放/.test(text)) { el.click(); return 'button clicked: ' + text.slice(0, 20); }
    }
    const video = document.querySelector('video');
    if (video) { video.play().catch(() => {}); return 'video.play()'; }
    return 'nothing found';
  })()`);
  console.log('点击结果:', clickResult);

  // 等播放稳定 + 可能的上报窗口
  await sleep(15000);

  console.log('\n=== API 请求 ===');
  for (const item of requests) {
    if (!/hongguoduanju\.com\/api\/|passport|\/history|progress|report/i.test(item.url)) continue;
    console.log(item.method, item.url.slice(0, 200));
    if (item.postData) console.log('  body:', item.postData.slice(0, 500));
  }

  const shot = await send(ws, 'Page.captureScreenshot', { format: 'png' });
  fs.writeFileSync('C:/Users/Administrator/AppData/Local/Temp/hg-probe/report-page.png', Buffer.from(shot.data, 'base64'));
  console.log('\nscreenshot saved');
  ws.close();
}

main().catch(error => { console.error(error); process.exit(1); });