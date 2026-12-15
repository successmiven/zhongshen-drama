// 队列自愈回归：上游限流导致的失败必须自动退避重排，而不是留在「失败」等用户点继续/重启。
// 用法：node scripts/test-queue-retry.mjs
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { Service } from '../src/main/service.js';

const out = fs.mkdtempSync(path.join(os.tmpdir(), 'hg-retry-'));
const store = {
  settings: { downloadDir: out, threads: 2, concurrency: 2, quality: 'auto' },
  tasks: [], data: {}, save() {},
};
const service = new Service(store, { defaultDownloadDir: out, emit: () => {} });

let calls = 0;
service.downloadEpisode = async () => {
  calls += 1;
  if (calls === 1) {
    const error = new Error('App 取流返回空响应（api5-normal-sinfonlineb.fqnovel.com，上游未发货或设备身份被判重）');
    error.code = 'PLAYBACK_FAILED';
    throw error;
  }
  return { path: path.join(out, '0001.mp4'), quality: '1080p' };
};

let failures = 0;
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ` — ${detail}` : ''}`);
  if (!ok) failures += 1;
};

const series = { seriesId: '999', title: 'retry-test', cover: '', total: 1 };
service.enqueue(series, [{ index: 1, vid: 'v1' }]);
await new Promise(resolve => setTimeout(resolve, 300));

const task = store.tasks[0];
check('第一次限流后没有标失败', task.status === 'queued', `status=${task.status} error=${task.error}`);
check('排了退避重试', task.retryAt > Date.now() && task.attempts === 1,
  `retryAt=${task.retryAt ? Math.round((task.retryAt - Date.now()) / 1000) + 's' : 0} attempts=${task.attempts}`);

// 把等待时间拨到过去，pump 应该立刻接手并完成
task.retryAt = Date.now() - 1;
service.pump();
await new Promise(resolve => setTimeout(resolve, 400));
check('到点后自动重试并完成', task.status === 'done', `status=${task.status} ${task.error || ''}`);
check('成功后清空重试状态', !task.retryAt && !task.attempts, `retryAt=${task.retryAt} attempts=${task.attempts}`);

// 真失败（比如地址不可用）仍应标失败，不能被当成限流无限重试
calls = 0;
service.downloadEpisode = async () => { throw new Error('片源只有 10.0 秒（疑似预告片或分片截断），已丢弃'); };
const task2 = { id: 'x', seriesId: '999', title: 'retry-test', cover: '', total: 1, index: 2, vid: 'v2', status: 'queued', progress: 0, received: 0, totalBytes: 0, quality: '', error: '', path: '', createdAt: Date.now() };
store.tasks.push(task2);
service.pump();
await new Promise(resolve => setTimeout(resolve, 300));
check('非限流错误直接失败', task2.status === 'error' && /10\.0 秒/.test(task2.error), `status=${task2.status} ${task2.error}`);

// 熔断恢复：冷却结束后计数必须清零，否则一次失败会立刻重新熔断
service.streamCooldownUntil = Date.now() - 1;
service.streamFailures = 5;
const reset = service.maybeResetBreaker();
check('冷却结束后失败计数被重置（半开）', reset && service.streamFailures === 0 && !service.streamCooldownUntil,
  `reset=${reset} failures=${service.streamFailures}`);

fs.rmSync(out, { recursive: true, force: true });
console.log(failures ? `\n${failures} 项失败` : '\n全部通过');
process.exit(failures ? 1 : 0);
