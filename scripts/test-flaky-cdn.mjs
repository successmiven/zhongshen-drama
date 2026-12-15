// 抗抖动回归（离线）：本地服务对同一 URL 的前 3 次请求回 404，第 4 次才正常。
// 上游 volc-dcdn 就是这个行为（实测同一 URL 十次里五次 404），这里把它固定下来。
// 用法：node scripts/test-flaky-cdn.mjs
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { Service } from '../src/main/service.js';
import { startMediaServer } from './lib/test-media-server.mjs';

const PAYLOAD = Buffer.alloc(700 * 1024, 0x5a);
const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-cdn-'));
const store = {
  settings: { downloadDir: tmpRoot, threads: 4, concurrency: 2, quality: 'auto' },
  tasks: [], data: {}, save() {},
};
const service = new Service(store, { defaultDownloadDir: tmpRoot, emit: () => {} });

let failures = 0;
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ` — ${detail}` : ''}`);
  if (!ok) failures += 1;
};

// 1) 同一条地址前 3 次 404：探测重试要能扛过去
{
  const server = await startMediaServer({ payload: PAYLOAD, faults: { '/media.mp4': 3 } });
  const part = path.join(tmpRoot, 'flaky.part');
  try {
    await service.downloadSource({ url: server.url, urls: [server.url], host: '127.0.0.1' }, part, { onProgress: () => {} });
    const size = fs.statSync(part).size;
    check('前 3 次 404 后仍能下完', size === PAYLOAD.length, `${size}/${PAYLOAD.length}`);
  } catch (error) {
    check('前 3 次 404 后仍能下完', false, error.message);
  }
  await server.close();
}

// 2) 首选地址彻底不可用：应自动换到备用地址
{
  const server = await startMediaServer({ payload: PAYLOAD });
  const part = path.join(tmpRoot, 'fallback.part');
  try {
    await service.downloadSource({
      url: server.dead,
      urls: [server.dead, server.url],
      host: '127.0.0.1',
    }, part, { onProgress: () => {} });
    check('主地址 404 时换备用地址', fs.statSync(part).size === PAYLOAD.length);
  } catch (error) {
    check('主地址 404 时换备用地址', false, error.message);
  }
  await server.close();
}

// 3) 全部地址 404：错误信息要带主机与状态码
{
  const server = await startMediaServer({ payload: PAYLOAD });
  try {
    await service.downloadSource({ url: server.dead, urls: [server.dead], host: '127.0.0.1' },
      path.join(tmpRoot, 'dead.part'), { onProgress: () => {} });
    check('全死地址会报错', false, '竟然成功了');
  } catch (error) {
    const ok = /HTTP 404/.test(error.message) && /127\.0\.0\.1/.test(error.message);
    check('全死地址会报错且带主机+状态', ok, error.message);
  }
  await server.close();
}

fs.rmSync(tmpRoot, { recursive: true, force: true });
console.log(failures ? `\n${failures} 项失败` : '\n全部通过');
process.exit(failures ? 1 : 0);
