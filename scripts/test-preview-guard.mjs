// 「10 秒预告片不许进正式缓存」的离线回归：本地起一个 10 秒 mp4，走完整下载→时长校验链路。
// 用法：node scripts/test-preview-guard.mjs
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { Service } from '../src/main/service.js';
import { startMediaServer } from './lib/test-media-server.mjs';

const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-guard-'));
const sampleFile = path.join(tmpRoot, 'sample-10s.mp4');
const made = spawnSync('ffmpeg', [
  '-y', '-hide_banner', '-loglevel', 'error',
  '-f', 'lavfi', '-i', 'testsrc=size=640x360:rate=24:duration=10',
  '-f', 'lavfi', '-i', 'sine=frequency=440:duration=10',
  '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-shortest',
  sampleFile,
], { windowsHide: true });
if (made.status !== 0) {
  console.log('SKIP  本机没有可用的 ffmpeg，跳过');
  process.exit(0);
}

const store = {
  settings: { downloadDir: tmpRoot, threads: 4, concurrency: 2, quality: 'auto', previewFallback: false },
  tasks: [], data: {}, save() {},
};
const service = new Service(store, { defaultDownloadDir: tmpRoot, emit: () => {} });
const series = { seriesId: '7691333725090483262', title: 'guard-test', total: 10 };
const episode = { index: 6, vid: '7691432601294212120' };

const server = await startMediaServer({ payload: fs.readFileSync(sampleFile) });
const variant = {
  vid: episode.vid,
  url: server.url,
  urls: [server.url],
  host: '127.0.0.1',
  codec: 'h264',
  quality: '360p',
  width: 360,
  height: 640,
  bitrate: 0,
  contentKey: null,
  encrypted: false,
  shortUrl: '',
  fallback: true,
};

let failures = 0;
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ` — ${detail}` : ''}`);
  if (!ok) failures += 1;
};

// 1) 10 秒片源冒充正片：必须被拒，且不留正式文件
service.resolveForSeries = async () => ({ ...variant });
try {
  const result = await service.downloadEpisode({ series, episode }, () => {});
  check('10 秒片源被拒绝', false, `竟然成功：${result.duration}s`);
} catch (error) {
  check('10 秒片源被拒绝', /只有 10\.\d 秒|预告片/.test(error.message), error.message);
}
const dir = path.join(tmpRoot, `guard-test_${series.seriesId}`);
const leftovers = fs.existsSync(dir) ? fs.readdirSync(dir) : [];
check('没有留下 .mp4 / .part', !leftovers.some(name => /\.(mp4|part)$/i.test(name)), leftovers.join(',') || '空目录');

// 2) 显式允许预告片：保存并打标记、时长与源一致
store.settings.previewFallback = true;
service.resolveForSeries = async () => ({ ...variant, preview: true, previewSeconds: 10 });
try {
  const result = await service.downloadEpisode({ series, episode }, () => {});
  const meta = JSON.parse(fs.readFileSync(path.join(dir, '0006.json'), 'utf8'));
  check('允许时按预告片保存', meta.preview === true && result.duration > 9 && result.duration < 11,
    `duration=${result.duration.toFixed(2)} preview=${meta.preview}`);
} catch (error) {
  check('允许时按预告片保存', false, error.message);
}

// 3) 体检能把这类文件挑出来
const audit = await service.auditLibrary();
const hit = audit.broken.find(item => item.seriesId === series.seriesId && item.index === 6);
check('体检标记出预告片', hit?.reason === 'preview', JSON.stringify(hit));

// 4) 清理接口按目录+集号删除
const removed = await service.removeEpisodes([{ dir: `guard-test_${series.seriesId}`, index: 6 }]);
const after = fs.existsSync(dir) ? fs.readdirSync(dir) : [];
check('清理后视频与元数据消失',
  removed === 1 && !after.includes('0006.mp4') && !after.includes('0006.json'),
  after.join(',') || '空');

await server.close();
fs.rmSync(tmpRoot, { recursive: true, force: true });
console.log(failures ? `\n${failures} 项失败` : '\n全部通过');
process.exit(failures ? 1 : 0);
