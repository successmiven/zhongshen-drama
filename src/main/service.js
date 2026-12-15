import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { once } from 'node:events';
import { Readable } from 'node:stream';
import { registerDevice } from './core/device.js';
import { fetchPlayVariants, fetchPlayVariantsBatch, pickVariant, lastPlaybackDiagnostics, getAppVersion } from './core/app-api.js';
import { fetchWebPlayVariant } from './web-api.js';
import { decryptCencMp4, readMp4Duration } from './core/mp4.js';
import { fetchFallbackPlayInfo } from './web-api.js';
import { ensureIdentity as ensureDanmakuIdentity, fetchDanmaku } from './core/danmaku.js';
import { buildAss, dedupeDanmaku } from './core/ass.js';
import { mergeEpisodes, transcodeForPlayback, resolveTools, probeTool, probe } from './ffmpeg.js';

const DL_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36';
const DOWNLOAD_TIMEOUT = 600000;

// 短剧单集正常 40~170 秒。低于这个值只可能是「10 秒预告片」或分片截断，
// 无论页面/接口怎么说都不该当成缓存成功——0.2.7 就是把 10 秒预告片
// 当正片存了下来，用户看到的现象是「偶尔成功但只有 10 秒」。
const MIN_EPISODE_SECONDS = 20;
// 取流接口被服务端限流时，整季队列会逐集空转（每集 3 次重试）。
// 连续失败到阈值后短路一段时间，让任务立刻失败并给出可操作的提示。
const STREAM_FAIL_THRESHOLD = 3;
const STREAM_COOLDOWN_MS = 60 * 1000;
// 这些状态码代表「这条直链已经被服务端判死」（签名过期/无权限），
// 重试同一条地址没意义，只能换备用 CDN 或重新取流。
const HARD_DEAD_STATUS = new Set([401, 403, 410]);
// 值得重新取流的状态：鉴权/过期，以及 404。404 也在这里，是因为实测
// volc-dcdn 对同一个 URL 会随机回 404 / 206（约五五开），换一套地址
// 比死磕一条更靠谱。
const RE_RESOLVE_STATUS = new Set([401, 403, 404, 410, 429]);
// 探测/下载时同一条地址最多试几次：CDN 抖动靠次数压下去（4 次后失败率 <10%）。
const URL_ATTEMPTS = 4;
// 上游限流类失败是「等一会儿就好」，队列任务自动退避重排，不需要用户点继续。
const AUTO_RETRY_LIMIT = 8;
const AUTO_RETRY_BASE_MS = 30 * 1000;
const AUTO_RETRY_MAX_MS = 300 * 1000;

/** 判断一次失败是不是「上游忙（限流/判重/未发货）」，这类失败稍后重试就能过。 */
function isUpstreamBusy(error) {
  if (!error) return false;
  if (error.code === 'PLAYBACK_THROTTLED') return true;
  return /空响应|判重|限流|未发货|60 秒后会自动恢复/.test(String(error.message || ''));
}

const clamp = (value, min, max) => Math.max(min, Math.min(max, Number(value) || min));
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

function hostOf(url) {
  try { return new URL(url).hostname; } catch { return '未知主机'; }
}

function statusOf(error) {
  if (Number(error?.status)) return Number(error.status);
  const match = /HTTP\s+(\d{3})/i.exec(String(error?.message || ''));
  return match ? Number(match[1]) : 0;
}

// 服务器明确判死（签名过期/无权限）：不要重试同一条地址。
function isLinkDead(error) {
  return HARD_DEAD_STATUS.has(statusOf(error));
}

// 值不值得重新取流：4xx 鉴权/过期或 5xx，说明这条地址本身该换了。
function needsFreshLink(error) {
  const status = statusOf(error);
  if (!status) return false;
  return RE_RESOLVE_STATUS.has(status) || status >= 500;
}

// 媒体下载的请求头：App CDN 与官网 CDN 的偏好不同。
// 官网直链要 Referer；App CDN 带 Referer 反而 403（实测），所以按主机分开。
// Accept-Encoding 固定 identity：视频是二进制，别让中间层改字节数。
function mediaHeaders(variant) {
  const host = variant?.host || hostOf(variant?.url);
  const headers = { 'User-Agent': DL_UA, Accept: '*/*', 'Accept-Encoding': 'identity' };
  if (/hongguoduanju\.com$/i.test(host)) headers.Referer = 'https://hongguoduanju.com/';
  return headers;
}

function safeName(value) {
  return String(value || '未命名')
    .replace(/[<>:"/\\|?*\u0000-\u001f]/g, ' ')
    .replace(/\s+/g, ' ')
    .replace(/[. ]+$/g, '')
    .slice(0, 80) || '未命名';
}

function parseContentRange(value) {
  const match = /bytes\s+(\d+)-(\d+)\/(\d+|\*)/i.exec(value || '');
  if (!match) return null;
  return { start: Number(match[1]), end: Number(match[2]), total: match[3] === '*' ? 0 : Number(match[3]) };
}

async function fileSize(file) {
  try {
    const stat = await fsp.stat(file);
    return stat.size;
  } catch {
    return 0;
  }
}

async function readJson(file) {
  try { return JSON.parse(await fsp.readFile(file, 'utf8')); } catch { return null; }
}

async function probeSource(url, headers, signal) {
  let lastError = null;
  for (let attempt = 1; attempt <= URL_ATTEMPTS; attempt++) {
    const response = await fetch(url, {
      headers: { ...headers, Range: 'bytes=0-0' },
      signal: signal || AbortSignal.timeout(30000),
    });
    if (response.ok || response.status === 206) {
      const range = parseContentRange(response.headers.get('content-range'));
      const length = Number(response.headers.get('content-length')) || 0;
      response.body?.cancel().catch(() => {});
      if (response.status === 206 && range?.total) return { total: range.total, ranged: true };
      return { total: length, ranged: false };
    }
    const status = response.status;
    response.body?.cancel().catch(() => {});
    const error = new Error(`下载失败（HTTP ${status}）`);
    error.status = status;
    lastError = error;
    // 404 在本 CDN 上是随机抖动，重试同一条地址往往就好了；403/410 才是真死。
    if (isLinkDead(error) || attempt === URL_ATTEMPTS) throw error;
    if (signal?.aborted) throw error;
    await delay(180 * attempt);
  }
  throw lastError || new Error('片源探测失败');
}

function matchSpec(variants, spec) {
  if (!spec) return null;
  const same = variants.filter(item => item.width === spec.width && item.height === spec.height);
  if (!same.length) return null;
  return same.find(item => item.codec === spec.codec) || same[0];
}

function segmentPlan(total, count) {
  const size = Math.ceil(total / count);
  const segments = [];
  for (let start = 0; start < total; start += size) {
    segments.push({ start, end: Math.min(total - 1, start + size - 1), file: null });
  }
  return segments;
}

async function downloadSegment(url, headers, segment, file, initial, signal, onData) {
  const handle = fs.createWriteStream(file, { flags: 'a' });
  let offset = segment.start + initial;
  let attempts = 0;
  try {
    while (offset <= segment.end) {
      try {
        const response = await fetch(url, {
          headers: { ...headers, Range: `bytes=${offset}-${segment.end}` },
          signal: signal || AbortSignal.timeout(DOWNLOAD_TIMEOUT),
        });
        if (response.status === 416) return;
        if (!response.ok || !response.body) {
          const status = response.status;
          const error = new Error(`下载失败（HTTP ${status}）`);
          error.status = status;
          throw error;
        }
        for await (const chunk of Readable.fromWeb(response.body)) {
          const room = segment.end - offset + 1;
          const data = chunk.length > room ? chunk.subarray(0, room) : chunk;
          if (!handle.write(data)) await once(handle, 'drain');
          offset += data.length;
          onData(data.length);
          if (offset > segment.end) break;
        }
        attempts = 0;
      } catch (error) {
        if (signal?.aborted) throw error;
        // 直链已死就不要再重试同一条分片，交给上层换源。
        if (isLinkDead(error)) throw error;
        if (++attempts > 4) throw error;
        await delay(400 * attempts);
      }
    }
  } finally {
    handle.end();
    await new Promise(resolve => {
      handle.once('finish', resolve);
      handle.once('close', resolve);
    });
  }
}

async function concatenate(files, target) {
  await fsp.rm(target, { force: true });
  const sink = fs.createWriteStream(target);
  try {
    for (const file of files) {
      await new Promise((resolve, reject) => {
        const source = fs.createReadStream(file);
        source.once('error', reject);
        source.once('end', resolve);
        source.pipe(sink, { end: false });
      });
    }
    sink.end();
    await once(sink, 'finish');
  } catch (error) {
    sink.destroy();
    throw error;
  }
}

export class Service {
  constructor(store, { defaultDownloadDir, emit }) {
    this.store = store;
    this.defaultDownloadDir = defaultDownloadDir;
    this.emit = emit || (() => {});
    this.identityPromise = null;
    this.lastIdentityRotate = 0;
    this.inflight = new Map();
    this.controllers = new Map();
    this.running = 0;
    this.mergeJobs = new Map();
    this.lastEmit = 0;
    this.specCache = new Map();
    this.specClaims = new Map();
    this.streamFailures = 0;
    this.streamCooldownUntil = 0;
    this.pumpTimer = null;
  }

  get previewFallback() {
    return this.store.settings.previewFallback === true;
  }

  noteStreamSuccess() {
    this.streamFailures = 0;
    this.streamCooldownUntil = 0;
  }

  noteStreamFailure() {
    this.streamFailures += 1;
    if (this.streamFailures >= STREAM_FAIL_THRESHOLD) {
      this.streamCooldownUntil = Date.now() + STREAM_COOLDOWN_MS;
    }
  }

  get downloadRoot() {
    return this.store.settings.downloadDir || this.defaultDownloadDir;
  }

  get threads() {
    return clamp(this.store.settings.threads, 1, 8);
  }

  get concurrency() {
    return clamp(this.store.settings.concurrency, 1, 6);
  }

  async ensureIdentity(force = false) {
    if (!force && this.store.identity?.device_id && this.store.identity?.iid && this.store.identity?.ttreq) return this.store.identity;
    if (!this.identityPromise) {
      this.identityPromise = registerDevice()
        .then(identity => {
          this.store.identity = identity;
          this.store.save();
          return identity;
        })
        .finally(() => { this.identityPromise = null; });
    }
    return this.identityPromise;
  }

  seriesDir(series) {
    return path.join(this.downloadRoot, `${safeName(series.title)}_${series.seriesId}`);
  }

  episodeFile(series, index) {
    return path.join(this.seriesDir(series), `${String(index).padStart(4, '0')}.mp4`);
  }

  metaFile(series, index) {
    return path.join(this.seriesDir(series), `${String(index).padStart(4, '0')}.json`);
  }

  danmakuFile(series, index) {
    return path.join(this.seriesDir(series), `${String(index).padStart(4, '0')}.danmaku.json`);
  }

  assFile(series, index) {
    return path.join(this.seriesDir(series), `${String(index).padStart(4, '0')}.ass`);
  }

  coverFile(series) {
    const dir = this.seriesDir(series);
    for (const ext of ['jpg', 'png', 'webp']) {
      const file = path.join(dir, `cover.${ext}`);
      if (fs.existsSync(file)) return file;
    }
    return path.join(dir, 'cover.jpg');
  }

  async localEpisode(series, index) {
    const file = this.episodeFile(series, index);
    try {
      const stat = await fsp.stat(file);
      if (!stat.size) return null;
      let meta = {};
      try { meta = JSON.parse(await fsp.readFile(this.metaFile(series, index), 'utf8')); } catch {}
      return { path: file, size: stat.size, ...meta };
    } catch {
      return null;
    }
  }

  localCover(series) {
    try {
      const file = this.coverFile(series);
      return fs.statSync(file).size ? file : '';
    } catch {
      return '';
    }
  }

  async ensureCover(series) {
    const existing = this.coverFile(series);
    if (await fileSize(existing)) return existing;
    if (!series.cover) return null;
    try {
      const response = await fetch(series.cover, {
        headers: { 'User-Agent': DL_UA, Referer: 'https://hongguoduanju.com/' },
        signal: AbortSignal.timeout(20000),
      });
      if (!response.ok) return null;
      const type = response.headers.get('content-type') || '';
      const ext = /png/i.test(type) ? 'png' : /webp/i.test(type) ? 'webp' : 'jpg';
      const target = path.join(this.seriesDir(series), `cover.${ext}`);
      const buffer = Buffer.from(await response.arrayBuffer());
      if (!buffer.length) return null;
      await fsp.mkdir(this.seriesDir(series), { recursive: true });
      await fsp.writeFile(target, buffer);
      return target;
    } catch {
      return null;
    }
  }

  saveDanmakuIdentity(identity) {
    this.store.data.danmakuIdentity = identity;
    this.store.save();
  }

  async ensureDanmaku(series, episode, { force = false } = {}) {
    const file = this.danmakuFile(series, episode.index);
    if (!force) {
      const cached = await readJson(file);
      if (cached && Array.isArray(cached.items)) return { path: file, ...cached, items: dedupeDanmaku(cached.items) };
    }
    const saved = this.store.data.danmakuIdentity;
    const identity = ensureDanmakuIdentity(saved);
    if (identity.deviceId !== saved?.deviceId || identity.installId !== saved?.installId) {
      this.saveDanmakuIdentity(identity);
    }
    const result = await fetchDanmaku({ seriesId: series.seriesId, vid: episode.vid, identity });
    if (!result.ok && !result.items.length) {
      return { path: '', items: [], total: 0, error: result.error || '弹幕获取失败' };
    }
    const payload = {
      seriesId: String(series.seriesId),
      index: episode.index,
      vid: String(episode.vid),
      total: result.total,
      truncated: !!result.truncated,
      error: result.error || '',
      fetchedAt: Date.now(),
      items: result.items,
    };
    await fsp.mkdir(this.seriesDir(series), { recursive: true });
    await fsp.writeFile(file, JSON.stringify(payload));
    return { path: file, ...payload };
  }

  async writeEpisodeAss(series, episode, items) {
    if (!Array.isArray(items) || !items.length) return '';
    const meta = (await readJson(this.metaFile(series, episode.index))) || {};
    const text = buildAss(items, {
      width: Number(meta.width) || 1080,
      height: Number(meta.height) || 1920,
      title: `${series.title} 第${episode.index}集`,
    });
    const file = this.assFile(series, episode.index);
    await fsp.mkdir(this.seriesDir(series), { recursive: true });
    await fsp.writeFile(file, text);
    return file;
  }

  async getDanmaku(series, episode) {
    try {
      const result = await this.ensureDanmaku(series, episode);
      if (result.items?.length) {
        await this.writeEpisodeAss(series, episode, result.items).catch(() => '');
      }
      return result;
    } catch (error) {
      return { path: '', items: [], total: 0, error: error.message || '弹幕获取失败' };
    }
  }

  /**
   * 换一个新的注册身份，但限制频率。
   *
   * 实测（2026-11-02）：空响应是**按身份**判重——同一身份连打同一集很快就全空，
   * 而换一个刚注册的身份立刻就能取到流（1 秒返回 5 档）。所以空响应时必须换身份，
   * 只是别每个请求都去注册：同一身份 15 秒内最多换一次。
   */
  async rotateIdentityThrottled() {
    const now = Date.now();
    // 播放身份按“一次性”用：不再做时间防抖，只保留每小时上限。
    // 设备注册有配额，但也不能把自己卡死：原先每小时 10 个的上限会让
    // 「播着播着就取不到流、只能重启」反复出现。按每 20 集消耗 1 个身份算，
    // 每小时 60 个足够整季下载，同时仍保留一个防打爆的天花板。
    this.identityRotations = (this.identityRotations || []).filter(at => now - at < 60 * 60 * 1000);
    if (this.identityRotations.length >= 60) return null;
    this.lastIdentityRotate = now;
    this.identityRotations.push(now);
    return this.ensureIdentity(true).catch(() => null);
  }

  /**
   * 冷却结束就把熔断计数清零（半开）。
   *
   * 少了这一步，恢复后的第一次失败会立刻重新熔断，表现出来就是
   * 「一直不行，只有重启才好」——重启恰好把内存里的计数清掉了。
   */
  maybeResetBreaker() {
    if (this.streamCooldownUntil && Date.now() >= this.streamCooldownUntil) {
      this.streamCooldownUntil = 0;
      this.streamFailures = 0;
      return true;
    }
    return false;
  }

  async resolveStream(series, vid, quality = 'auto', spec = null, {
    allowPreview = this.previewFallback, fresh = false, waitForQuota = false, neighbours = [],
  } = {}) {
    // 播放身份一次性：先用旧身份打两次失败后，再换新身份也会被按 IP 惩罚。
    // 所以每次取流直接拿一个刚注册的身份（注册约 0.3~0.7 秒，批量取流会摊薄）。
    // 新版令牌分集（v1_…）：App 模型接口只回 code 0 + 空 data，改走官网公开兜底接口拿整集 MP4。
    if (!/^\d+$/.test(String(vid))) {
      const fallback = await fetchFallbackPlayInfo(vid).catch(() => null);
      if (fallback) {
        this.noteStreamSuccess();
        return fallback;
      }
      const error = new Error('该剧新分集在官网也没有公开片源（可能限免结束），暂时无法播放');
      error.code = 'TOKEN_VID_UNAVAILABLE';
      throw error;
    }
    let identity = await this.ensureIdentity(true).catch(() => null);
    if (!identity) identity = await this.ensureIdentity();
    let lastError = null;
    // 冷却结束后必须把失败计数清零（半开），否则恢复后的第一次失败会立刻
    // 重新熔断——表现出来就是「一直不行，只有重启才好」。
    this.maybeResetBreaker();
    // 熔断：服务端按设备/IP 限流时，整季队列会让每一集都白跑多次重试。
    // 熔断期内直接失败，错误信息里给出可操作的等待时间。
    const cooling = Date.now() < this.streamCooldownUntil;

    if (!cooling) {
      // 只重试 2 次：请求内部已经走过「批量/单集 → 两条域名 → 换身份」整条阶梯。
      let quotaWaits = 0;
      let identityRotations = 0;
      for (let attempt = 1; attempt <= 2; attempt++) {
        try {
          // 上一轮可能已经换过身份（rotateIdentity 会写回 store），这里跟着刷新。
          identity = this.store.identity || identity;
          const options = { rotateIdentity: () => this.rotateIdentityThrottled(), fresh };
          let variants = null;
          // 队列下载时顺带把后面几集一起取了：上游对每个身份只放行约 2 次取流，
          // 但一次请求能带 10 集，批量能把整季的取流次数压缩一个数量级。
          if (neighbours.length && !fresh) {
            const batch = await fetchPlayVariantsBatch([vid, ...neighbours], identity, options).catch(() => null);
            if (batch?.has(vid)) variants = batch.get(vid);
          }
          if (!variants) {
            const result = await fetchPlayVariants(vid, identity, options);
            variants = result.variants;
          }
          const matched = spec ? matchSpec(variants, spec) : null;
          const picked = matched || pickVariant(variants, quality);
          if (!picked) throw new Error('本集没有可用片源');
          this.noteStreamSuccess();
          return picked;
        } catch (error) {
          lastError = error;
          // 任何“空响应/判重”失败都当作身份问题：立刻换身份重试（最多 3 次），
          // 不做“等 N 秒”的本地退避——重启能好，说明换身份就是解药。
          const throttled = error.code === 'PLAYBACK_THROTTLED' || /空响应|判重|未发货/.test(String(error.message || ''));
          if (throttled && identityRotations < 3) {
            identityRotations += 1;
            const next = await this.rotateIdentityThrottled().catch(() => null);
            if (next) {
              identity = next;
              await new Promise(resolve => setTimeout(resolve, 150));
              attempt -= 1;
              continue;
            }
            await new Promise(resolve => setTimeout(resolve, 400));
            attempt -= 1;
            continue;
          }
          // 队列下载（非交互）碰到身份配额用尽时，直接等到窗口过去再试一次，
          // 而不是把整季任务全标失败——上游对每个身份只放行 2 次取流。
          if (error.code === 'PLAYBACK_THROTTLED' && waitForQuota && quotaWaits < 4) {
            quotaWaits += 1;
            const wait = Math.min(Number(error.waitMs) || 60000, 180000);
            await new Promise(resolve => setTimeout(resolve, wait));
            attempt -= 1;
            continue;
          }
          if (attempt === 2) break;
          await new Promise(resolve => setTimeout(resolve, 2500));
        }
      }
      this.noteStreamFailure();
  }

  // 官方公开兜底：App 模型接口没发货（空 body / 只有私有编码）时，
  // 官网这个接口仍给整集明文 MP4（实测 8MB 级、无 CENC），可直接播。
  const publicFallback = await fetchFallbackPlayInfo(vid).catch(() => null);
  if (publicFallback) {
    this.noteStreamSuccess();
    return publicFallback;
    }

    // 官网公开源只有 10 秒预告片（见 web-api.js 注释）：默认绝不拿它当正片，
    // 只有用户显式打开「预告片兜底」时才返回，并由调用方标注 preview。
    if (allowPreview) {
      const web = await fetchWebPlayVariant(series.seriesId, vid).catch(() => null);
      if (web) return web;
    }

    let hint = '';
    try {
      const merged = fs.readdirSync(this.seriesDir(series)).find(name => /_合集_\d+集\.mp4$/i.test(name));
      if (merged) hint = `；可先播放已合并的 ${merged}`;
    } catch { /* 目录不可读时忽略提示 */ }

    const loginHint = this.store.data?.account?.cookie ? '' : '（未登录：匿名身份已无法取流，请在设置里扫码登录）';
    const diag = lastPlaybackDiagnostics();
    const diagText = diag ? `［诊断 v${getAppVersion()} HTTP ${diag.status} / ${diag.bytes}B］` : '';
    if (cooling) {
      const wait = Math.max(1, Math.ceil((this.streamCooldownUntil - Date.now()) / 1000));
      throw new Error(`上游取流接口正在停发${loginHint}（服务端按 IP/批次控制，非本地问题），${wait} 秒后自动再试；可在设置里点「取流诊断」确认是否恢复。已缓存的集数可直接播放${hint}`);
    }
    throw new Error(`${diagText}红果取流接口暂不可用${loginHint}（${lastError?.message || '未知异常'}）。上游这台机器/这条线路暂时不发货，可在设置里点「取流诊断」确认；已缓存的集数不受影响${hint}`);
  }

  seriesMetaFile(series) {
    return path.join(this.seriesDir(series), 'series.json');
  }

  async seriesSpec(series) {
    const id = String(series.seriesId);
    if (this.specCache.has(id)) return this.specCache.get(id);
    const data = await readJson(this.seriesMetaFile(series));
    let spec = data?.spec || null;
    if (!spec) {
      for (const index of [1, 2, 3]) {
        const meta = await readJson(this.metaFile(series, index));
        if (meta?.sig && meta.codec && meta.width && !meta.preview) {
          spec = { sig: meta.sig, codec: meta.codec, width: meta.width, height: meta.height, quality: meta.quality };
          break;
        }
      }
    }
    this.specCache.set(id, spec);
    return spec;
  }

  async saveSeriesSpec(series, variant) {
    const spec = {
      sig: `${variant.codec}|${variant.width}x${variant.height}|${variant.quality}`,
      codec: variant.codec,
      width: variant.width,
      height: variant.height,
      quality: variant.quality,
    };
    const file = this.seriesMetaFile(series);
    const current = (await readJson(file)) || {};
    await fsp.writeFile(file, JSON.stringify({
      ...current,
      seriesId: String(series.seriesId),
      title: series.title,
      cover: series.cover || '',
      total: series.total || 0,
      spec,
      updatedAt: Date.now(),
    }, null, 2));
    this.specCache.set(String(series.seriesId), spec);
    return spec;
  }

  // 同一部剧固定同一档片源规格：首集确定 spec 后，后续集优先匹配它，
  // 这样合并时可以直接 -c copy，不需要逐集探测或重编码。
  async resolveForSeries(series, vid, quality, options = {}) {
    const id = String(series.seriesId);
    const known = await this.seriesSpec(series);
    if (known) return this.resolveStream(series, vid, quality, known, options);

    const pending = this.specClaims.get(id);
    if (pending) {
      const claimed = await pending.catch(() => null);
      return this.resolveStream(series, vid, quality, claimed, options);
    }
    let release;
    const claim = new Promise(resolve => { release = resolve; });
    this.specClaims.set(id, claim);
    try {
      const picked = await this.resolveStream(series, vid, quality, null, options);
      const spec = picked.fallback || picked.preview ? null : await this.saveSeriesSpec(series, picked).catch(() => null);
      release(spec);
      return picked;
    } catch (error) {
      release(null);
      throw error;
    } finally {
      this.specClaims.delete(id);
    }
  }

  async prepareEpisode({ series, episode, quality = 'auto', force = false, neighbours = [] }, onProgress = () => {}) {
    const key = `${series.seriesId}:${episode.index}`;
    if (this.inflight.has(key)) return this.inflight.get(key);
    const job = this.downloadEpisode({ series, episode, quality, force, neighbours }, onProgress)
      .finally(() => this.inflight.delete(key));
    this.inflight.set(key, job);
    return job;
  }

  async downloadEpisode({
    series, episode, quality = 'auto', force = false, signal, waitForQuota = false, neighbours = [],
  }, onProgress = () => {}) {
    const dir = this.seriesDir(series);
    await fsp.mkdir(dir, { recursive: true });
    const finalPath = this.episodeFile(series, episode.index);
    const metaPath = this.metaFile(series, episode.index);
    if (!force) {
      const existing = await this.localEpisode(series, episode.index);
      if (existing) {
        this.ensureCover(series).catch(() => {});
        this.ensureDanmaku(series, episode)
          .then(result => this.writeEpisodeAss(series, episode, result?.items))
          .catch(() => {});
        return existing;
      }
    }

    onProgress({ phase: 'resolve', progress: 0 });
    const options = { allowPreview: this.previewFallback, waitForQuota, neighbours };
    let variant = await this.resolveForSeries(series, episode.vid, quality, options);
    if (variant.preview && !this.previewFallback) {
      throw new Error('官网只有 10 秒预告片，已跳过（可在设置里开启「预告片兜底」）');
    }
    onProgress({
      phase: 'download', progress: 0,
      quality: variant.quality, codec: variant.codec, preview: !!variant.preview,
    });

    const partPath = `${finalPath}.part`;
    try {
      await this.downloadSource(variant, partPath, { onProgress, signal });
    } catch (error) {
      // 直链失效（CDN 回 404/403/410）：取流结果是带时效的，重新要一套地址再下一次。
      // 这条链路以前完全缺失，所以一次 404 就等于整集失败。
      if (signal?.aborted || !needsFreshLink(error)) throw error;
      await this.clearPartial(partPath);
      onProgress({ phase: 'resolve', progress: 0, note: '直链失效，重新取流' });
      variant = await this.resolveForSeries(series, episode.vid, quality, { ...options, fresh: true });
      await this.downloadSource(variant, partPath, { onProgress, signal });
    }

    // 时长校验：把「10 秒预告片」和「分片截断」挡在正式缓存之外。
    // 0.2.7 缺失这一步，才会出现「下载成功但只有 10 秒」还进了剧库和合集。
    const probedDuration = await this.probePartDuration(partPath);
    if (!variant.preview && probedDuration > 0 && probedDuration < MIN_EPISODE_SECONDS) {
      await this.clearPartial(partPath);
      throw new Error(`片源只有 ${probedDuration.toFixed(1)} 秒（疑似预告片或分片截断），已丢弃，稍后重试`);
    }

    onProgress({ phase: 'decrypt', progress: 0 });
    if (variant.contentKey) {
      const encrypted = await fsp.readFile(partPath);
      const plain = decryptCencMp4(encrypted, Buffer.from(variant.contentKey, 'hex'));
      await fsp.writeFile(finalPath, plain);
      await fsp.unlink(partPath).catch(() => {});
    } else {
      await fsp.rename(partPath, finalPath);
    }

    const duration = await readMp4Duration(finalPath).catch(() => 0) || probedDuration;
    const meta = {
      vid: episode.vid,
      index: episode.index,
      quality: variant.quality,
      codec: variant.codec,
      width: variant.width,
      height: variant.height,
      encrypted: !!variant.contentKey,
      duration,
      sig: `${variant.codec}|${variant.width}x${variant.height}|${variant.quality}`,
      downloadedAt: Date.now(),
    };
    if (variant.preview) {
      meta.preview = true;
      meta.previewSeconds = variant.previewSeconds || duration;
    }
    await fsp.writeFile(metaPath, JSON.stringify(meta, null, 2));

    await this.ensureCover(series).catch(() => {});
    const danmaku = await this.ensureDanmaku(series, episode).catch(() => null);
    if (danmaku?.items?.length) {
      await this.writeEpisodeAss(series, episode, danmaku.items).catch(() => '');
    }
    onProgress({ phase: 'done', progress: 1 });
    return { path: finalPath, ...meta };
  }

  // moov 里的 mvhd 是明文，加密片也能直接读；读不到再退回 ffprobe。
  async probePartDuration(file) {
    const fromBox = await readMp4Duration(file).catch(() => 0);
    if (fromBox > 0) return fromBox;
    try {
      const info = await probe(file, this.store.settings);
      return Number(info?.format?.duration) || 0;
    } catch {
      return 0;
    }
  }

  async clearPartial(partPath) {
    await fsp.rm(partPath, { force: true }).catch(() => {});
    await fsp.rm(`${partPath}.meta`, { force: true }).catch(() => {});
    for (let i = 0; i < 8; i++) await fsp.rm(`${partPath}.seg${i}`, { force: true }).catch(() => {});
  }

  async downloadSource(variant, partPath, { onProgress, signal }) {
    const urls = Array.isArray(variant?.urls) && variant.urls.length
      ? variant.urls
      : [variant?.url].filter(Boolean);
    if (!urls.length) throw new Error('没有可下载的片源地址');
    await fsp.mkdir(path.dirname(partPath), { recursive: true });
    const headers = mediaHeaders(variant);
    const failures = [];

    for (const url of urls) {
      let info;
      try {
        info = await probeSource(url, headers, signal);
      } catch (error) {
        if (signal?.aborted) throw error;
        failures.push(`${hostOf(url)} ${error.message}`);
        if (needsFreshLink(error)) await this.clearPartial(partPath);
        continue;
      }
      try {
        await this.transfer(url, headers, partPath, info, { onProgress, signal });
        return;
      } catch (error) {
        if (signal?.aborted) throw error;
        failures.push(`${hostOf(url)} ${error.message}`);
        if (needsFreshLink(error) || error.incomplete) await this.clearPartial(partPath);
      }
    }
    throw new Error(`下载失败：${failures.join('；')}`);
  }

  async transfer(url, headers, partPath, info, { onProgress, signal }) {
    if (info.ranged && info.total > 0 && this.threads > 1) {
      try {
        await this.downloadSegmented(url, headers, partPath, info.total, this.threads, { onProgress, signal });
        return;
      } catch (error) {
        if (signal?.aborted || needsFreshLink(error)) throw error;
        // 分片通道异常（CDN 不认分段/中途断流）：清掉分片，改用单流续传兜底。
        await this.clearPartial(partPath);
      }
    }
    await this.downloadStream(url, headers, partPath, info.total, { onProgress, signal });
  }

  async downloadSegmented(url, headers, partPath, total, threads, { onProgress, signal }) {
    const metaPath = `${partPath}.meta`;
    let meta = await readJson(metaPath);
    if (!meta || meta.total !== total || meta.threads !== threads) {
      meta = { total, threads };
      await fsp.writeFile(metaPath, JSON.stringify(meta));
      for (let i = 0; i < 8; i++) await fsp.rm(`${partPath}.seg${i}`, { force: true });
    }
    const plan = segmentPlan(total, threads);
    const files = plan.map((_, index) => `${partPath}.seg${index}`);

    const sizes = [];
    for (let i = 0; i < plan.length; i++) {
      const expected = plan[i].end - plan[i].start + 1;
      let size = await fileSize(files[i]);
      if (size > expected) {
        await fsp.truncate(files[i], expected);
        size = expected;
      }
      sizes[i] = size;
    }

    let received = sizes.reduce((sum, value) => sum + value, 0);
    if (total && received >= total) {
      await concatenate(files, partPath);
      await this.cleanChunks(metaPath, files);
      onProgress({ received: total, total, progress: 1 });
      return;
    }
    onProgress({ received, total, progress: Math.min(1, received / total) });

    let lastTick = 0;
    const onData = amount => {
      received += amount;
      const now = Date.now();
      if (now - lastTick < 200) return;
      lastTick = now;
      onProgress({ received, total, progress: Math.min(1, received / total) });
    };

    await Promise.all(plan.map((segment, index) => (
      downloadSegment(url, headers, segment, files[index], sizes[index], signal, onData)
    )));

    await concatenate(files, partPath);
    await this.cleanChunks(metaPath, files);
    const size = await fileSize(partPath);
    if (total && size !== total) {
      const error = new Error(`分片拼接后体积不符（${size}/${total} 字节）`);
      error.incomplete = true;
      throw error;
    }
    onProgress({ received: total, total, progress: 1 });
  }

  async cleanChunks(metaPath, files) {
    await fsp.rm(metaPath, { force: true }).catch(() => {});
    for (const file of files) await fsp.rm(file, { force: true }).catch(() => {});
  }

  async downloadStream(url, headers, partPath, declaredTotal, { onProgress, signal }) {
    let attempts = 0;
    for (;;) {
      try {
        await this.streamOnce(url, headers, partPath, declaredTotal, { onProgress, signal });
        return;
      } catch (error) {
        if (signal?.aborted || isLinkDead(error)) throw error;
        if (++attempts > 2) throw error;
        await delay(600 * attempts);
      }
    }
  }

  async streamOnce(url, headers, partPath, declaredTotal, { onProgress, signal }) {
    let start = await fileSize(partPath);
    if (declaredTotal && start >= declaredTotal) {
      onProgress({ received: start, total: declaredTotal, progress: 1 });
      return;
    }
    const requestHeaders = { ...headers };
    if (start > 0) requestHeaders.Range = `bytes=${start}-`;
    const response = await fetch(url, { headers: requestHeaders, signal: signal || AbortSignal.timeout(DOWNLOAD_TIMEOUT) });
    if (response.status === 416) {
      response.body?.cancel().catch(() => {});
      onProgress({ received: start, total: start, progress: 1 });
      return;
    }
    if (!response.ok || !response.body) {
      const status = response.status;
      const error = new Error(`下载失败（HTTP ${status}）`);
      error.status = status;
      throw error;
    }
    if (response.status === 200 && start > 0) {
      start = 0;
      await fsp.rm(partPath, { force: true });
    }
    const length = Number(response.headers.get('content-length')) || 0;
    const total = declaredTotal || start + length;
    let received = start;
    const sink = fs.createWriteStream(partPath, { flags: start > 0 ? 'a' : 'w' });
    try {
      let lastTick = 0;
      for await (const chunk of Readable.fromWeb(response.body)) {
        if (!sink.write(chunk)) await once(sink, 'drain');
        received += chunk.length;
        const now = Date.now();
        if (now - lastTick >= 200) {
          lastTick = now;
          onProgress({ received, total, progress: total ? Math.min(1, received / total) : 0 });
        }
      }
      sink.end();
      await once(sink, 'finish');
    } catch (error) {
      sink.destroy();
      throw error;
    }
    if (total && received < total) {
      const error = new Error(`下载中断（${received}/${total} 字节）`);
      error.incomplete = true;
      throw error;
    }
    onProgress({ received, total: total || received, progress: 1 });
  }

  async ensurePlayable({ series, episode }, canPlayHevc) {
    const local = await this.localEpisode(series, episode.index);
    if (!local) throw new Error('本集尚未缓存，请先下载');
    const needsTranscode = local.codec === 'hevc' && !canPlayHevc;
    if (!needsTranscode) return { ...local, transcoded: false };
    const output = local.path.replace(/\.mp4$/i, '.h264.mp4');
    try {
      const stat = await fsp.stat(output);
      if (stat.size > 0) return { ...local, path: output, transcoded: true };
    } catch {}
    await transcodeForPlayback(local.path, output, { settings: this.store.settings });
    return { ...local, path: output, transcoded: true };
  }

  enqueue(series, episodes) {
    const tasks = this.store.tasks;
    const added = [];
    for (const episode of episodes) {
      const exists = tasks.find(task => task.seriesId === series.seriesId
        && task.index === episode.index
        && ['queued', 'running', 'paused', 'done'].includes(task.status));
      if (exists) continue;
      const task = {
        id: `${series.seriesId}-${episode.index}-${Date.now()}-${Math.random().toString(16).slice(2, 6)}`,
        seriesId: series.seriesId,
        title: series.title,
        cover: series.cover,
        index: episode.index,
        total: series.total,
        vid: episode.vid,
        status: 'queued',
        progress: 0,
        received: 0,
        totalBytes: 0,
        quality: '',
        error: '',
        path: '',
        createdAt: Date.now(),
      };
      tasks.push(task);
      added.push(task);
    }
    this.store.save();
    this.emitTasks(true);
    this.pump();
    return added;
  }

  publicTasks() {
    return this.store.tasks.map(task => ({ ...task }));
  }

  emitTasks(force = false) {
    const now = Date.now();
    if (!force && now - this.lastEmit < 250) return;
    this.lastEmit = now;
    this.emit('download:update', this.publicTasks());
  }

  async pump() {
    if (this.pumpTimer) {
      clearTimeout(this.pumpTimer);
      this.pumpTimer = null;
    }
    const now = Date.now();
    const limit = this.concurrency;
    let nextWake = 0;

    while (this.running < limit) {
      // 排队中带 retryAt 的任务是「上游限流，等一会儿自动重试」，到点前不占并发位。
      const task = this.store.tasks.find(item => item.status === 'queued' && (!item.retryAt || item.retryAt <= now));
      if (!task) {
        const waiting = this.store.tasks
          .filter(item => item.status === 'queued' && item.retryAt > now)
          .map(item => item.retryAt);
        if (waiting.length) nextWake = Math.min(...waiting);
        break;
      }
      task.status = 'running';
      task.error = '';
      this.running++;
      this.runTask(task).finally(() => {
        this.running--;
        this.emitTasks(true);
        this.pump();
      });
    }

    if (nextWake) {
      const waitMs = Math.max(1000, nextWake - Date.now());
      this.pumpTimer = setTimeout(() => {
        this.pumpTimer = null;
        this.pump();
      }, waitMs);
    }
    this.emitTasks(true);
  }

  async runTask(task) {
    const controller = new AbortController();
    this.controllers.set(task.id, controller);
    this.emitTasks(true);
    try {
      const series = { seriesId: task.seriesId, title: task.title, cover: task.cover, total: task.total };
      const episode = { vid: task.vid, index: task.index };
      // 同一部剧排队中的后续集一起批量取流：一次请求最多带 10 集，
      // 能把「每集都要打一次取流接口」压成一个数量级的差距。
      const neighbours = this.store.tasks
        .filter(item => item !== task && item.status === 'queued' && item.seriesId === task.seriesId && item.vid)
        .slice(0, 9)
        .map(item => item.vid);
      const result = await this.downloadEpisode(
        { series, episode, quality: this.store.settings.quality, signal: controller.signal, waitForQuota: true, neighbours },
        info => {
          if (typeof info.progress === 'number') task.progress = info.progress;
          if (typeof info.received === 'number') task.received = info.received;
          if (typeof info.total === 'number') task.totalBytes = info.total;
          if (info.quality) task.quality = info.quality;
          this.emitTasks();
        },
      );
      task.status = 'done';
      task.progress = 1;
      task.retryAt = 0;
      task.attempts = 0;
      task.path = result.path;
      task.quality = result.quality || task.quality;
      if (!task.totalBytes && result.size) task.totalBytes = result.size;
    } catch (error) {
      if (task.status === 'paused') {
        // 暂停是用户操作，保留 .part 等待续传
      } else if (!controller.signal.aborted && isUpstreamBusy(error) && (task.attempts || 0) < AUTO_RETRY_LIMIT) {
        // 上游限流/身份配额这类失败是「等一会儿就好的」，不该让用户守着点继续，
        // 更不该重启软件。自动退避重排，等窗口过去自己恢复。
        task.attempts = (task.attempts || 0) + 1;
        const delay = Math.min(AUTO_RETRY_BASE_MS * 2 ** (task.attempts - 1), AUTO_RETRY_MAX_MS);
        task.status = 'queued';
        task.retryAt = Date.now() + delay;
        task.error = `上游限流，${Math.round(delay / 1000)} 秒后自动重试（第 ${task.attempts} 次）`;
        task.progress = 0;
      } else {
        task.status = 'error';
        task.retryAt = 0;
        task.error = controller.signal.aborted ? '下载已取消' : error.message || String(error);
      }
    } finally {
      this.controllers.delete(task.id);
    }
    this.store.save();
    this.emitTasks(true);
  }

  pauseTask(id) {
    const task = this.store.tasks.find(item => item.id === id);
    if (!task) return false;
    if (task.status === 'running') {
      task.status = 'paused';
      this.controllers.get(id)?.abort();
    } else if (task.status === 'queued') {
      task.status = 'paused';
    } else {
      return false;
    }
    this.store.save();
    this.emitTasks(true);
    return true;
  }

  resumeTask(id) {
    const task = this.store.tasks.find(item => item.id === id);
    if (!task || !['error', 'paused'].includes(task.status)) return false;
    task.status = 'queued';
    task.error = '';
    task.progress = 0;
    task.received = 0;
    task.totalBytes = 0;
    task.retryAt = 0;
    task.attempts = 0;
    this.store.save();
    this.emitTasks(true);
    this.pump();
    return true;
  }

  resumeAll() {
    let count = 0;
    for (const task of this.store.tasks) {
      if (!['error', 'paused'].includes(task.status)) continue;
      task.status = 'queued';
      task.error = '';
      task.progress = 0;
      task.retryAt = 0;
      task.attempts = 0;
      count++;
    }
    this.store.save();
    this.emitTasks(true);
    this.pump();
    return count;
  }

  resumeOnStartup() {
    let changed = false;
    for (const task of this.store.tasks) {
      if (task.status === 'running') {
        task.status = 'queued';
        changed = true;
      }
    }
    if (changed) this.store.save();
    this.emitTasks(true);
    setTimeout(() => this.pump(), 600);
  }

  async merge(series, { onProgress, signal } = {}) {
    const entries = [];
    let previews = 0;
    for (let index = 1; index <= series.total; index++) {
      const file = this.episodeFile(series, index);
      if (!fs.existsSync(file)) continue;
      const meta = await readJson(this.metaFile(series, index));
      // 10 秒预告片不能混进合集，否则整片时间轴会多出一段空档。
      if (meta?.preview) {
        previews += 1;
        continue;
      }
      entries.push({ file, index, meta: meta || {} });
    }
    if (entries.length < 2) throw new Error('至少需要下载 2 集才能合并');

    const files = entries.map(entry => entry.file);
    const durations = await Promise.all(entries.map(entry => (
      Number(entry.meta.duration) || readMp4Duration(entry.file).catch(() => 0)
    )));
    const output = path.join(this.seriesDir(series), `${safeName(series.title)}_合集_${files.length}集.mp4`);

    // 旧缓存没有弹幕文件时在合并前补抓，保证合并后的弹幕时间轴完整。
    const missing = entries.filter(entry => entry.meta.vid && !fs.existsSync(this.danmakuFile(series, entry.index)));
    if (missing.length) {
      let filled = 0;
      const queue = [...missing];
      const worker = async () => {
        while (queue.length) {
          if (signal?.aborted) throw new Error('合并已取消');
          const entry = queue.shift();
          await this.ensureDanmaku(series, { index: entry.index, vid: entry.meta.vid }).catch(() => null);
          filled++;
          onProgress?.(Math.min(0.3, (filled / missing.length) * 0.3));
        }
      };
      await Promise.all(Array.from({ length: Math.min(4, missing.length) }, worker));
    }

    const result = await mergeEpisodes(files, output, {
      settings: this.store.settings,
      onProgress: progress => onProgress?.(missing.length ? 0.3 + progress * 0.7 : progress),
      signal,
      tempDir: this.seriesDir(series),
      durations,
    });

    let offset = 0;
    const items = [];
    for (let i = 0; i < entries.length; i++) {
      const cached = await readJson(this.danmakuFile(series, entries[i].index));
      if (Array.isArray(cached?.items)) {
        for (const item of cached.items) {
          if (typeof item?.time !== 'number' || !item.text) continue;
          items.push({ ...item, time: Number((item.time + offset).toFixed(3)) });
        }
      }
      offset += durations[i] || 0;
    }
    let danmakuPath = '';
    let assPath = '';
    items.sort((a, b) => a.time - b.time);
    const unique = dedupeDanmaku(items);
    if (unique.length) {
      danmakuPath = output.replace(/\.mp4$/i, '.danmaku.json');
      await fsp.writeFile(danmakuPath, JSON.stringify({
        seriesId: String(series.seriesId),
        title: series.title,
        mergedFrom: entries.map(entry => entry.index),
        total: unique.length,
        items: unique,
      }));

      // 同一部剧可能混有 1080x1920 / 1080x1924 两种片源，取出现最多的一种作为字幕画布。
      const tally = new Map();
      for (const entry of entries) {
        const w = Number(entry.meta.width);
        const h = Number(entry.meta.height);
        if (!w || !h) continue;
        const key = `${w}x${h}`;
        tally.set(key, (tally.get(key) || 0) + 1);
      }
      const dominant = [...tally.entries()].sort((a, b) => b[1] - a[1])[0]?.[0]?.split('x').map(Number);
      let width = dominant?.[0] || 0;
      let height = dominant?.[1] || 0;
      if (!width || !height) {
        try {
          const info = await probe(output, this.store.settings);
          const video = info.streams?.find(stream => stream.codec_type === 'video');
          width = video?.width || 1080;
          height = video?.height || 1920;
        } catch {
          width = width || 1080;
          height = height || 1920;
        }
      }
      assPath = output.replace(/\.mp4$/i, '.ass');
      await fsp.writeFile(assPath, buildAss(unique, { width, height, title: series.title }));
    }

    return { ...result, path: output, danmakuPath, assPath, danmakuCount: unique.length, skippedPreviews: previews };
  }

  /**
   * 缓存体检：找出「看起来下载成功、其实不对」的分集。
   *
   * 0.2.7 及以前会把官网 10 秒预告片当正片存下来（duration=10），
   * 用户只会觉得「这集怎么一眨眼就完了」。这里把这类文件列出来，
   * 交给用户一键清理后重新下载。
   */
  async auditLibrary() {
    const root = this.downloadRoot;
    let dirs = [];
    try {
      dirs = await fsp.readdir(root, { withFileTypes: true });
    } catch {
      return { root, scanned: 0, broken: [] };
    }
    const broken = [];
    let scanned = 0;
    for (const dir of dirs) {
      if (!dir.isDirectory()) continue;
      const seriesDir = path.join(root, dir.name);
      const seriesMeta = (await readJson(path.join(seriesDir, 'series.json'))) || {};
      const seriesId = String(seriesMeta.seriesId || (/_(\d+)$/.exec(dir.name)?.[1] || ''));
      const title = String(seriesMeta.title || dir.name.replace(/_\d+$/, ''));
      let files = [];
      try {
        files = await fsp.readdir(seriesDir);
      } catch {
        continue;
      }
      for (const name of files) {
        const match = /^(\d{4})\.mp4$/i.exec(name);
        if (!match) continue;
        const index = Number(match[1]);
        const file = path.join(seriesDir, name);
        const size = await fileSize(file);
        scanned += 1;
        const meta = (await readJson(path.join(seriesDir, `${match[1]}.json`))) || {};
        const duration = Number(meta.duration) || 0;
        const reason = meta.preview
          ? 'preview'
          : duration > 0 && duration < MIN_EPISODE_SECONDS ? 'short'
            : !duration && size < 200 * 1024 ? 'tiny' : '';
        if (!reason) continue;
        broken.push({ seriesId, title, index, duration, size, reason, dir: dir.name, path: file });
      }
    }
    broken.sort((a, b) => (a.title === b.title ? a.index - b.index : a.title.localeCompare(b.title, 'zh-CN')));
    return { root, scanned, broken };
  }

  // 只按剧目录 + 集号定位文件，路径由主进程自己拼并校验落在下载根目录内，
  // 渲染层无法借这个接口删任意文件。
  async removeEpisodes(entries) {
    const root = path.resolve(this.downloadRoot);
    let removed = 0;
    for (const entry of Array.isArray(entries) ? entries : []) {
      const index = Number(entry.index);
      if (!Number.isInteger(index) || index < 1) continue;
      const dirName = String(entry.dir || `${safeName(entry.title)}_${entry.seriesId || ''}`);
      const dir = path.resolve(root, dirName);
      if (dir !== root && !dir.startsWith(`${root}${path.sep}`)) continue;
      const stem = String(index).padStart(4, '0');
      for (const ext of ['mp4', 'json', 'part', 'part.meta', 'h264.mp4', 'ass', 'mp4.meta']) {
        await fsp.rm(path.join(dir, `${stem}.${ext}`), { force: true }).catch(() => {});
      }
      // 清掉可能残留的分片与转码产物
      for (let i = 0; i < 8; i++) await fsp.rm(path.join(dir, `${stem}.mp4.seg${i}`), { force: true }).catch(() => {});
      removed += 1;
    }
    return removed;
  }

  toolStatus() {
    const tools = resolveTools(this.store.settings);
    const check = command => ({ ok: probeTool(command), path: command });
    return { ffmpeg: check(tools.ffmpeg), ffprobe: check(tools.ffprobe) };
  }
}
