import crypto from 'node:crypto';
import { buildQuery, signCommentHeaders, newDeviceId, NONCE_BYTES } from './danmaku-sign.js';
import { dedupeDanmaku } from './ass.js';

const BASE_URL = 'https://api5-normal-sinfonlineb.fqnovel.com';
const COMMENT_PATH = vid => `/novel/commentapi/comment/list/${encodeURIComponent(vid)}/v1/`;

const USER_AGENT =
  'com.phoenix.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; '
  + 'Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)';

const PAGE_COUNT = 90;
const MAX_PAGES = 20;
const MAX_ITEMS = 3000;
const MAX_TEXT_LEN = 200;
const MAX_TIME_SECONDS = 604800;
const MAX_EMPTY_PAGES = 2;
const PAGE_GAP_MS = 150;
const EFFECTIVE_DURATION_MS = 3600000;
const MAX_DURATION_MS = 24 * 60 * 60 * 1000;
const REQUEST_TIMEOUT = 20000;

const asText = value => (value === null || value === undefined ? '' : typeof value === 'boolean' ? (value ? '1' : '0') : String(value));

export function ensureIdentity(saved) {
  if (saved && /^\d{19}$/.test(saved.deviceId || '') && /^\d{19}$/.test(saved.installId || '')) {
    return { deviceId: saved.deviceId, installId: saved.installId };
  }
  return { deviceId: newDeviceId(), installId: newDeviceId() };
}

function normalizeColor(value) {
  if (typeof value === 'number' && Number.isFinite(value)) {
    if (value < 0) return '#FFFFFF';
    return `#${(value & 0xFFFFFF).toString(16).toUpperCase().padStart(6, '0')}`;
  }
  if (typeof value === 'string') {
    const text = value.trim();
    if (!text) return '#FFFFFF';
    if (/^#[0-9a-f]{6}$/i.test(text)) return text.toUpperCase();
    if (/^#[0-9a-f]{3}$/i.test(text)) return `#${[...text.slice(1)].map(char => char + char).join('').toUpperCase()}`;
    if (!/^(?:0x[0-9a-f]+|[0-9]+)$/i.test(text)) return '#FFFFFF';
    const parsed = Number(text);
    if (Number.isFinite(parsed) && parsed >= 0) return `#${(parsed & 0xFFFFFF).toString(16).toUpperCase().padStart(6, '0')}`;
  }
  return '#FFFFFF';
}

function normalizeMode(...holders) {
  for (const holder of holders) {
    if (!holder || typeof holder !== 'object') continue;
    for (const key of ['mode', 'danmaku_type', 'position', 'fix_type', 'danmaku_position']) {
      const value = holder[key];
      if (value === null || value === undefined) continue;
      const token = asText(value).trim().toLowerCase();
      if (['top', '2', 'fix_top', '顶部'].includes(token)) return 'top';
      if (['bottom', '3', 'fix_bottom', '底部'].includes(token)) return 'bottom';
    }
  }
  return 'scroll';
}

function cleanControl(text) {
  let out = '';
  for (const char of String(text)) {
    const code = char.codePointAt(0);
    out += code < 0x20 || code === 0x7f || char === '\u2028' || char === '\u2029' ? ' ' : char;
  }
  return out.trim();
}

function toSeconds(value) {
  if (typeof value !== 'number' && (typeof value !== 'string' || !/^\d+(?:\.\d+)?$/.test(value))) return null;
  const num = Number(value);
  if (!Number.isFinite(num)) return null;
  const seconds = num / 1000;
  return seconds < 0 || seconds > MAX_TIME_SECONDS ? null : seconds;
}

export function parsePage(payload, vid) {
  const empty = { items: [], nextMs: null, hasMore: null };
  const data = payload?.data;
  if (!data || typeof data !== 'object') return empty;
  const rows = Array.isArray(data.data_list) ? data.data_list : [];

  let nextMs = null;
  let hasMore = null;

  const extra = data.extra;
  if (extra && typeof extra === 'object') {
    const raw = asText(extra.next_query_danmaku_list_time).trim();
    if (raw) {
      const parsed = Number.parseInt(raw, 10);
      if (Number.isFinite(parsed)) nextMs = parsed;
    }
  }

  const info = data.common_list_info;
  if (info && typeof info === 'object') {
    const flag = info.has_more;
    if (typeof flag === 'boolean') hasMore = flag;
    else if (typeof flag === 'string') hasMore = ['1', 'true', 'yes'].includes(flag.trim().toLowerCase());
    else if (asText(flag)) hasMore = !['0', 'false', 'no'].includes(asText(flag));

    let cursor = info.cursor;
    if (typeof cursor === 'string' && cursor.trim().startsWith('{')) {
      try { cursor = JSON.parse(cursor); } catch { cursor = null; }
    }
    if (cursor && typeof cursor === 'object') {
      for (const key of ['end_offset_time', 'next_offset_time', 'offset']) {
        const candidate = Number.parseInt(cursor[key], 10);
        if (!Number.isFinite(candidate)) continue;
        if (nextMs === null || candidate > nextMs) nextMs = candidate;
        break;
      }
    }
  }

  if (hasMore === false) nextMs = null;

  const items = [];
  for (const raw of rows) {
    const comment = raw?.comment;
    if (!comment || typeof comment !== 'object') continue;
    const common = comment.common && typeof comment.common === 'object' ? comment.common : {};

    const groupId = asText(common.group_id);
    if (groupId && groupId !== vid) continue;
    if (asText(common.status) !== '1') continue;

    const content = common.content;
    const text = asText(content && typeof content === 'object' ? content.text : null);

    const expand = comment.expand && typeof comment.expand === 'object' ? comment.expand : {};
    let timeRaw = expand.offset_time;
    if (timeRaw === null || timeRaw === undefined) timeRaw = comment.offset_time;

    let colorRaw;
    for (const holder of [content, common, expand, comment]) {
      if (!holder || typeof holder !== 'object') continue;
      for (const key of ['color', 'font_color', 'text_color', 'col']) {
        if (holder[key] !== null && holder[key] !== undefined) {
          colorRaw = holder[key];
          break;
        }
      }
      if (colorRaw !== undefined) break;
    }

    items.push({ text, timeRaw, color: normalizeColor(colorRaw), mode: normalizeMode(raw, comment) });
  }

  if (nextMs !== null && nextMs <= 0) nextMs = null;
  return { items, nextMs, hasMore };
}

function buildBody(vid, bookId, start, duration) {
  return {
    comment_source: 601, server_channel: 1000, group_id: vid, group_type: 30, comment_type: 20,
    sort: 1, count: PAGE_COUNT, cursor: '', aid: 8662, compliance_status: 0,
    business_param: {
      book_id: bookId,
      start_offset_time: start,
      playlet_item_duration: duration,
      need_danmaku_guide_type: [1, 3, 4, 2],
    },
  };
}

async function requestWindow({ vid, bookId, start, duration, identity, timeout }) {
  const stampMs = Date.now();
  const stamp = Math.floor(stampMs / 1000);
  const nonce = crypto.randomBytes(NONCE_BYTES);
  const rawQuery = buildQuery({ stampMs, deviceId: identity.deviceId, installId: identity.installId });
  const response = await fetch(`${BASE_URL}${COMMENT_PATH(vid)}?${rawQuery}`, {
    method: 'POST',
    headers: {
      'User-Agent': USER_AGENT,
      Accept: 'application/json',
      'X-XS-From-Web': '0',
      'Sdk-Version': '2',
      'Content-Type': 'application/json; charset=utf-8',
      'Comment-Source': '601',
      'Server-Channel': '1000',
      ...signCommentHeaders({ rawQuery, stamp, nonce }),
    },
    body: JSON.stringify(buildBody(vid, bookId, start, duration)),
    signal: AbortSignal.timeout(timeout),
  });
  const text = await response.text();
  if (!text) throw new Error(`弹幕接口空响应（HTTP ${response.status}）`);
  let payload;
  try { payload = JSON.parse(text); } catch { throw new Error('弹幕接口返回非 JSON'); }
  if (Number(payload?.code ?? payload?.Code ?? 0) !== 0 || !Array.isArray(payload?.data?.data_list)) {
    const code = payload?.code ?? payload?.Code;
    throw new Error(`弹幕接口拒绝（${code ?? 'unknown'}${payload?.message ? ` ${payload.message}` : ''}）`);
  }
  return payload;
}

export async function fetchDanmaku({ seriesId, vid, identity, timeout = REQUEST_TIMEOUT } = {}) {
  const series = String(seriesId || '').trim();
  const video = String(vid || '').trim();
  if (!/^\d{6,30}$/.test(series) || !/^\d{6,30}$/.test(video)) {
    return { ok: false, error: '仅红果来源的剧集支持弹幕', items: [], total: 0 };
  }
  const creds = ensureIdentity(identity);

  const collected = [];
  const seen = new Set();
  let start = 0;
  let duration = EFFECTIVE_DURATION_MS;
  let emptyPages = 0;
  let failure = '';
  let truncated = false;

  try {
    for (let page = 0; page < MAX_PAGES; page++) {
      if (page > 0) await new Promise(resolve => setTimeout(resolve, PAGE_GAP_MS));

      let payload;
      try {
        payload = await requestWindow({ vid: video, bookId: series, start, duration, identity: creds, timeout });
      } catch (error) {
        failure = collected.length ? '后续弹幕加载中断，已保留已获取的部分' : error.message || '弹幕接口不可用';
        break;
      }

      const { items: pageItems, nextMs, hasMore } = parsePage(payload, video);
      emptyPages = pageItems.length ? 0 : emptyPages + 1;

      for (const raw of pageItems) {
        const seconds = toSeconds(raw.timeRaw);
        if (seconds === null) continue;
        const text = cleanControl(raw.text);
        if (!text || text.length > MAX_TEXT_LEN) continue;
        const key = `${seconds.toFixed(3)}|${text}`;
        if (seen.has(key)) continue;
        seen.add(key);
        collected.push({ time: seconds, text, color: raw.color, mode: raw.mode });
        if (collected.length >= MAX_ITEMS) break;
      }

      if (collected.length >= MAX_ITEMS) { truncated = true; break; }
      if (nextMs === null) {
        if (hasMore === true) truncated = true;
        break;
      }
      if (nextMs <= start || nextMs > MAX_TIME_SECONDS * 1000 || emptyPages >= MAX_EMPTY_PAGES || page === MAX_PAGES - 1) {
        truncated = true;
        if (!collected.length) failure = '弹幕接口未返回有效数据';
        break;
      }
      start = nextMs;
      duration = Math.min(Math.max(duration, start + EFFECTIVE_DURATION_MS), MAX_DURATION_MS);
    }
  } catch {
    failure = '弹幕处理失败';
  }

  collected.sort((a, b) => a.time - b.time);
  const items = dedupeDanmaku(collected);
  const ok = !failure || items.length > 0;
  return {
    ok,
    items,
    total: items.length,
    truncated,
    partial: Boolean(failure) && items.length > 0,
    error: items.length ? '' : failure,
    identity: creds,
    fetchedAt: Date.now(),
  };
}
