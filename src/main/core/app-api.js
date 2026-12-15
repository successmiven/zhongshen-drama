import crypto from 'node:crypto';
import zlib from 'node:zlib';
import { deriveContentKey, decryptSpadeUrl } from './spade.js';
import { branchOf, sign as signPlayback } from './pure-sign.js';
import { signPlayer } from './playback-signature.js';
import { buildPlaybackV5 } from './sign-v5.js';

// 2026-11-02 上游形态（参考 sunnysky123/hongguo-web 1.2.2 / jackotom/hongguo-drama 5.4）：
// 取流接口重新要求**六头签名**，只带注册身份的裸请求一律 HTTP 200 + 0 字节。
// 请求形态：注册身份 + DEVICE_BASE（插入序即 query 顺序）+ ts（秒）+ _rticket（毫秒，
// 抖动到 branchOf(query, body, ts) === 0 为止，其它分支服务端不认）+ 六个签名头。
const VIDEO_PATH = '/novel/player/multi_video_model/v1/';
const VIDEO_HOSTS = ['api5-normal-sinfonlineb.fqnovel.com', 'api5-normal-hl.fqnovel.com'];

/** 播放请求 UA（与「注册身份 + 六头签名」路径配套，区别于注册用的 UA）。 */
export const PLAYBACK_UA = 'com.phoenix.read/74332 (Linux; U; Android 9; SM-N9860; Build/PQ3A.190705.10241111;tt-ok/3.12.13.20)';

/**
 * 播放请求的基础设备参数（字段顺序固定：参考实现按插入序拼 query）。
 * 注意与注册身份（device.js 的 7.3.9.32 小米 14）不必同版本——上游只按
 * 「查询里的设备描述 + 注册 device_id/iid」判身份，参考实现也是这么配的。
 */
const PLAYBACK_DEVICE = {
  ac: 'wifi', channel: 'update_64', aid: '8662', app_name: 'novelread',
  version_code: '74332', version_name: '7.4.3.32', device_platform: 'android',
  os: 'android', ssmix: 'a', device_type: '25053RT47C', device_brand: 'Redmi',
  language: 'zh', os_api: '36', os_version: '16', manifest_version_code: '74332',
  resolution: '1280*2772', dpi: '520', update_version_code: '74332',
  host_abi: 'arm64-v8a', dragon_device_type: 'phone', pv_player: '74332',
  compliance_status: '0', need_personal_recommend: '1', player_so_load: '1',
  is_android_pad_screen: '0',
};

// 2026-11-01 的 lq 域“无签名轻请求”仍保留为最后一道通道（部分 IP/批次只走它）。
const LIGHT_API = 'https://api5-normal-lq.fqnovel.com/novel/player/multi_video_model/v1/';
const LIGHT_UA = 'com.phoenix.read/73932 (Linux; U; Android 14; zh_CN; Xiaomi 14; Build/UKQ1.230804.001; Cronet/TTNetVersion:8d40f833 QuicVersion:462f352c 2026-08-31)';
const LIGHT_DEVICE = {
  ac: 'wifi', aid: '8662', app_name: 'novelread', channel: 'xiaomi_8662_64', compliance_status: '0',
  device_brand: 'xiaomi', device_platform: 'android', device_type: '23127PN0CC', dpi: '460',
  dragon_device_type: 'phone', host_abi: 'arm64-v8a', is_android_pad_screen: '0', language: 'zh',
  manifest_version_code: '73932', os: 'android', os_api: '34', os_version: '14', player_so_load: '1',
  pv_player: '73932', resolution: '1200*2670', ssmix: 'a', update_version_code: '73932',
  version_code: '73932', version_name: '7.3.9.32',
};

const BIZ_PARAM = {
  detail_page_version: 0, device_level: 3, disable_digg_stat: false,
  need_all_video_definition: true, need_mp4_align: false, use_os_player: false,
  use_server_dns: false, video_platform: 1024,
};

/** 取流成功结果的复用时长：批量取回的直链要撑得过一集的观看时间，别刚取完就过期。
 *  真过期了也没关系——下载回 404 时那条链路会自动 fresh 重新取流。 */
const VARIANT_CACHE_TTL = 30 * 60 * 1000;
/** 被判重后的冷却时长：冷却期内直接报「稍后再试」，不再打上游。 */
const VID_COOLDOWN_MS = 8 * 1000;
/** 记住「上次能发货的域名」多久：主域被收紧时优先走备用域，省掉一次空跑。 */
const PREFERRED_HOST_TTL = 5 * 60 * 1000;
// 上游对同一出口 IP 有限流惩罚窗：空响应后全局冷却，别用重试把窗口越拖越长。
let upstreamQuietUntil = 0;
// 登录后拿到的会话 Cookie：App 接口带上它才被当作已登录账号。
let sessionCookie = '';
// 最近一次 v5 取流的原始结果（状态码/字节数），出错时一并展示，方便判断是服务端没发货还是本地问题。
let lastV5Result = null;
let appVersion = '';
export function setAppVersion(value) { appVersion = String(value || ''); }
export function getAppVersion() { return appVersion; }
export function lastPlaybackDiagnostics() { return lastV5Result; }
export function setSessionCookie(value) { sessionCookie = String(value || ''); }
function cookieHeader() { return sessionCookie ? { Cookie: sessionCookie } : {}; }
export function upstreamCooldownMs() { return Math.max(0, upstreamQuietUntil - Date.now()); }

/** 无签名 video_tab：2026-11 起带 x-argus/x-ladon 反而会被判伪造，这里只带 UA。 */
async function unsignedVideoTab(vid, identity, { host = VIDEO_HOSTS[0], timeout = 12000 } = {}) {
  const khronos = Math.floor(Date.now() / 1000);
  const query = {
    ...VIDEO_TAB_DEVICE_U,
    device_id: identity.device_id,
    iid: identity.iid,
    video_id: String(vid),
    video_id_type: '0',
    device_level: '1',
    need_all_video_definition: '1',
    need_mp4_align: '0',
    use_os_player: '0',
    video_platform: '1024',
    from_video_id: '',
    ts: String(khronos),
    _rticket: String(khronos * 1000),
  };
  const qs = Object.entries(query).map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(String(value))}`).join('&');
  const url = `https://${host}${VIDEO_TAB_PATH}?${qs}`;
  const response = await fetch(url, {
    headers: { 'User-Agent': 'com.phoenix.read/71332 (Linux; U; Android 9; SM-N9860; Build/PQ3A.190705.10241111;tt-ok/3.12.13.20)', Accept: 'application/json; charset=utf-8,application/x-protobuf', ...cookieHeader() },
    signal: AbortSignal.timeout(timeout),
  });
  const text = await response.text();
  if (!response.ok) throw new Error(`video_tab HTTP ${response.status}`);
  if (!text.trim()) {
    upstreamQuietUntil = Date.now() + 90 * 1000;
    const error = new Error('video_tab 空响应（上游对本机出口限流）');
    error.code = 'PLAYBACK_EMPTY_RESPONSE';
    error.waitMs = 90 * 1000;
    throw error;
  }
  let payload;
  try { payload = JSON.parse(text); } catch { throw new Error('video_tab 返回非 JSON'); }
  const model = payload?.data?.video_model_data?.[String(vid)]?.video_model;
  if (!model) {
    const error = new Error('video_tab 未返回片源');
    error.code = 'PLAYBACK_EMPTY_RESPONSE';
    throw error;
  }
  return { data: { [String(vid)]: { video_model: model } } };
}

const VIDEO_TAB_DEVICE_U = {
  ac: 'wifi', channel: 'update_64', aid: '8662', app_name: 'novelread',
  version_code: '71332', version_name: '7.1.3.32', device_platform: 'android',
  os: 'android', ssmix: 'a', device_type: '25053RT47C', device_brand: 'Redmi',
  language: 'zh', os_api: '36', os_version: '16', manifest_version_code: '71332',
  resolution: '1280*2772', dpi: '520', update_version_code: '71332',
  host_abi: 'arm64-v8a', dragon_device_type: 'phone', pv_player: '71332',
  compliance_status: '0', need_personal_recommend: '1', player_so_load: '1',
  is_android_pad_screen: '0',
};

const variantCache = new Map();
const vidCooldown = new Map();
let preferredHost = null;

/**
 * 每个身份能连续取几集。
 *
 * 2026-11-02 实测：一个刚注册的身份连续取流**第 3 次起必定返回空**（换 vid 也一样，
 * 换域名、换 UA 都没用），休息几分钟后又能取；所以按身份记账，用完预算就等窗口
 * 过去或者换身份——把请求打空只会让上游把窗口拉得更长。
 */
// 上游口径：同一身份短时间内重复取流会被判重，所以按“一次性”用。
const IDENTITY_BUDGET = 1;
// 实测把身份放空后，0/90/210/390 秒四次探测仍然全空，所以窗口按 10 分钟算：
// 期间不再拿这个身份试（试也白试），要么换身份，要么等。
// 之前按 10 分钟封锁“被判重”的身份，结果只有重启才恢复。实测上游几分钟内就会放行，
// 这里只做很短的退避（45 秒），把恢复交给服务端而不是自己的计时器。
const IDENTITY_WINDOW_MS = 45 * 1000;
const identityState = new Map();

function identityEntry(id) {
  const key = String(id || '');
  const now = Date.now();
  let entry = identityState.get(key);
  if (!entry) {
    entry = { count: 0, since: now, blockedUntil: 0 };
    identityState.set(key, entry);
    return entry;
  }
  if (entry.blockedUntil && now >= entry.blockedUntil) {
    entry.count = 0;
    entry.since = now;
    entry.blockedUntil = 0;
  } else if (!entry.blockedUntil && now - entry.since > IDENTITY_WINDOW_MS) {
    entry.count = 0;
    entry.since = now;
  }
  return entry;
}

/** 当前身份还要等多少毫秒才能再取流（0 表示随时可用）。 */
export function identityWaitMs(identity) {
  const entry = identityState.get(String(identity?.device_id || ''));
  if (!entry) return 0;
  return Math.max(0, (entry.blockedUntil || 0) - Date.now());
}

function markUsed(identity) {
  const entry = identityEntry(identity?.device_id);
  entry.count += 1;
  if (entry.count >= IDENTITY_BUDGET) entry.blockedUntil = Date.now() + IDENTITY_WINDOW_MS;
}

function hostOrder() {
  const order = [...VIDEO_HOSTS];
  if (preferredHost && preferredHost.until > Date.now() && order.includes(preferredHost.host)) {
    return [preferredHost.host, ...order.filter(host => host !== preferredHost.host)];
  }
  return order;
}

function cleanUrl(value) {
  return String(value || '').replace(/\\\//g, '/').replace(/\\u0026/g, '&').replace(/&amp;/g, '&').trim();
}

/**
 * 把 video_model 里的一条地址还原成真正能下的 URL。
 *
 * 有 key_seed 时地址是 spade 加密串；但服务端偶尔会混着发明文地址，
 * 解密出来不是 URL 就退回明文——只信「解密失败就丢弃」会让整集没有片源。
 */
function resolveMediaUrl(raw, seed) {
  const plain = cleanUrl(raw);
  if (seed) {
    try {
      const decrypted = cleanUrl(decryptSpadeUrl(raw, seed));
      if (/^https?:\/\//i.test(decrypted)) return decrypted;
    } catch { /* 落到明文分支 */ }
  }
  return /^https?:\/\//i.test(plain) ? plain : '';
}

function jsonBody(value) {
  if (typeof value !== 'string') return value;
  try { return JSON.parse(value); } catch { return null; }
}

function dimensions(item) {
  const meta = item.video_meta || {};
  const pairs = [[item.vwidth, item.vheight], [item.width, item.height], [meta.vwidth, meta.vheight], [meta.width, meta.height]];
  for (const [w, h] of pairs) {
    const width = Number(w);
    const height = Number(h);
    if (Number.isFinite(width) && width > 0 && Number.isFinite(height) && height > 0) return { width, height };
  }
  return { width: 0, height: 0 };
}

function codecRank(codec) {
  const value = String(codec || '').toLowerCase();
  if (['h264', 'avc', 'avc1'].includes(value)) return 0;
  if (['hevc', 'h265', 'hvc1', 'hev1', 'bytevc1'].includes(value)) return 1;
  return 2;
}

// 能不能直接交给播放器/ffmpeg。
// 未标 codec_type 时按「可播」处理（官方 TTVideoEngine 的 CodecStrategy 同口径）：
// 严格白名单会把「某集所有流都没标编码器」变成「整集没有可用片源」，
// 而实际上这些流多半能放。真正明确不可解的只有 bytevc2 这类私有编码
// （参数集在 bv2C box 里，Chromium 与 ffmpeg 都不认）。
function isPlayableCodec(codec) {
  const value = String(codec || '').toLowerCase();
  if (!value) return true;
  return codecRank(value) < 2;
}

function shortUrl(value) {
  return String(value || '').replace(/\?.*$/, '');
}

function encodeValue(value) {
  return encodeURIComponent(String(value ?? '')).replace(/[!'()*]/g, ch => `%${ch.charCodeAt(0).toString(16).toUpperCase()}`);
}

function sortedQuery(values) {
  return Object.entries(values)
    .sort((a, b) => (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0))
    .map(([key, value]) => `${encodeValue(key)}=${encodeValue(value)}`)
    .join('&');
}

async function fetchLightPayload(vid, identity, contentType, timeout) {
  const ms = Date.now();
  const query = sortedQuery({
    ...LIGHT_DEVICE,
    device_id: identity.device_id,
    iid: identity.iid,
    cdid: identity.cdid,
    need_personal_recommend: '1',
    _rticket: String(ms),
  });
  const body = zlib.gzipSync(Buffer.from(JSON.stringify({
    biz_param: { ...BIZ_PARAM, device_level: 4 },
    mixed_video_id_map: { [contentType]: [String(vid)] },
  })));
  const cookie = ['passport_csrf_token=', 'passport_csrf_token_default=', 'store-region=cn-gd', 'store-region-src=did'];
  if (identity.iid) cookie.push(`install_id=${identity.iid}`);
  if (identity.ttreq) cookie.push(`ttreq=${identity.ttreq}`);

  const response = await fetch(`${LIGHT_API}?${query}`, {
    method: 'POST',
    headers: {
      'User-Agent': LIGHT_UA,
      'x-ss-dp': '8662',
      lc: '101',
      'x-reading-request': `${ms}-${Math.floor(Math.random() * 4294967296)}`,
      accept: 'application/json; charset=utf-8,application/x-protobuf',
      'passport-sdk-version': '5051452',
      'sdk-version': '2',
      'x-vc-bdturing-sdk-version': '4.0.3.cn',
      'x-xs-from-web': '0',
      'x-ss-req-ticket': String(ms),
      'x-tt-store-region': 'cn-gd',
      'x-tt-store-region-src': 'uid',
      'Content-Encoding': 'gzip',
      Cookie: cookie.join('; '),
    },
    body,
    signal: AbortSignal.timeout(timeout),
  });
  const text = await response.text();
  if (!response.ok || !text) return null;
  let payload;
  try { payload = JSON.parse(text); } catch { return null; }
  return Number(payload?.Code ?? payload?.code ?? 0) === 0 ? payload : null;
}

// 签名对 query 字节级敏感：参考实现（python urllib.parse.quote 兜底）只转 !'()，
// `*` 原样保留（resolution=1280*2772 里的星号就在此列）。多编一个字符签名就失效。
function pyEncode(value) {
  return encodeURIComponent(String(value ?? ''))
    .replace(/[!'()]/g, ch => `%${ch.charCodeAt(0).toString(16).toUpperCase()}`);
}

/**
 * 组装并签名一次播放请求（2026-11-02 形态）。
 *
 * `_rticket` 必须在 `branchOf(url, body, khronos) === 0` 时才可用——其它分支
 * 服务端一律不认（参考实现实测）。抖动是本机毫秒级递增，通常 1~3 次命中。
 */
// 上游 6.7 恢复路径：签名 GET video_tab（无正文，按 16 个零字节签名），
// 客户端版本沿用注册用的 73932 族，响应在 data.video_model_data[vid].video_model。
const VIDEO_TAB_PATH = '/reading/bookapi/video_tab/multi_video_model/v1/';
const VIDEO_TAB_DEVICE = {
  ...PLAYBACK_DEVICE,
  version_code: '73932', version_name: '7.3.9.32',
  manifest_version_code: '73932', update_version_code: '73932', pv_player: '73932',
};
const VIDEO_TAB_UA = 'com.phoenix.read/73932 (Linux; U; Android 9; SM-N9860; Build/PQ3A.190705.10241111;tt-ok/3.12.13.20)';

async function getVideoTab(vid, identity, { host, timeout }) {
  const khronos = Math.floor(Date.now() / 1000);
  const base = Date.now();
  let url = '';
  let ticket = base;
  for (let n = 0; n < 128; n++) {
    ticket = base + n;
    const query = {
      ...VIDEO_TAB_DEVICE,
      video_id: String(vid),
      video_id_type: '0',
      device_level: '1',
      need_all_video_definition: '1',
      need_mp4_align: '0',
      use_os_player: '0',
      video_platform: '1024',
      source: '0',
      from_video_id: '',
      device_id: identity.device_id,
      iid: identity.iid,
      cdid: identity.cdid || '',
      ts: String(khronos),
      _rticket: String(ticket),
    };
    const qs = Object.entries(query).map(([key, value]) => `${pyEncode(key)}=${pyEncode(value)}`).join('&');
    url = `https://${host}${VIDEO_TAB_PATH}?${qs}`;
    if (branchOf(url, null, khronos) === 0) break;
  }
  const tabQuery = url.slice(url.indexOf('?') + 1);
  const response = await fetch(url, {
    method: 'GET',
    headers: {
      'User-Agent': VIDEO_TAB_UA,
      Accept: 'application/json',
      'x-ss-dp': '8662',
      'passport-sdk-version': '50561',
      'x-tt-request-tag': 't=0;n=1',
      Connection: 'close',
      ...signPlayer({ query: tabQuery, body: null, ts: khronos }),
      ...cookieHeader(),
    },
    signal: AbortSignal.timeout(timeout),
  });
  const text = await response.text();
  if (!text.trim()) {
    const error = new Error(`video_tab 也返回空响应（${host}）`);
    error.code = 'PLAYBACK_EMPTY_RESPONSE';
    throw error;
  }
  let payload;
  try { payload = JSON.parse(text); } catch { throw new Error('video_tab 返回非 JSON'); }
  const model = payload?.data?.video_model_data?.[String(vid)]?.video_model;
  if (!model) {
    const error = new Error(`video_tab 未返回片源（${host}）`);
    error.code = 'PLAYBACK_EMPTY_RESPONSE';
    throw error;
  }
  return { data: { [String(vid)]: { video_model: model } } };
}

export function buildPlayRequest(vid, identity, { host = VIDEO_HOSTS[0] } = {}) {
  const ids = Array.isArray(vid) ? vid.map(String) : [String(vid)];
  const payloadBody = JSON.stringify({
    biz_param: BIZ_PARAM,
    mixed_video_id_map: { '1004': ids },
  });
  // 上游 6.6：请求体 gzip 压缩，x-ss-stub 摘要与六个签名头都对同一份压缩体计算。
  const bodyBuffer = zlib.gzipSync(Buffer.from(payloadBody, 'utf8'));
  const khronos = Math.floor(Date.now() / 1000);
  const ticketBase = Date.now();
  let url = '';
  let ticket = ticketBase;
  let branch = -1;

  for (let n = 0; n < 128; n++) {
    ticket = ticketBase + n;
    const query = {
      ...PLAYBACK_DEVICE,
      device_id: identity.device_id,
      iid: identity.iid,
      // 身份三件套：缺 cdid 时上游直接回空 body（6.6/6.7 实测）
      cdid: identity.cdid || '',
      ts: String(khronos),
      _rticket: String(ticket),
    };
    const qs = Object.entries(query).map(([key, value]) => `${pyEncode(key)}=${pyEncode(value)}`).join('&');
    url = `https://${host}${VIDEO_PATH}?${qs}`;
    branch = branchOf(url, bodyBuffer, khronos);
    if (branch === 0) break;
  }
  if (branch !== 0) throw new Error('无法生成播放请求签名（branchOf 抖动 128 次仍未命中 0）');

  // 上游 6.9：播放模型改用 playback 专用 551 签名（只带 khronos/ladon/argus/stub）
  const query = url.slice(url.indexOf('?') + 1);
  const signature = signPlayer({ query, body: bodyBuffer, ts: khronos });
  return {
    url,
    host,
    body: bodyBuffer,
    headers: {
      'User-Agent': PLAYBACK_UA,
      Accept: 'application/json; charset=utf-8,application/x-protobuf',
      'Content-Type': 'application/json; charset=UTF-8',
      'Content-Encoding': 'gzip',
      'x-ss-dp': '8662',
      'passport-sdk-version': '5051452',
      'sdk-version': '2',
      'x-xs-from-web': '0',
      ...signature,
      'x-tt-dt': '',
      ...cookieHeader(),
    },
  };
}

async function postPlayback(vid, identity, { host, timeout }) {
  const request = buildPlayRequest(vid, identity, { host });
  const response = await fetch(request.url, {
    method: 'POST',
    headers: request.headers,
    body: request.body,
    signal: AbortSignal.timeout(timeout),
  });
  const text = await response.text();
  if (!response.ok) {
    const error = new Error(`App 取流 HTTP ${response.status}（${host}）`);
    error.code = 'PLAYBACK_HTTP';
    throw error;
  }
  if (!text.trim()) {
    const error = new Error(`App 取流返回空响应（${host}，上游未发货或设备身份被判重）`);
    error.code = 'PLAYBACK_EMPTY_RESPONSE';
    throw error;
  }
  let payload;
  try { payload = JSON.parse(text); } catch {
    const error = new Error(`App 取流返回非 JSON（${host}）`);
    error.code = 'PLAYBACK_BAD_JSON';
    throw error;
  }
  const code = Number(payload?.Code ?? payload?.code ?? 0);
  if (code !== 0) {
    const message = payload?.Message || payload?.message || payload?.BaseResp?.StatusMessage || '接口暂时拒绝';
    const error = new Error(`App 取流被服务端拒绝（Code ${code} ${message}）`);
    error.code = 'PLAYBACK_CODE';
    error.serverCode = code;
    throw error;
  }
  return payload;
}

/** 一次批量请求最多带几集。实测 10 集可用；30 集上游直接回 Code 100001 参数错误。 */
export const BATCH_SIZE = 10;

/** 已经取到、且没过期的片源（供队列预取复用）。 */
export function peekVariants(vid) {
  const hit = variantCache.get(String(vid));
  return hit && Date.now() - hit.at < VARIANT_CACHE_TTL ? hit.value : null;
}

/**
 * 批量取流的核心：一次请求拿回多集片源。
 *
 * 上游对**每个设备身份只放行约 2 次取流**（第 3 次起 200+0 字节），但一次请求
 * 可以带 10 集，所以整季下载应该按批取流——136 集从 136 次请求降到 14 次。
 *
 * @returns {Promise<Map<string, Array>>} vid -> variants（只含成功解析的）
 */
async function requestModels(vidList, identity, { timeout = 20000, rotateIdentity = null } = {}) {
  const ids = [...new Set(vidList.map(String))];
  // 新版剧集的分集编号是 v1_… 令牌，App 模型接口对它只回 code 0 + 空 data，
  // 不要再去撞三条域名的空响应，直接给出可读原因。
  if (ids.some(id => !/^\d+$/.test(id))) {
    const error = new Error('该剧使用新版分集编号（v1_ 令牌），App 取流通道不识别；同一部剧的老剧集不受影响');
    error.code = 'TOKEN_VID_UNSUPPORTED';
    throw error;
  }
  const accept = parsed => {
    for (const [vid, variants] of parsed) variantCache.set(vid, { at: Date.now(), value: variants });
    return parsed;
  };
  if (upstreamQuietUntil > Date.now()) {
    const left = Math.ceil((upstreamQuietUntil - Date.now()) / 1000);
    const error = new Error(`上游取流冷却中（对同一出口 IP 限流），约 ${left} 秒后再试`);
    error.code = 'PLAYBACK_THROTTLED';
    error.waitMs = upstreamQuietUntil - Date.now();
    throw error;
  }
  // 主路径：v5 播放签名（2026-11-16 上游换代后的唯一可用通道）。
  try {
    const request = buildPlaybackV5(ids, identity);
    const response = await fetch(request.url, {
      method: 'POST',
      headers: request.headers,
      body: request.body,
      signal: AbortSignal.timeout(timeout),
    });
    const text = await response.text();
    lastV5Result = { at: Date.now(), status: response.status, bytes: text.length, host: 'reading.snssdk.com' };
    if (process.env.HG_V5_DEBUG) console.error('[v5] status', response.status, 'bytes', text.length, 'ids', ids.join(','));
    if (text.trim()) {
      const payload = JSON.parse(text);
      if (process.env.HG_V5_DEBUG) console.error('[v5] data keys', Object.keys(payload?.data || {}).join(','));
      const parsed = new Map();
      for (const id of ids) {
        const entry = payload?.data?.[id] || payload?.data?.['1004']?.[id];
        const model = entry?.video_model;
        if (!model) continue;
        parsed.set(id, (await parseModel(id, { data: { [id]: { video_model: model } } }, timeout)).variants);
      }
      if (parsed.size) {
        markUsed(identity);
        return accept(parsed);
      }
    }
  } catch (error) { lastV5Result = { at: Date.now(), status: 0, bytes: 0, error: error.message }; if (process.env.HG_V5_DEBUG) console.error('[v5 fail]', error.message); }

  // 备用：签名 video_tab（7.4 口径）；空响应再试无签名单发。
  const signedTabFirst = async () => {
    const payload = await getVideoTab(ids[0], identity, { host: VIDEO_HOSTS[0], timeout: 12000 });
    const parsed = new Map();
    parsed.set(ids[0], (await parseModel(ids[0], payload, 15000)).variants);
    return accept(parsed);
  };
  try {
    return await signedTabFirst();
  } catch (error) {
    if (error.code !== 'PLAYBACK_EMPTY_RESPONSE') throw error;
  }
  try {
    const payload = await unsignedVideoTab(ids[0], identity, { host: VIDEO_HOSTS[0], timeout: 12000 });
    const parsed = new Map();
    parsed.set(ids[0], (await parseModel(ids[0], payload, 15000)).variants);
    return accept(parsed);
  } catch (error) {
    if (error.code === 'PLAYBACK_EMPTY_RESPONSE' && error.waitMs) throw error;
  }
  const failures = [];
  const attempt = async (host, who) => {
    const payload = await postPlayback(ids, who, { host, timeout });
    const parsed = new Map();
    for (const vid of ids) {
      if (!payload?.data?.[vid]?.video_model) continue;
      try {
        const { variants } = await parseModel(vid, payload, timeout);
        parsed.set(vid, variants);
        vidCooldown.delete(vid);
      } catch { /* 这一集解析失败不影响其它集 */ }
    }
    if (!parsed.size) {
      const error = new Error(`App 取流未返回任何片源（${host}）`);
      error.code = 'PLAYBACK_EMPTY_RESPONSE';
      throw error;
    }
    // 记住这条链路能发货，下次优先走它（主域被收紧时能省掉一次空跑）。
    preferredHost = { host, until: Date.now() + PREFERRED_HOST_TTL };
    markUsed(who);
    return accept(parsed);
  };

  let current = identity;

  // 先看当前身份的预算：上游一个身份只放行 2 次取流，用完了先换身份再打，
  // 免得明知会空还要连打两条域名。
  // 本地只把“这个身份用得差不多了”当作换身份的提示，绝不据此拒绝请求：
  // 真正的放行/拒绝由服务端决定，否则就会出现“必须等 N 秒/重启”的假限制。
  if (identityWaitMs(current) > 0 && typeof rotateIdentity === 'function') {
    const next = await rotateIdentity().catch(() => null);
    if (next) current = next;
  }

  // 阶梯 1：当前身份打两条域名（换域名不消耗设备注册配额，先试完再换身份）。
  for (const host of hostOrder()) {
    try {
      return await attempt(host, current);
    } catch (error) {
      failures.push(error.message);
      if (error.code !== 'PLAYBACK_EMPTY_RESPONSE') {
        // 不是「空响应」就没必要换域名/换身份了（签名错、5xx 之类换哪都一样）
        const fatal = new Error(error.message);
        fatal.code = error.code;
        fatal.attempts = failures;
        throw fatal;
      }
    }
  }

  // 阶梯 1.5：上游 6.7 的恢复路径——签名 GET video_tab（换身份前先试这个）。
  for (const host of hostOrder()) {
    for (const vid of ids.slice(0, 3)) {
      try {
        const payload = await getVideoTab(vid, current, { host, timeout });
        const parsed = new Map();
        const model = await parseModel(vid, payload, timeout);
        parsed.set(vid, model.variants);
        preferredHost = { host, until: Date.now() + PREFERRED_HOST_TTL };
        markUsed(current);
        return accept(parsed);
      } catch { /* 继续试下一条 */ }
    }
  }

  // 阶梯 2：两条域名都空 → 换一个刚注册的身份再试一次（空响应是按身份判重，
  // 实测换新身份 1 秒就能取到流）。
  if (typeof rotateIdentity === 'function') {
    const next = await rotateIdentity().catch(() => null);
    if (next) {
      current = next;
      for (const host of hostOrder()) {
        try {
          return await attempt(host, next);
        } catch (error) {
          failures.push(error.message);
          if (error.code !== 'PLAYBACK_EMPTY_RESPONSE') break;
        }
      }
    }
  }

  // 阶梯 3：lq 域无签名轻请求（2026-11-01 形态），只支持单集，作为最后兜底。
  if (ids.length === 1 && (current?.ttreq || identity?.ttreq)) {
    for (const contentType of ['1004', '1']) {
      const payload = await fetchLightPayload(ids[0], current, contentType, timeout).catch(() => null);
      if (!payload?.data?.[ids[0]]?.video_model) continue;
      try {
        const { variants } = await parseModel(ids[0], payload, timeout);
        return accept(new Map([[ids[0], variants]]));
      } catch { /* 换下一组 */ }
    }
  }

  // 空响应基本就是判重：让这些集冷却一段时间，别把上游越打越紧。
  if (failures.some(text => /空响应/.test(text))) {
    const until = Date.now() + VID_COOLDOWN_MS;
    for (const vid of ids) vidCooldown.set(vid, until);
  }

  const error = new Error(failures[0] || 'App 取流失败');
  error.code = 'PLAYBACK_FAILED';
  error.attempts = failures;
  throw error;
}

/**
 * 批量取流：命中缓存的直接返回，剩下的合并成一次请求。
 * @param {string[]} vids
 * @returns {Promise<Map<string, Array>>}
 */
export async function fetchPlayVariantsBatch(vids, identity, { timeout = 20000, rotateIdentity = null, fresh = false } = {}) {
  const ids = [...new Set(vids.map(String))];
  const result = new Map();
  const missing = [];
  for (const id of ids) {
    const cached = fresh ? null : peekVariants(id);
    if (cached) result.set(id, cached);
    else {
      const until = vidCooldown.get(id) || 0;
      if (until > Date.now()) continue; // 冷却中的集先跳过，别拖累整批
      missing.push(id);
    }
  }
  if (missing.length) {
    // 上游一次最多 10 集
    for (let offset = 0; offset < missing.length; offset += BATCH_SIZE) {
      const slice = missing.slice(offset, offset + BATCH_SIZE);
      const parsed = await requestModels(slice, identity, { timeout, rotateIdentity });
      for (const [vid, variants] of parsed) result.set(vid, variants);
    }
  }
  return result;
}

export async function fetchPlayVariants(vid, identity, opts = {}) {
  const key = String(vid);
  const cached = opts.fresh ? null : peekVariants(key);
  if (cached) return { variants: cached, rawModelKeys: [] };

  // 冷却只用于避免“同一集短时间内反复打”，不再作为报错理由：
  // 调用方会换身份重试，直接放行由服务端裁决。


  const map = await requestModels([key], identity, opts);
  const variants = map.get(key);
  if (!variants) throw new Error(`App 取流未返回本集片源（${key}）`);
  return { variants, rawModelKeys: variants.rawModelKeys || [] };
}

async function parseModel(vid, payload, timeout) {
  const entry = payload?.data?.[String(vid)];
  let model = jsonBody(entry?.video_model);
  if (!model) throw new Error('App 取流未返回 video_model');

  if (!Array.isArray(model.video_list) || !model.video_list.length) {
    const fallback = typeof model.fallback_api === 'string' ? model.fallback_api : model.fallback_api?.fallback_api;
    if (!fallback) throw new Error('App 取流未返回片源地址');
    const outerResponse = await fetch(fallback, {
      headers: { 'User-Agent': PLAYBACK_UA },
      signal: AbortSignal.timeout(timeout),
    });
    const outer = await outerResponse.json();
    if (Number(outer?.Code ?? outer?.code ?? 0) !== 0) throw new Error('App 回退接口拒绝本次请求');
    model = outer?.video_info?.data;
  }
  if (!model) throw new Error('App 取流未返回片源模型');

  const list = Array.isArray(model.video_list) ? model.video_list : Object.values(model.video_list || {});
  const seed = model.key_seed ? Buffer.from(model.key_seed, 'base64') : null;
  const variants = [];

  for (const item of list) {
    if (!item) continue;
    const meta = item.video_meta || {};
    const codec = String(item.codec_type || meta.codec_type || '').toLowerCase();
    if (!isPlayableCodec(codec)) continue;
    const { width, height } = dimensions(item);
    const spade = item.spade_a || item.encrypt_info?.spade_a || '';
    const encryptFlag = item.encrypt_info?.encrypt;
    let contentKey = null;
    if (spade) {
      try { contentKey = deriveContentKey(spade); } catch { contentKey = null; }
    } else if (![false, 0, '0', 'false'].includes(encryptFlag)) {
      continue;
    }

    // main_url 只是首选地址，backup_url / backup_url_list 是同一条流的备用 CDN。
    // 早先这里取到第一条能解密的地址就 break，备用地址全被丢掉，于是 CDN 一旦
    // 回 404 整集就没得救——这正是「下载失败（HTTP 404）」只有一次机会的原因。
    const rawUrls = [item.main_url, item.backup_url, ...(Array.isArray(item.backup_url_list) ? item.backup_url_list : [])]
      .filter(value => typeof value === 'string' && value);
    const urls = [];
    for (const raw of rawUrls) {
      const resolved = resolveMediaUrl(raw, seed);
      if (resolved && !urls.includes(resolved)) urls.push(resolved);
    }
    if (!urls.length) continue;

    const url = urls[0];
    variants.push({
      vid: String(vid),
      url,
      urls,
      host: (() => { try { return new URL(url).hostname; } catch { return ''; } })(),
      codec: codec === 'bytevc1' ? 'hevc' : codec || 'unknown',
      quality: String(item.quality_desc || meta.definition || height || ''),
      width,
      height,
      bitrate: Number(meta.bitrate || meta.real_bitrate || 0) || 0,
      contentKey: contentKey ? contentKey.toString('hex') : null,
      encrypted: !!contentKey,
      shortUrl: shortUrl(url),
    });
  }

  variants.sort((a, b) => {
    const aPix = Math.min(a.width, a.height);
    const bPix = Math.min(b.width, b.height);
    return aPix - bPix || a.bitrate - b.bitrate || codecRank(b.codec) - codecRank(a.codec);
  });
  if (!variants.length) throw new Error('App 取流没有可播放片源（私有编码或无可用地址）');
  return { variants, rawModelKeys: Object.keys(model) };
}

export function pickVariant(variants, preferred = 'auto') {
  if (!variants.length) return null;
  if (preferred === 'auto') {
    return [...variants].sort((a, b) => {
      const aPix = Math.min(a.width, a.height);
      const bPix = Math.min(b.width, b.height);
      return aPix - bPix || a.bitrate - b.bitrate || codecRank(a.codec) - codecRank(b.codec);
    }).at(-1);
  }
  const target = Number(String(preferred).replace(/\D/g, '')) || 0;
  if (!target) return variants.at(-1);
  return [...variants].sort((a, b) => {
    const da = Math.abs(Math.min(a.width, a.height) - target);
    const db = Math.abs(Math.min(b.width, b.height) - target);
    return da - db;
  })[0];
}


/**
 * 通用签名 POST（六头 + branchOf 抖动），给推荐流等非取流接口复用。
 * @param {string} path 以 / 开头的接口路径
 */
export async function signedPost(path, payload, identity, { host = VIDEO_HOSTS[0], timeout = 20000 } = {}) {
  const bodyText = JSON.stringify(payload);
  const bodyBuffer = Buffer.from(bodyText, 'utf8');
  const khronos = Math.floor(Date.now() / 1000);
  const ticketBase = Date.now();
  let url = '';
  let ticket = ticketBase;
  for (let n = 0; n < 256; n++) {
    ticket = ticketBase + n;
    const query = {
      ...PLAYBACK_DEVICE,
      device_id: identity.device_id,
      iid: identity.iid,
      ts: String(khronos),
      _rticket: String(ticket),
    };
    const qs = Object.entries(query).map(([key, value]) => `${pyEncode(key)}=${pyEncode(value)}`).join('&');
    url = `https://${host}${path}?${qs}`;
    if (branchOf(url, bodyBuffer, khronos) === 0) break;
  }
  const response = await fetch(url, {
    method: 'POST',
    headers: {
      'User-Agent': PLAYBACK_UA,
      Accept: 'application/json',
      'Content-Type': 'application/json; charset=UTF-8',
      'x-ss-req-ticket': String(ticket),
      'sdk-version': '2',
      'x-xs-from-web': '0',
      ...signPlayback(url, bodyBuffer, khronos),
      'x-tt-dt': '',
      'x-tt-store-region': 'cn',
      'x-tt-store-region-src': 'did',
    },
    body: bodyText,
    signal: AbortSignal.timeout(timeout),
  });
  const text = await response.text();
  if (!response.ok) throw new Error(`接口 HTTP ${response.status}`);
  if (!text.trim()) throw new Error('接口返回空响应（上游未发货）');
  const json = JSON.parse(text);
  const code = Number(json?.Code ?? json?.code ?? 0);
  if (code !== 0) throw new Error(`接口错误 Code ${code} ${json?.Message || json?.message || ''}`.trim());
  return json;
}


/**
 * 取流诊断：注册一次身份，然后分别打 POST 与 video_tab，返回每一步的 HTTP 状态和字节数。
 * 0 字节 = 上游没发货（服务端问题），有字节但无 video_model 才是我们解析的问题。
 */
export async function diagnoseStream(vid, identity) {
  const steps = [];
  const target = String(vid);
  const postStart = Date.now();
  try {
    const request = buildPlayRequest(target, identity);
    const response = await fetch(request.url, {
      method: 'POST',
      headers: request.headers,
      body: request.body,
      signal: AbortSignal.timeout(15000),
    });
    const text = await response.text();
    let model = false;
    try { model = Boolean(JSON.parse(text)?.data?.[target]?.video_model); } catch { /* 非 JSON */ }
    steps.push({ name: 'POST /novel/player', status: response.status, bytes: text.length, model, ms: Date.now() - postStart });
  } catch (error) {
    steps.push({ name: 'POST /novel/player', status: 0, bytes: 0, error: error.message, ms: Date.now() - postStart });
  }
  const tabStart = Date.now();
  try {
    const payload = await getVideoTab(target, identity, { host: VIDEO_HOSTS[0], timeout: 15000 });
    steps.push({ name: 'GET video_tab', status: 200, bytes: 1, model: Boolean(payload?.data?.[target]?.video_model), ms: Date.now() - tabStart });
  } catch (error) {
    const empty = error.code === 'PLAYBACK_EMPTY_RESPONSE';
    steps.push({ name: 'GET video_tab', status: empty ? 200 : 0, bytes: empty ? 0 : -1, error: empty ? '' : error.message, ms: Date.now() - tabStart });
  }
  return { vid: target, deviceId: identity?.device_id || '', ok: steps.some(step => step.model), steps };
}
