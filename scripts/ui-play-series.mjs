// 应用内连续播放：从观看记录进入某部剧，连点「下一集」，验证中途不断流。
// 用法：node scripts/ui-play-series.mjs <剧名关键字> <起始集> <连播集数>
const PORT = process.env.CDP_PORT || 9223;
const KEYWORD = process.argv[2] || '末世选择';
const START = Number(process.argv[3] || 82);
const COUNT = Number(process.argv[4] || 4);
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

const list = await (await fetch(`http://127.0.0.1:${PORT}/json/list`)).json();
const page = list.find(item => item.type === 'page');
const ws = new WebSocket(page.webSocketDebuggerUrl);
let id = 0;
const pending = new Map();
ws.addEventListener('message', event => {
  const message = JSON.parse(event.data);
  const entry = pending.get(message.id);
  if (!entry) return;
  pending.delete(message.id);
  if (message.error) entry.reject(new Error(message.error.message));
  else entry.resolve(message.result);
});
await new Promise((resolve, reject) => {
  ws.addEventListener('open', resolve, { once: true });
  ws.addEventListener('error', reject, { once: true });
});
const send = (method, params = {}) => {
  const current = ++id;
  ws.send(JSON.stringify({ id: current, method, params }));
  return new Promise((resolve, reject) => pending.set(current, { resolve, reject }));
};
const evaluate = async expression => {
  const result = await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
  if (result.exceptionDetails) throw new Error(result.exceptionDetails.text || 'eval failed');
  return result.result?.value;
};
await send('Runtime.enable');

console.log('观看记录：', await evaluate(`(() => {
  const nav = [...document.querySelectorAll('.nav-item')].find(el => el.textContent.includes('观看记录'));
  nav?.click();
  return nav ? 'ok' : 'no-nav';
})()`));
await sleep(900);
console.log('打开剧集：', await evaluate(`(() => {
  const row = [...document.querySelectorAll('.list-item')].find(el => el.textContent.includes(${JSON.stringify(KEYWORD)}));
  if (!row) return 'no-row';
  row.click();
  return 'ok';
})()`));
await sleep(2500);
console.log(`播放第 ${START} 集：`, await evaluate(`(() => {
  const ep = [...document.querySelectorAll('.episode-grid .ep')].find(el => Number(el.textContent.trim()) === ${START});
  if (!ep) return 'no-ep';
  ep.click();
  return 'ok';
})()`));

async function state() {
  return evaluate(`(() => {
    const video = document.querySelector('.player-stage video');
    const error = document.querySelector('.player-overlay .error');
    const title = document.querySelector('.player-title, .player-head');
    return {
      duration: video ? Number(video.duration) || 0 : 0,
      error: error ? error.textContent.trim().replace(/\\s+/g, ' ') : '',
      head: title ? title.textContent.trim().replace(/\\s+/g, ' ') : '',
    };
  })()`);
}

async function waitReady(label) {
  for (let i = 0; i < 45; i++) {
    await sleep(1000);
    const now = await state();
    if (now.error) return { ...now, ok: false, label };
    if (now.duration > 20) return { ...now, ok: true, label };
  }
  return { ...(await state()), ok: false, label };
}

let failures = 0;
for (let i = 0; i < COUNT; i++) {
  const label = i === 0 ? `ep${START}` : `ep${START + i}`;
  if (i > 0) {
    const clicked = await evaluate(`(() => {
      const btn = [...document.querySelectorAll('.btn.small')].find(el => el.textContent.includes('下一集'));
      if (!btn) return 'no-btn';
      btn.click();
      return 'ok';
    })()`);
    if (clicked !== 'ok') console.log('  下一集按钮：', clicked);
  }
  const info = await waitReady(label);
  console.log(`${label}: ${info.ok ? 'OK' : 'FAIL'} ${info.duration ? info.duration.toFixed(1) + 's' : ''} ${info.error || ''}`);
  if (!info.ok) failures += 1;
}

console.log(failures ? `\n${failures} 集失败` : `\nPASS 连续播放 ${COUNT} 集无中断`);
ws.close();
process.exit(failures ? 1 : 0);
