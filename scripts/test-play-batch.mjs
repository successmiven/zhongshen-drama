// 播放链路回归：连续「播放」12 集未缓存的剧集（模拟用户一集集往下看），
// 验证批量取流把接口请求压下来，且中途不会因为身份配额而断掉。
// 用法：node scripts/test-play-batch.mjs
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { Service } from '../src/main/service.js';

const STORE = path.join(process.env.APPDATA, '众神短剧OB', 'data', 'data.json');
const data = JSON.parse(fs.readFileSync(STORE, 'utf8'));
const seriesId = process.env.SERIES_ID || '7689759731010767896';
const tasks = data.tasks.filter(task => task.seriesId === seriesId);
const episodes = tasks
  .filter(task => task.status !== 'done')
  .sort((a, b) => a.index - b.index)
  .slice(0, Number(process.env.COUNT || 12))
  .map(task => ({ index: task.index, vid: task.vid }));
if (episodes.length < 3) {
  console.log('SKIP  这个剧没有足够的未缓存集');
  process.exit(0);
}

const out = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-play-'));
const store = {
  settings: { downloadDir: out, threads: 4, concurrency: 2, quality: 'auto' },
  tasks: [], data: { identity: data.identity }, save() {},
};
const service = new Service(store, { defaultDownloadDir: out, emit: () => {} });
const series = { seriesId, title: tasks[0].title, cover: '', total: tasks[0].total };

// 统计「取流」请求数：批量是否真的生效
const originalFetch = globalThis.fetch;
let apiCalls = 0;
globalThis.fetch = (input, init) => {
  const url = typeof input === 'string' ? input : input?.url || '';
  if (url.includes('multi_video_model')) apiCalls += 1;
  return originalFetch(input, init);
};

let failures = 0;
const started = Date.now();
let requestsAfterFirst = 0;

for (let i = 0; i < episodes.length; i++) {
  const episode = episodes[i];
  const neighbours = episodes.slice(i + 1, i + 10).map(item => item.vid);
  const before = apiCalls;
  try {
    const result = await service.prepareEpisode({ series, episode, quality: 'auto', neighbours }, () => {});
    const ok = result && result.duration > 20;
    console.log(`ep${episode.index}: ${ok ? 'OK' : 'SUSPECT'} ${result?.quality} ${result?.duration?.toFixed(1)}s （本次取流请求 ${apiCalls - before}）`);
    if (!ok) failures += 1;
  } catch (error) {
    console.log(`ep${episode.index}: FAIL ${error.message}`);
    failures += 1;
  }
  if (i === 0) requestsAfterFirst = apiCalls;
}

const elapsed = ((Date.now() - started) / 1000).toFixed(1);
console.log(`\n共 ${episodes.length} 集，用时 ${elapsed}s，取流请求 ${apiCalls} 次（首集后剩余 ${apiCalls - requestsAfterFirst} 次）`);
const pass = failures === 0;
console.log(pass ? 'PASS 连续播放全部成功' : `FAIL ${failures} 集失败`);
if (apiCalls > Math.ceil(episodes.length / 5) + 2) console.log(`WARN 取流请求偏多（${apiCalls}），批量可能没生效`);

fs.rmSync(out, { recursive: true, force: true });
process.exit(pass ? 0 : 1);
