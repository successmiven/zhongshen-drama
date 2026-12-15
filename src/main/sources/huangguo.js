// 黄果源（huangguoai.com）适配器。
//
// 站点结构（2026-11 实测）：
//   分类页  /recommend、/newest、/ai-duanju/、/ai-manju/、/ai-huanlian/、/ai-mogai/、/ranks/hot/
//   详情页  /video/{id}/            剧集页，含全部选集与当前集 m3u8
//   选集页  /video/{id}/ep-{n}/     每集一个页面，<source src="...m3u8?..."> 就是播放地址
//
// 页面里没有分页（?page=2 直接 404），每个分类一次给 28~66 部，够用。
// 播放地址是 AES-128 HLS，Chromium 不能直接放，这里用 ffmpeg 无损封装成 mp4 缓存后本地播放。
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { resolveTools } from '../ffmpeg.js';
import { httpFetch } from '../net.js';

const BASE = 'https://huangguoai.com'
// 主域偶尔会抽风（DNS/TLS 抖动，表现为 `fetch failed`）；参考实现维护了几条镜像，
// 这里按顺序重试，并把能用的那条记下来，后面的相对地址都跟着它走。
const BASE_CANDIDATES = [
  'https://huangguoai.com',
  'https://ttvoij.ediayikma.cc',
  'https://thu.ediayikma.cc',
  'https://pku.ediayikma.cc',
  'https://fdu.ediayikma.cc',
  'https://thu.agdkczeyx.cc',
];
let activeBase = BASE;
const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36';

export const HUANGGUO_CATEGORIES = [
  { id: 'recommend', name: '热门推荐', path: '/recommend' },
  { id: 'newest', name: '最近上新', path: '/newest' },
  { id: 'ai-duanju', name: 'AI成人短剧', path: '/ai-duanju/' },
  { id: 'ai-manju', name: 'AI成人漫剧', path: '/ai-manju/' },
  { id: 'ai-huanlian', name: 'AI换脸', path: '/ai-huanlian/' },
  { id: 'ai-mogai', name: 'AI魔改', path: '/ai-mogai/' },
  { id: 'hot-rank', name: '排行榜', path: '/ranks/hot/' },
];

const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

function decodeEntities(text) {
  return String(text || '')
    .replace(/&nbsp;/g, ' ')
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#0?39;|&apos;/g, "'")
    .replace(/&#x([0-9a-f]+);/gi, (_, hex) => String.fromCharCode(parseInt(hex, 16)))
    .replace(/&#(\d+);/g, (_, num) => String.fromCharCode(Number(num)));
}

function stripTags(text) {
  return decodeEntities(String(text || '').replace(/<[^>]*>/g, '')).replace(/\s+/g, ' ').trim();
}

/**
 * 拉取页面。站点偶尔会回 5xx 或直接断开，重试两次足够。
 */
async function fetchText(target, { timeout = 8000, retries = 0 } = {}) {
  // 总预算 20 秒：镜像多，但绝不能让「正在加载」无限转圈。
  const deadline = Date.now() + 20000;
  const url = new URL(target);
  const sameSite = BASE_CANDIDATES.some(base => new URL(base).host === url.host);
  // 站点页面：主域不通时按镜像顺序换域名；媒体/图片等第三方地址不换。
  const candidates = sameSite ? BASE_CANDIDATES.map(base => `${base}${url.pathname}${url.search}`) : [target];
  let lastError = null;
  for (const candidate of candidates) {
    for (let attempt = 0; attempt <= retries; attempt++) {
      const left = deadline - Date.now();
      if (left < 1500) {
        const error = new Error('黄果源响应超时（20 秒内主域与镜像都没返回），请稍后重试');
        error.status = 0;
        throw error;
      }
      try {
        const response = await httpFetch(candidate, {
          headers: {
            'User-Agent': UA,
            Referer: `${activeBase}/`,
            Accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
            'Accept-Language': 'zh-CN,zh;q=0.9',
          },
          signal: AbortSignal.timeout(Math.min(timeout, left)),
        });
        if (!response.ok) {
          const error = new Error(`黄果源请求失败（HTTP ${response.status}）`);
          error.status = response.status;
          throw error;
        }
        const text = await response.text();
        if (sameSite) activeBase = new URL(candidate).origin;
        return text;
      } catch (error) {
        lastError = error;
        // DNS/连接失败换镜像；HTTP 错误码换镜像也没用，直接抛。
        if (error.status) break;
        if (attempt < retries) await delay(400 * (attempt + 1));
      }
    }
  }
  if (lastError && !lastError.status) {
    throw new Error(`黄果源连接失败（主域与 ${BASE_CANDIDATES.length - 1} 个镜像都不可达）：${lastError.message}`);
  }
  throw lastError || new Error('黄果源请求失败');
}

function absolute(url) {
  const value = String(url || '').trim();
  if (!value) return '';
  if (/^https?:\/\//i.test(value)) return value;
  return `${BASE}${value.startsWith('/') ? '' : '/'}${value}`;
}

/** 解析列表卡片。 */
function parseCards(html) {
  const blocks = String(html).split('hg-drama-card"').slice(1);
  const items = [];
  const seen = new Set();
  for (const block of blocks) {
    const idMatch = /href="\/video\/(\d+)\/"/.exec(block);
    if (!idMatch) continue;
    const id = idMatch[1];
    if (seen.has(id)) continue;
    seen.add(id);
    const cover = /data-src="([^"]+)"/.exec(block)?.[1] || '';
    const rawTitle = stripTags(/hg-drama-card__title[^>]*>\s*<a[^>]*>([\s\S]*?)<\/a>/.exec(block)?.[1] || '');
    // 卡片标题里混着给 SEO 的「全集在线观看」，去掉才是真正的剧名。
    const title = rawTitle.replace(/全集在线观看|在线观看|全集免费观看|完整版/g, '').trim();
    const desc = stripTags(/hg-drama-card__desc[^>]*>([\s\S]*?)<\/p>/.exec(block)?.[1] || '');
    const score = stripTags(/hg-drama-card__score[^>]*>([^<]*)</.exec(block)?.[1] || '');
    const episodeText = stripTags(/hg-drama-card__episode[^>]*>([\s\S]*?)<\/span>/.exec(block)?.[1] || '');
    const episodeCount = Number(/(\d+)\s*集/.exec(episodeText)?.[1]) || 0;
    const tags = [...block.matchAll(/class="hg-tag"[^>]*>([^<]*)</g)].map(match => stripTags(match[1])).filter(Boolean);
    items.push({
      id,
      title: title || `黄果 ${id}`,
      cover,
      desc,
      score,
      tags,
      episodes: episodeCount,
      note: episodeText.replace(/\d+\s*小时前|\d+\s*分钟前|\d+\s*天前/, '').trim(),
    });
  }
  return items;
}

export async function listCategory(categoryId) {
  const category = HUANGGUO_CATEGORIES.find(item => item.id === categoryId) || HUANGGUO_CATEGORIES[0];
  const html = await fetchText(`${activeBase}${category.path}`);
  return { category, items: parseCards(html) };
}

/** 详情页：标题、封面、简介、全部选集、当前集播放地址。 */
export async function getDetail(id) {
  const sourceId = String(id || '').replace(/\D/g, '');
  if (!sourceId) throw new Error('黄果剧集 ID 无效');
  const pageUrl = `${activeBase}/video/${sourceId}/`;
  const html = await fetchText(pageUrl);

  const title = stripTags(
    /hg-web-play__side-title[^>]*title="([^"]*)"/.exec(html)?.[1]
    || /<h1[^>]*>([\s\S]*?)<\/h1>/.exec(html)?.[1]
    || /<title>([\s\S]*?)<\/title>/.exec(html)?.[1]
    || '',
  ).replace(/[-_|].*$/, '').replace(/选集$/, '').trim();

  const cover = absolute(
    /property="og:image"[^>]*content="([^"]+)"/.exec(html)?.[1]
    || /class="hg-web-play__poster"[^>]*data-src="([^"]+)"/.exec(html)?.[1]
    || '',
  );
  const desc = stripTags(
    /<meta[^>]*name="description"[^>]*content="([^"]+)"/.exec(html)?.[1]
    || /hg-web-play__desc[^>]*>([\s\S]*?)<\/p>/.exec(html)?.[1]
    || '',
  );
  // 页面里 /tag/ 链接很多（相关推荐也带），只取前三个当标签。
  const tags = [...html.matchAll(/href="\/tag\/[^"]*"[^>]*>([^<]+)</g)].map(match => stripTags(match[1])).filter(Boolean).slice(0, 3);

  const episodes = [];
  const seen = new Set();
  for (const match of html.matchAll(/class="hg-web-play__ep[^"]*"\s+href="([^"]+)"\s+data-ep-id="(\d+)"[^>]*>([^<]*)</g)) {
    const index = Number(match[2]);
    if (!Number.isInteger(index) || index < 1 || seen.has(index)) continue;
    seen.add(index);
    episodes.push({ index, label: stripTags(match[3]) || `第${index}集`, path: match[1] });
  }
  episodes.sort((a, b) => a.index - b.index);
  if (!episodes.length) episodes.push({ index: 1, label: '第1集', path: `/video/${sourceId}/` });

  const playUrl = extractPlayUrl(html);
  return { id: sourceId, title: title || `黄果 ${sourceId}`, cover, desc, tags, episodes, pageUrl, playUrl };
}

function extractPlayUrl(html) {
  const raw = /<source[^>]+src="([^"]+)"/i.exec(html)?.[1]
    || /<video[^>]+src="([^"]+)"/i.exec(html)?.[1]
    || /(?:videoSrc|videoUrl|playUrl)["']?\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']/i.exec(html)?.[1]
    || '';
  return decodeEntities(raw).replace(/\\u0026/g, '&').trim();
}

/** 某一集的播放地址（选集页各自带一条 m3u8）。 */
export async function getEpisodePlayUrl(id, index = 1) {
  const detail = await getDetail(id);
  const episode = detail.episodes.find(item => item.index === Number(index)) || detail.episodes[0];
  if (!episode) throw new Error('黄果源没有可播放的选集');
  if (Number(index) === 1 && detail.playUrl) return { url: detail.playUrl, episode, detail };
  const html = await fetchText(absolute(episode.path));
  const url = extractPlayUrl(html) || (Number(index) === 1 ? detail.playUrl : '');
  if (!url) throw new Error('没解析到播放地址（源站可能改了页面结构）');
  return { url, episode, detail };
}

/** 读 HLS 播放列表求总时长，用于下载进度。失败返回 0。 */
async function playlistDuration(url) {
  try {
    const response = await httpFetch(url, { headers: { 'User-Agent': UA, Referer: `${activeBase}/` }, signal: AbortSignal.timeout(15000) });
    if (!response.ok) return 0;
    const text = await response.text();
    let total = 0;
    for (const match of text.matchAll(/#EXTINF:\s*([\d.]+)/g)) total += Number(match[1]) || 0;
    return total;
  } catch {
    return 0;
  }
}

function runFfmpeg(ffmpeg, args, { onProgress, duration, signal } = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(ffmpeg, args, { windowsHide: true });
    let stderr = '';
    let settled = false;
    const finish = (error) => {
      if (settled) return;
      settled = true;
      signal?.removeEventListener('abort', abort);
      if (error) reject(error);
      else resolve();
    };
    const abort = () => child.kill('SIGKILL');
    signal?.addEventListener('abort', abort, { once: true });
    child.stdout?.on('data', chunk => {
      if (!onProgress || !duration) return;
      for (const line of chunk.toString().split('\n')) {
        const match = /^out_time_us=(\d+)/.exec(line.trim());
        if (match) onProgress(Math.min(0.99, Number(match[1]) / 1e6 / duration));
      }
    });
    child.stderr?.on('data', chunk => {
      stderr += chunk.toString();
      if (stderr.length > 4000) stderr = stderr.slice(-4000);
    });
    child.once('error', error => finish(error.code === 'ENOENT' ? new Error('未找到 ffmpeg，无法缓存黄果源视频') : error));
    child.once('close', code => {
      if (code === 0) finish();
      else finish(new Error(`黄果源缓存失败（ffmpeg 退出码 ${code}）：${stderr.split('\n').filter(Boolean).slice(-2).join(' | ')}`));
    });
  });
}

/**
 * 把某一集缓存成本地 mp4（无损封装，不转码）。已缓存直接复用。
 * @returns {Promise<{ path: string, duration: number, cached: boolean }>}
 */
export async function ensureEpisodeLocal({ id, index = 1, title = '', settings, cacheDir, onProgress, signal }) {
  const sourceId = String(id || '').replace(/\D/g, '');
  const episodeIndex = Number(index) || 1;
  const dir = path.join(cacheDir, 'huangguo');
  await fsp.mkdir(dir, { recursive: true });
  const file = path.join(dir, `${sourceId}-ep${String(episodeIndex).padStart(2, '0')}.mp4`);
  const part = `${file}.part.mp4`;

  try {
    const stat = await fsp.stat(file);
    if (stat.size > 1024) return { path: file, duration: 0, cached: true };
  } catch { /* 没缓存 */ }

  const { url } = await getEpisodePlayUrl(sourceId, episodeIndex);
  const duration = await playlistDuration(url);
  const { ffmpeg } = resolveTools(settings);
  onProgress?.({ progress: 0, duration, phase: 'download' });
  await runFfmpeg(ffmpeg, [
    '-y', '-hide_banner', '-loglevel', 'error',
    '-user_agent', UA,
    '-headers', `Referer: ${BASE}/\r\n`,
    '-i', url,
    '-c', 'copy', '-bsf:a', 'aac_adtstoasc',
    '-movflags', '+faststart',
    '-progress', 'pipe:1', '-nostats',
    part,
  ], { onProgress: value => onProgress?.({ progress: value, duration, phase: 'download' }), duration, signal });

  const stat = await fsp.stat(part).catch(() => null);
  if (!stat || stat.size < 1024) {
    await fsp.rm(part, { force: true }).catch(() => {});
    throw new Error(`黄果源视频为空（${title || sourceId} 第 ${episodeIndex} 集）`);
  }
  await fsp.rename(part, file);
  return { path: file, duration, cached: false };
}

/** 清掉某部剧的本地缓存（详情页「删除缓存」用）。 */
export async function clearEpisodeCache({ id, index, cacheDir }) {
  const sourceId = String(id || '').replace(/\D/g, '');
  const dir = path.join(cacheDir, 'huangguo');
  let removed = 0;
  for (const name of await fsp.readdir(dir).catch(() => [])) {
    if (!name.startsWith(`${sourceId}-ep`)) continue;
    if (index && !name.startsWith(`${sourceId}-ep${String(Number(index)).padStart(2, '0')}`)) continue;
    await fsp.rm(path.join(dir, name), { force: true }).catch(() => {});
    removed += 1;
  }
  return removed;
}

export function cacheRoot(cacheDir) {
  return path.join(cacheDir, 'huangguo');
}

export function existsSync(file) {
  try {
    return fs.statSync(file).size > 1024;
  } catch {
    return false;
  }
}


/** 取某一集的直播地址（m3u8），不下载、不落盘。 */
export async function resolveEpisodeStream({ id, index = 1 }) {
  const { url } = await getEpisodePlayUrl(id, index);
  return { streamUrl: url, kind: 'hls' };
}
