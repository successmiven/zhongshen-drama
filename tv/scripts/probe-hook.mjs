// Hook 网页的 fetch/XHR，捕获播放期间所有请求（含 body）。
// 用法：node tv/scripts/probe-hook.mjs <seriesId>
import fs from 'node:fs';

const DEBUG_PORT = 9223;
const seriesId = process.argv[2] || '';

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

async function main() {
  const res = await fetch(`http://127.0.0.1:${DEBUG_PORT}/json`);
  const targets = await res.json();
  const page = targets.find(t => t.type === 'page');
  const ws = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject; });

  let msgId = 0;
  const pending = new Map();
  const send = (method, params) => new Promise((resolve, reject) => {
    const id = ++msgId;
    pending.set(id, { resolve, reject });
    ws.send(JSON.stringify({ id, method, params: params || {} }));
  });
  ws.onmessage = event => {
    const msg = JSON.parse(event.data);
    if (msg.id && pending.has(msg.id)) {
      const { resolve, reject } = pending.get(msg.id);
      pending.delete(msg.id);
      msg.error ? reject(new Error(msg.error.message)) : resolve(msg.result);
    }
  };

  await send('Network.enable');
  await send('Page.enable');
  await send('Runtime.enable');

  // 注入登录 Cookie
  const data = JSON.parse(fs.readFileSync(`${process.env.APPDATA}/众神短剧OB/data/data.json`, 'utf8'));
  const cookie = data.account?.cookie || '';
  for (const pair of cookie.split(';').map(s => s.trim()).filter(Boolean)) {
    const at = pair.indexOf('=');
    if (at <= 0) continue;
    await send('Network.setCookie', { name: pair.slice(0, at), value: pair.slice(at + 1), domain: '.hongguoduanju.com', path: '/', secure: true }).catch(() => {});
  }

  // Hook fetch/XHR：把请求记录到 window.__captured
  await send('Page.addScriptToEvaluateOnNewDocument', {
    source: `
      window.__captured = [];
      const origFetch = window.fetch;
      window.fetch = function(input, init) {
        try {
          const url = typeof input === 'string' ? input : input.url;
          const method = (init && init.method) || (typeof input === 'object' && input.method) || 'GET';
          let body = init && init.body;
          if (body && typeof body !== 'string') body = '[non-string body]';
          window.__captured.push({ kind: 'fetch', method, url: String(url).slice(0, 300), body: body ? String(body).slice(0, 500) : '' });
        } catch {}
        return origFetch.apply(this, arguments);
      };
      const origOpen = XMLHttpRequest.prototype.open;
      const origSend = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.open = function(method, url) {
        this.__hookMethod = method; this.__hookUrl = url;
        return origOpen.apply(this, arguments);
      };
      XMLHttpRequest.prototype.send = function(body) {
        try {
          window.__captured.push({ kind: 'xhr', method: this.__hookMethod, url: String(this.__hookUrl).slice(0, 300), body: body ? String(body).slice(0, 500) : '' });
        } catch {}
        return origSend.apply(this, arguments);
      };
    `,
  });

  await send('Page.navigate', { url: `https://hongguoduanju.com/player/${seriesId}` });
  await sleep(10000);

  // 点击播放
  await send('Runtime.evaluate', {
    expression: `(() => {
      const buttons = [...document.querySelectorAll('button, [role="button"], [class*="play"]')];
      for (const el of buttons) {
        const text = (el.textContent || '').trim();
        if (/播放|继续|立即/.test(text) && text.length < 30) { el.click(); return 'clicked: ' + text; }
      }
      const video = document.querySelector('video');
      if (video) { video.play().catch(() => {}); return 'video.play()'; }
      return 'nothing';
    })()`,
    returnByValue: true,
  }).then(r => console.log('点击:', r?.result?.value));

  await sleep(25000);

  const captured = await send('Runtime.evaluate', { expression: 'JSON.stringify(window.__captured || [])', returnByValue: true });
  const list = JSON.parse(captured?.result?.value || '[]');
  console.log('\n=== Hook 捕获（共', list.length, '条）===');
  for (const item of list) {
    if (!/api|passport|history|progress|report|record/i.test(item.url)) continue;
    if (/\.(js|css|png|webp|ico|svg)/.test(item.url.split('?')[0])) continue;
    console.log(item.kind, item.method, item.url);
    if (item.body) console.log('   body:', item.body);
  }
  ws.close();
}

main().catch(error => { console.error(error); process.exit(1); });