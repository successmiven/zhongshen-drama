// 合并回归：确认合集拼接仍然无损、时长正确，且预告片分集不会混进合集。
// 用法：node scripts/test-merge.mjs
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { Service } from '../src/main/service.js';

const tmpRoot = path.join(os.tmpdir(), `hg-merge-${Date.now()}`);
const settings = { downloadDir: tmpRoot, threads: 4, concurrency: 2, quality: 'auto', ffmpegPath: '' };
const store = { settings, tasks: [], data: {}, save() {} };
const service = new Service(store, { defaultDownloadDir: tmpRoot, emit() {} });
const series = { seriesId: '999000111', title: 'merge-test', total: 4 };
const dir = path.join(tmpRoot, `${series.title}_${series.seriesId}`);
await fsp.mkdir(dir, { recursive: true });

function makeClip(file, seconds) {
  const result = spawnSync('ffmpeg', [
    '-y', '-hide_banner', '-loglevel', 'error',
    '-f', 'lavfi', '-i', `testsrc=size=640x360:rate=25:duration=${seconds}`,
    '-f', 'lavfi', '-i', `sine=frequency=440:duration=${seconds}`,
    '-c:v', 'libx264', '-preset', 'ultrafast', '-pix_fmt', 'yuv420p',
    '-c:a', 'aac', '-shortest', file,
  ], { windowsHide: true });
  if (result.status !== 0) throw new Error(String(result.stderr));
}

let failures = 0;
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ` — ${detail}` : ''}`);
  if (!ok) failures += 1;
};

for (const index of [1, 2, 3]) {
  const file = path.join(dir, `${String(index).padStart(4, '0')}.mp4`);
  makeClip(file, 2);
  await fsp.writeFile(path.join(dir, `${String(index).padStart(4, '0')}.json`), JSON.stringify({
    vid: `v${index}`, index, quality: '360p', codec: 'h264', width: 640, height: 360,
    encrypted: false, duration: 2, sig: 'h264|640x360|360p',
  }));
}

const merged = await service.merge(series, { onProgress: () => {} });
check('三集合并成功', fs.existsSync(merged.path), merged.path);
check('时长≈6s', Math.abs((merged.duration || 0) - 6) < 0.6, String(merged.duration));
check('无损直拼', merged.lossless !== false, `lossless=${merged.lossless}`);

// 一集预告片：合并时应被跳过
const previewFile = path.join(dir, '0004.mp4');
makeClip(previewFile, 10);
await fsp.writeFile(path.join(dir, '0004.json'), JSON.stringify({
  vid: 'v4', index: 4, quality: '360p', codec: 'h264', width: 640, height: 360,
  encrypted: false, duration: 10, preview: true,
}));
const again = await service.merge(series, { onProgress: () => {} });
check('预告片被跳过', again.skippedPreviews === 1, `skipped=${again.skippedPreviews}`);
check('跳过后时长仍≈6s', Math.abs((again.duration || 0) - 6) < 0.6, String(again.duration));

await fsp.rm(tmpRoot, { recursive: true, force: true }).catch(() => {});
console.log(failures ? `\n${failures} 项失败` : '\n全部通过');
process.exit(failures ? 1 : 0);
