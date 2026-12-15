// 播放冒烟：走真实 IPC 链路打开一集未缓存的剧集，等它下载+解密+起播，读 video.duration。
// 用法：先 electron --remote-debugging-port=9223 . ，再 node scripts/ui-play.mjs [集号]
const PORT = process.env.CDP_PORT || 9223;
const episodeIndex = Number(process.argv[2] || 11);
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

const list = await (await fetch(`http://127.0.0.1:${PORT}/json/list`)).json();
const page = list.find(item => item.type === 'page');
if (!page) throw new Error('没有找到页面目标');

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
const shot = async name => {
  const result = await send('Page.captureScreenshot', { format: 'png' });
  const { writeFile } = await import('node:fs/promises');
  await writeFile(name, Buffer.from(result.data, 'base64'));
  console.log('saved', name);
};

await send('Page.enable');
await send('Runtime.enable');

console.log('打开观看记录：', await evaluate(`(() => {
  const target = [...document.querySelectorAll('.nav-item')].find(el => el.textContent.includes('观看记录'));
  if (!target) return 'no-nav';
  target.click();
  return 'ok';
})()`));
await sleep(800);
console.log('进入详情：', await evaluate(`(() => {
  const row = [...document.querySelectorAll('.list-item')].find(el => el.textContent.includes('我合成了全世界第2季'));
  if (!row) return 'no-row';
  row.click();
  return 'ok';
})()`));
await sleep(2500);
console.log(`点击第 ${episodeIndex} 集：`, await evaluate(`(() => {
  const target = [...document.querySelectorAll('.episode-grid .ep')].find(el => el.textContent.trim().startsWith('${episodeIndex}'));
  if (!target) return 'no-episode';
  target.click();
  return 'ok';
})()`));

let info = null;
for (let i = 0; i < 60; i++) {
  await sleep(1000);
  info = await evaluate(`(() => {
    const video = document.querySelector('.player-stage video');
    const error = document.querySelector('.player-overlay .error');
    const phase = document.querySelector('.preparing .phase');
    return {
      hasVideo: !!video,
      duration: video ? Number(video.duration) || 0 : 0,
      src: video ? video.currentSrc || video.src : '',
      error: error ? error.textContent.trim() : '',
      phase: phase ? phase.textContent.trim() : '',
    };
  })()`);
  if (info.error) break;
  if (info.duration > 20) break;
}
console.log('播放状态：', JSON.stringify(info, null, 2));
await shot('docs/0.2.8/ui-play.png');
console.log(info.duration > 20 ? `PASS 起播成功，时长 ${info.duration.toFixed(2)}s` : `FAIL ${JSON.stringify(info)}`);
ws.close();
