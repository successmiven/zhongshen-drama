// 其他源门禁二次进入：已设置密码后必须输入正确密码才能进，错误密码要拦住。
// 用法：先 electron --remote-debugging-port=9223 . ，再 node scripts/ui-other-lock.mjs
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

const typePassword = value => evaluate(`(() => {
  const form = document.querySelector('.modal.gate');
  const input = form.querySelector('input[type=password]');
  const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
  setter.call(input, ${JSON.stringify(value)});
  input.dispatchEvent(new Event('input', { bubbles: true }));
  return true;
})()`);

const submit = () => evaluate(`(() => {
  document.querySelector('.modal.gate button[type=submit]')?.click();
  return true;
})()`);

// 回到发现页
await evaluate(`(() => {
  if (document.querySelector('.other-player')) document.querySelector('.other-player .btn.small.ghost')?.click();
  return true;
})()`);
await sleep(400);
await evaluate(`(() => {
  const back = [...document.querySelectorAll('.other-head-actions .btn')].find(el => el.textContent.includes('返回红果'));
  back?.click();
  const nav = [...document.querySelectorAll('.nav-item')].find(el => el.textContent.includes('发现短剧'));
  nav?.click();
  return true;
})()`);
await sleep(800);

// 打开入口：这次应该是「输入其他源密码」，只有一个输入框
await evaluate(`(() => { document.querySelector('.other-entry')?.click(); return true; })()`);
await sleep(600);
const gate = await evaluate(`(() => {
  const form = document.querySelector('.modal.gate');
  if (!form) return { found: false };
  return { found: true, title: form.querySelector('.modal-title')?.textContent || '', inputs: form.querySelectorAll('input[type=password]').length };
})()`);
check('已配置时要求输入密码', gate.found && gate.inputs === 1, JSON.stringify(gate));

// 错误密码
await typePassword('wrong-pass');
await submit();
await sleep(800);
const wrong = await evaluate(`(() => ({
  error: document.querySelector('.modal.gate .error')?.textContent || '',
  stillGate: Boolean(document.querySelector('.modal.gate')),
  page: Boolean(document.querySelector('.other-page')),
}))()`);
check('错误密码被拒绝', wrong.stillGate && !wrong.page && /密码不正确/.test(wrong.error), JSON.stringify(wrong));

// 正确密码
await typePassword(PASSWORD);
await submit();
await sleep(1500);
const ok = await evaluate(`(() => ({
  page: Boolean(document.querySelector('.other-page')),
  cards: document.querySelectorAll('.other-page .card').length,
}))()`);
check('正确密码进入', ok.page, JSON.stringify(ok));

console.log(failures ? `\n${failures} 项失败` : '\n全部通过');
ws.close();
process.exit(failures ? 1 : 0);
