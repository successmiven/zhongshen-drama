// 主进程 HTTP 出口。
//
// Node 的全局 fetch（undici）**不走系统代理**，Chromium 的网络栈走。
// 用户开了代理/加速器时，浏览器能打开源站、软件里却一直超时，就是这个差异。
//
// 策略：先试 net.fetch（Chromium 栈，走系统代理），但给它 4 秒上限；
// 超时或报错立刻退回 Node fetch。这样「需要代理」的机器能通，
// 「代理反而挡路」的机器也不会被拖死。
import { net } from 'electron';

const CHROMIUM_BUDGET_MS = 4000;

const FORBIDDEN = new Set(['referer', 'origin']);

function sanitize(headers) {
  const source = headers instanceof Headers ? Object.fromEntries(headers.entries()) : { ...(headers || {}) };
  const safe = {};
  for (const [key, value] of Object.entries(source)) {
    if (!FORBIDDEN.has(key.toLowerCase())) safe[key] = value;
  }
  return safe;
}

function withTimeout(promise, ms) {
  let timer;
  const timeout = new Promise((_resolve, reject) => {
    timer = setTimeout(() => reject(new Error('chromium-timeout')), ms);
  });
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer));
}

/**
 * @param {string} url
 * @param {RequestInit} init
 * @returns {Promise<Response>}
 */
export async function httpFetch(url, init = {}) {
  const { headers, signal, ...rest } = init;
  if (typeof net?.fetch === 'function') {
    const controller = new AbortController();
    const onAbort = () => controller.abort();
    signal?.addEventListener?.('abort', onAbort, { once: true });
    try {
      return await withTimeout(
        net.fetch(url, { ...rest, headers: sanitize(headers), signal: controller.signal }),
        CHROMIUM_BUDGET_MS,
      );
    } catch {
      controller.abort();
      // 落到下面的 Node fetch
    } finally {
      signal?.removeEventListener?.('abort', onAbort);
    }
  }
  return fetch(url, init);
}
