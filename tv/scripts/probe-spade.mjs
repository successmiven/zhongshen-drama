// 抓取真实取流响应，提取 spade_a 样本供 Kotlin 移植自检。
// 用法：node tv/scripts/probe-spade.mjs
import { buildPlaybackV5 } from '../../src/main/core/sign-v5.js';
import { registerDevice } from '../../src/main/core/device.js';
import fs from 'node:fs';

const identity = await registerDevice();
console.log('identity', identity.device_id, identity.iid);

// 用一个数字 vid：走推荐流接口（landpage）拿最新剧集的数字分集 id
import { fetchFeed } from '../../src/main/feed.js';
let vid = '';
let seriesId = '';
try {
  const feed = await fetchFeed({ genre: 'short_play', offset: 0 }, identity);
  for (const item of feed.items) {
    if (item.vid && /^\d{6,30}$/.test(item.vid)) { vid = item.vid; seriesId = item.seriesId; break; }
  }
} catch (e) { console.error('feed 失败', e.message); }
if (!vid) { console.error('本地历史里没有数字 vid'); process.exit(1); }
console.log('vid', vid, 'series', seriesId);

const request = buildPlaybackV5([vid], identity);
console.log('url head', request.url.slice(0, 80));
const response = await fetch(request.url, { method: 'POST', headers: request.headers, body: request.body });
const text = await response.text();
console.log('HTTP', response.status, 'bytes', text.length);
if (!text.trim()) { console.error('空响应'); process.exit(1); }
const payload = JSON.parse(text);
const entry = payload?.data?.[vid] || payload?.data?.['1004']?.[vid];
const model = entry?.video_model;
if (!model) { console.error('无 video_model', JSON.stringify(payload).slice(0, 300)); process.exit(1); }
const list = Array.isArray(model.video_list) ? model.video_list : Object.values(model.video_list || {});
for (const item of list) {
  const spade = item?.spade_a || item?.encrypt_info?.spade_a || '';
  if (spade) {
    fs.writeFileSync(new URL('./spade-sample.json', import.meta.url), JSON.stringify({ spade_a: spade }, null, 1));
    console.log('spade_a len', spade.length, 'saved');
    break;
  }
}