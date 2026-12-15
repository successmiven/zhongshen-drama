// 队列冒烟：通过真实 IPC 给一部剧排 5 集下载，观察批量取流 + 下载是否全部完成。
// 用法：先 electron --remote-debugging-port=9223 . ，再 node scripts/ui-queue.mjs
const PORT = process.env.CDP_PORT || 9223;
const SERIES = process.env.SERIES_ID || '7691333725090483262';
const FROM = Number(process.env.FROM || 16);
const COUNT = Number(process.env.COUNT || 5);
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

const added = await evaluate(`(async () => {
  const detail = await window.api.detail(${JSON.stringify(SERIES)});
  const episodes = detail.episodes.filter(e => e.index >= ${FROM} && e.index < ${FROM + COUNT});
  const tasks = await window.api.downloads.enqueue(detail, episodes);
  return { title: detail.title, added: tasks.length, total: detail.total };
})()`);
console.log('入队：', JSON.stringify(added));

const started = Date.now();
let tasks = [];
while (Date.now() - started < 300000) {
  await sleep(2000);
  tasks = await evaluate(`window.api.downloads.tasks()`);
  const mine = tasks.filter(task => task.seriesId === SERIES && task.index >= FROM && task.index < FROM + COUNT);
  const done = mine.filter(task => task.status === 'done').length;
  const failed = mine.filter(task => task.status === 'error');
  console.log(`  ${((Date.now() - started) / 1000).toFixed(0)}s: done=${done} error=${failed.length}`);
  if (done + failed.length >= Math.min(COUNT, mine.length)) break;
}

for (const task of tasks.filter(task => task.index >= FROM && task.index < FROM + COUNT)) {
  console.log(`ep${task.index}: ${task.status} ${task.quality || ''} ${task.totalBytes ? Math.round(task.totalBytes / 1024) + 'KB' : ''} ${task.error || ''}`);
}
const ok = tasks.filter(task => task.index >= FROM && task.index < FROM + COUNT && task.status === 'done').length;
console.log(ok >= Math.min(COUNT, 5) ? `PASS ${ok} 集入队下载完成` : `PARTIAL ${ok} 集完成`);
ws.close();
