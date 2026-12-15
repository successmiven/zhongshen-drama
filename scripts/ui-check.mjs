// UI 冒烟：用 CDP 驱动已启动的 Electron 页面，点开「下载管理 → 体检已缓存」与「设置」并截图。
// 用法：先启动 electron --remote-debugging-port=9223 . ，再 node scripts/ui-check.mjs
import fs from 'node:fs/promises';

const PORT = process.env.CDP_PORT || 9223;
const outDir = process.env.SHOT_DIR || '.';

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

async function targets() {
  const response = await fetch(`http://127.0.0.1:${PORT}/json/list`);
  return response.json();
}

class Cdp {
  constructor(url) {
    this.ws = new WebSocket(url);
    this.id = 0;
    this.pending = new Map();
    this.ws.addEventListener('message', event => {
      const message = JSON.parse(event.data);
      const entry = this.pending.get(message.id);
      if (!entry) return;
      this.pending.delete(message.id);
      if (message.error) entry.reject(new Error(message.error.message));
      else entry.resolve(message.result);
    });
  }

  open() {
    return new Promise((resolve, reject) => {
      this.ws.addEventListener('open', resolve, { once: true });
      this.ws.addEventListener('error', reject, { once: true });
    });
  }

  send(method, params = {}) {
    const id = ++this.id;
    this.ws.send(JSON.stringify({ id, method, params }));
    return new Promise((resolve, reject) => this.pending.set(id, { resolve, reject }));
  }

  async eval(expression) {
    const result = await this.send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
    if (result.exceptionDetails) throw new Error(result.exceptionDetails.text || 'eval failed');
    return result.result?.value;
  }

  async shot(name) {
    const result = await this.send('Page.captureScreenshot', { format: 'png' });
    const file = `${outDir}/${name}.png`;
    await fs.writeFile(file, Buffer.from(result.data, 'base64'));
    console.log('saved', file);
  }
}

const list = await targets();
const page = list.find(item => item.type === 'page');
if (!page) throw new Error('没有找到页面目标');
const cdp = new Cdp(page.webSocketDebuggerUrl);
await cdp.open();
await cdp.send('Page.enable');
await cdp.send('Runtime.enable');

const clickNav = label => cdp.eval(`
  (() => {
    const target = [...document.querySelectorAll('.nav-item')].find(el => el.textContent.includes(${JSON.stringify(label)}));
    if (!target) return 'no-nav';
    target.click();
    return 'ok';
  })()
`);

console.log('切到下载管理：', await clickNav('下载管理'));
await sleep(800);
await cdp.shot('ui-downloads');

console.log('点击体检：', await cdp.eval(`
  (() => {
    const target = [...document.querySelectorAll('.chip')].find(el => el.textContent.includes('体检已缓存'));
    if (!target) return 'no-button';
    target.click();
    return 'ok';
  })()
`));
await sleep(4000);
const summary = await cdp.eval(`
  (() => {
    const head = document.querySelector('.audit-head');
    const rows = [...document.querySelectorAll('.audit-row')].map(row => row.textContent.replace(/\\s+/g, ' ').trim());
    return { head: head ? head.textContent.replace(/\\s+/g, ' ').trim() : '', count: rows.length, rows: rows.slice(0, 6) };
  })()
`);
console.log('体检结果：', JSON.stringify(summary, null, 2));
await cdp.shot('ui-audit');

console.log('切到设置：', await clickNav('设置'));
await sleep(800);
await cdp.shot('ui-settings');
const previewSection = await cdp.eval(`
  (() => {
    const field = [...document.querySelectorAll('.field')].find(el => el.textContent.includes('预告片兜底') || el.textContent.includes('取流受限时的兜底'));
    if (!field) return 'missing';
    const box = field.querySelector('input[type=checkbox]');
    return { text: field.textContent.replace(/\\s+/g, ' ').trim().slice(0, 160), checked: box ? box.checked : null };
  })()
`);
console.log('预告片兜底开关：', JSON.stringify(previewSection, null, 2));

// 详情页：确认 10 秒分集被标成琥珀色（short）
console.log('切到观看记录：', await clickNav('观看记录'));
await sleep(700);
console.log('打开详情：', await cdp.eval(`
  (() => {
    const rows = [...document.querySelectorAll('.list-item')];
    const row = rows.find(el => el.textContent.includes('我合成了全世界第2季'));
    if (!row) return 'no-row';
    row.click();
    return 'ok';
  })()
`));
await sleep(2500);
const episodes = await cdp.eval(`
  (() => {
    const list = [...document.querySelectorAll('.episode-grid .ep')];
    const short = list.filter(el => el.classList.contains('short'));
    return {
      total: list.length,
      short: short.map(el => ({ index: el.textContent.trim(), title: el.getAttribute('title') })),
    };
  })()
`);
console.log('详情页短集标记：', JSON.stringify(episodes, null, 2));
await cdp.shot('ui-detail');

cdp.ws.close();
