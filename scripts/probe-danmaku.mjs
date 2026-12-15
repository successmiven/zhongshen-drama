import { fetchDanmaku, ensureIdentity } from '../src/main/core/danmaku.js';

const seriesId = process.argv[2] || '7678658082829765694';
const vid = process.argv[3] || '7678722755537144857';

const started = Date.now();
const result = await fetchDanmaku({ seriesId, vid, identity: ensureIdentity(null) });
console.log(JSON.stringify({
  ok: result.ok,
  total: result.total,
  error: result.error,
  truncated: result.truncated,
  partial: result.partial,
  ms: Date.now() - started,
  head: result.items.slice(0, 8),
  tail: result.items.slice(-3),
}, null, 2));
