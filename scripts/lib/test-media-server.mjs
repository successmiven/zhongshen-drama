// 测试用的最小媒体服务器：支持 Range，可注入「前 N 次请求返回 404」的抖动。
// 只给 scripts/test-*.mjs 用，不参与打包。
import http from 'node:http';

/**
 * @param {object} options
 * @param {Buffer} options.payload 媒体字节
 * @param {Record<string, number>} [options.faults] 路径 -> 前几次请求返回 404
 * @returns {Promise<{ url: string, dead: string, port: number, close: () => Promise<void>, hits: (path: string) => number }>}
 */
export function startMediaServer({ payload, faults = {} }) {
  const counters = new Map();
  const server = http.createServer((req, res) => {
    const pathname = new URL(req.url, 'http://localhost').pathname;
    const hits = (counters.get(pathname) || 0) + 1;
    counters.set(pathname, hits);
    const failTimes = faults[pathname] || 0;
    if (hits <= failTimes) {
      res.writeHead(404, { 'content-type': 'text/plain' });
      res.end('injected 404');
      return;
    }
    if (pathname !== '/media.mp4') {
      res.writeHead(404);
      res.end();
      return;
    }
    const total = payload.length;
    const range = req.headers.range;
    if (range) {
      const match = /bytes=(\d*)-(\d*)/.exec(range);
      const start = match?.[1] ? Number(match[1]) : 0;
      const end = Math.min(match?.[2] ? Number(match[2]) : total - 1, total - 1);
      if (start >= total) {
        res.writeHead(416, { 'content-range': `bytes */${total}` });
        res.end();
        return;
      }
      res.writeHead(206, {
        'content-type': 'video/mp4',
        'content-length': end - start + 1,
        'content-range': `bytes ${start}-${end}/${total}`,
        'accept-ranges': 'bytes',
      });
      res.end(payload.subarray(start, end + 1));
      return;
    }
    res.writeHead(200, { 'content-type': 'video/mp4', 'content-length': total, 'accept-ranges': 'bytes' });
    res.end(payload);
  });

  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address();
      resolve({
        port,
        url: `http://127.0.0.1:${port}/media.mp4`,
        dead: `http://127.0.0.1:${port}/missing.mp4`,
        hits: path => counters.get(path) || 0,
        close: () => new Promise(done => server.close(done)),
      });
    });
  });
}
