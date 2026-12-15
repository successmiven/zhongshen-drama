// 其他源（黄果）冒烟：密码设置 → 列表 → 详情 → 缓存播放 → 确认不写观看记录。
// 用法：先 electron --remote-debugging-port=9223 . ，再 node scripts/ui-other.mjs
const PORT = process.env.CDP_PORT || 9223;
const PASSWORD = process.env.OTHER_PASSWORD || '1234';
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

let failures = 0;
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ` — ${detail}` : ''}`);
  if (!ok) failures += 1;
};

const historyBefore = await evaluate(`window.api.history.list().then(list => list.length)`);

// 1. 点入口 → 密码弹窗
await evaluate(`(() => {
  const nav = [...document.querySelectorAll('.nav-item')].find(el => el.textContent.includes('发现短剧'));
  nav?.click();
  return true;
})()`);
await sleep(600);
const entryOk = await evaluate(`(() => {
  const entry = document.querySelector('.other-entry');
  if (!entry) return 'no-entry';
  entry.click();
  return 'ok';
})()`);
check('发现页有其他源入口', entryOk === 'ok', entryOk);
await sleep(500);

const gate = await evaluate(`(() => {
  const form = document.querySelector('.modal.gate');
  if (!form) return { found: false };
  const title = form.querySelector('.modal-title')?.textContent || '';
  return { found: true, title, inputs: form.querySelectorAll('input[type=password]').length };
})()`);
check('弹出密码门禁', gate.found, JSON.stringify(gate));

// 2. 设置密码（首次）或输入密码（已配置）
const configured = gate.inputs === 1;
await evaluate(`(() => {
  const form = document.querySelector('.modal.gate');
  const inputs = [...form.querySelectorAll('input[type=password]')];
  const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
  inputs.forEach(input => {
    setter.call(input, ${JSON.stringify(PASSWORD)});
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
  return inputs.length;
})()`);
await sleep(200);
await evaluate(`(() => {
  const form = document.querySelector('.modal.gate');
  form.querySelector('button[type=submit]')?.click();
  return true;
})()`);
await sleep(1200);

const afterGate = await evaluate(`(() => ({
  page: Boolean(document.querySelector('.other-page')),
  cards: document.querySelectorAll('.other-page .card').length,
  chips: [...document.querySelectorAll('.other-page .chip')].map(el => el.textContent.trim()),
  error: document.querySelector('.other-page .error')?.textContent || '',
}))()`);
check(`${configured ? '已配置，输入密码' : '首次设置密码'}后进入其他源`, afterGate.page, JSON.stringify({ cards: afterGate.cards, error: afterGate.error }));
check('分类标签加载', afterGate.chips.length >= 5, afterGate.chips.join('/'));

// 3. 打开第一张卡片 → 详情
await evaluate(`(() => { document.querySelector('.other-page .card')?.click(); return true; })()`);
await sleep(2500);
const detail = await evaluate(`(() => ({
  has: Boolean(document.querySelector('.other-detail')),
  title: document.querySelector('.other-detail-info h2')?.textContent || '',
  episodes: document.querySelectorAll('.other-ep').length,
  error: document.querySelector('.other-page .error')?.textContent || '',
}))()`);
check('详情与选集加载', detail.has && detail.episodes > 0, `${detail.title} 选集=${detail.episodes} ${detail.error}`);

// 4. 播放第一集（需要缓存，耐心等）
await evaluate(`(() => { document.querySelector('.other-ep')?.click(); return true; })()`);
let player = null;
for (let i = 0; i < 240; i++) {
  await sleep(1000);
  player = await evaluate(`(() => {
    const overlay = document.querySelector('.other-player');
    const video = document.querySelector('.other-player-video');
    const error = document.querySelector('.other-page .error')?.textContent || '';
    const mask = document.querySelector('.other-progress');
    return {
      open: Boolean(overlay),
      duration: video ? Number(video.duration) || 0 : 0,
      playing: video ? !video.paused : false,
      error,
      progress: mask ? mask.textContent.replace(/\\s+/g, ' ').trim() : '',
    };
  })()`);
  if (player.error) break;
  if (player.open && player.duration > 1) break;
  if (i % 15 === 0) console.log(`  …等待缓存 ${i}s ${player.progress}`);
}
check('黄果源起播', player?.open && player.duration > 1, JSON.stringify(player));
check('播放中', Boolean(player?.playing), `playing=${player?.playing}`);

// 5. 观看记录不应增加
const historyAfter = await evaluate(`window.api.history.list().then(list => list.length)`);
check('播放不写入观看记录', historyAfter === historyBefore, `${historyBefore} -> ${historyAfter}`);

const stored = await evaluate(`window.api.other.state()`);
check('密码已保存', Boolean(stored?.configured), JSON.stringify(stored));

console.log(failures ? `\n${failures} 项失败` : '\n全部通过');
ws.close();
process.exit(failures ? 1 : 0);
