import { sdkEpisodeList, sdkSearch, sdkSeriesInfo } from './core/sdk.js';
const SITE = 'https://hongguoduanju.com';
const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36';

const cache = new Map();

function cached(key, ttl, load) {
  const hit = cache.get(key);
  if (hit && hit.expires > Date.now()) return hit.value;
  const value = load();
  cache.set(key, { value, expires: Date.now() + ttl });
  value.catch?.(() => cache.delete(key));
  return value;
}

/**
 * 官网公开兜底播放信息（protected/fallback-play-info）。
 * 新版令牌分集（v1_…）在 App 模型接口里只回空 data，但官网这个接口会给整集 MP4。
 */
export async function fetchFallbackPlayInfo(vid) {
  const itemId = String(vid || '');
  if (!/^(?:\d{1,30}|v\d+_[A-Za-z0-9_-]{8,128})$/.test(itemId)) return null;
  const response = await fetch(`${SITE}/api/video/protected/fallback-play-info`, {
    method: 'POST',
    headers: {
      'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36',
      Accept: 'application/json',
      'Content-Type': 'application/json',
      Referer: `${SITE}/`,
    },
    body: JSON.stringify({ item_id: itemId }),
    signal: AbortSignal.timeout(15000),
  });
  const text = await response.text();
  if (!response.ok || !text.trim()) return null;
  let payload;
  try { payload = JSON.parse(text); } catch { return null; }
  const mainUrl = String(payload?.main_url || '');
  if (!/^https:\/\//.test(mainUrl)) return null;
  const expire = Number(payload?.url_expire) || 0;
  if (expire > 0 && expire * 1000 <= Date.now() + 5000) return null;
  return {
    url: mainUrl,
    quality: '720p',
    qualityDesc: '官方 720p',
    contentKey: null,
    plain: true,
    expireAt: expire ? expire * 1000 : 0,
  };
}

export function readRouterData(html) {
  const match = String(html).match(/_ROUTER_DATA\s*=\s*(\{)/);
  if (!match) throw new Error('页面未返回目录数据');
  const start = match.index + match[0].length - 1;
  let depth = 0;
  let quoted = false;
  let escaped = false;
  for (let i = start; i < html.length; i++) {
    const char = html[i];
    if (quoted) {
      if (escaped) escaped = false;
      else if (char === '\\') escaped = true;
      else if (char === '"') quoted = false;
    } else if (char === '"') quoted = true;
    else if (char === '{') depth++;
    else if (char === '}' && --depth === 0) return JSON.parse(html.slice(start, i + 1));
  }
  throw new Error('目录数据不完整');
}

async function getText(url, timeout = 15000) {
  const response = await fetch(url, {
    headers: { 'User-Agent': UA, Referer: `${SITE}/`, 'Accept-Language': 'zh-CN,zh;q=0.9' },
    signal: AbortSignal.timeout(timeout),
  });
  if (!response.ok) throw new Error(`请求失败（HTTP ${response.status}）`);
  return response.text();
}

function normalizeSearchItem(item) {
  const video = item?.video_data;
  if (!video?.series_id) return null;
  return {
    seriesId: String(video.series_id),
    title: String(video.series_title || item.name || '').trim(),
    cover: String(video.series_cover || ''),
    episodeCount: Number(video.episode_cnt) || 0,
    episodeLabel: String(video.episode_right_text || ''),
    description: String(video.series_intro || ''),
    heat: String(video.hot_score_data?.text || ''),
    likes: String(video.like_text || ''),
    favorites: String(video.favorite_text || ''),
    tags: Array.isArray(video.category_list) ? video.category_list.map(tag => tag?.name).filter(Boolean) : [],
    payType: Number(video.pay_type) || 0,
  };
}

export function searchSeries(keyword, page = 1) {
  // 网页搜索接口对非浏览器请求返回 444，优先走 SDK，失败再回落网页。
  return sdkSearch(keyword, page).catch(() => searchSeriesFromWeb(keyword, page));
}

function searchSeriesFromWeb(keyword, page = 1) {
  const query = String(keyword || '').trim();
  if (!query) return Promise.resolve({ results: [], total: 0, page: 1, hasMore: false });
  return cached(`search:${query}:${page}`, 30000, (async () => {
    const url = `${SITE}/api/search/result?aid=8662&query=${encodeURIComponent(query)}&page=${page}`;
    const response = await fetch(url, {
      headers: {
        'User-Agent': UA,
        Referer: `${SITE}/`,
        Accept: 'application/json, text/plain, */*',
        'Accept-Language': 'zh-CN,zh;q=0.9',
      },
      signal: AbortSignal.timeout(15000),
    });
    if (!response.ok) throw new Error(`搜索失败（HTTP ${response.status}）`);
    const payload = await response.json();
    const list = Array.isArray(payload?.searchList) ? payload.searchList : [];
    return {
      results: list.map(normalizeSearchItem).filter(Boolean),
      total: Number(payload?.totalCount) || 0,
      page: Number(payload?.pageNum) || page,
      hasMore: payload?.hasMore === true,
      accessible: Number(payload?.accessibleEpisodeCnt) || 0,
    };
  }));
}

/** 网页侧详情（兜底）：限免剧这里只有公开的几集。 */
async function fetchDetailFromWeb(id) {
  const html = await getText(`${SITE}/detail?series_id=${encodeURIComponent(id)}`);
  const router = readRouterData(html);
  const data = Object.values(router.loaderData || {}).find(value => value?.seriesDetail);
  const detail = data?.seriesDetail;
  if (!detail || String(detail.series_id) !== id) throw new Error('详情数据与请求不一致');
  const vids = Array.isArray(detail.vid_list) ? detail.vid_list.map(String) : [];
  if (!vids.length) throw new Error('分集列表为空');
  return {
    seriesId: id,
    title: String(detail.series_name || '未命名短剧'),
    cover: String(detail.series_cover || ''),
    description: String(detail.series_intro || ''),
    tags: Array.isArray(detail.category_list) ? detail.category_list.map(tag => tag?.name).filter(Boolean) : [],
    total: Number(detail.episode_cnt) || vids.length,
    accessible: Number(detail.accessible_episode_cnt) || vids.length,
    playable: vids.length,
    source: 'web',
    episodes: vids.map((vid, index) => ({ vid, index: index + 1, title: `第${index + 1}集` })),
  };
}

/** 原生 SDK 详情：一次拿全量分集（数字 id），标题/封面等元数据取自网页。 */
async function fetchDetailFromSdk(id) {
  const { episodes } = await sdkEpisodeList(id);
  if (!episodes.length) return null;
  // 标题/封面等元数据必须走 SDK getSeries：网页详情对部分新剧查不到，会退化成“未命名短剧”。
  const meta = await sdkSeriesInfo(id).catch(() => null);
  const web = meta?.title ? null : await fetchDetailFromWeb(id).catch(() => null);
  const title = meta?.title || web?.title || '';
  return {
    seriesId: id,
    title: title || '未命名短剧',
    cover: meta?.cover || web?.cover || '',
    description: meta?.intro || web?.description || '',
    tags: meta?.tags?.length ? meta.tags : (web?.tags || []),
    total: episodes.length,
    playable: episodes.filter(item => item.playable).length,
    accessible: episodes.length,
    source: 'sdk',
    episodes: episodes.map(item => ({
      vid: item.vid,
      index: item.index,
      title: item.title || `第${item.index}集`,
      playable: item.playable,
    })),
  };
}

export function fetchSeriesDetail(seriesId) {
  const id = String(seriesId || '');
  if (!/^\d{6,30}$/.test(id)) throw new Error('剧集 ID 无效');
  return cached(`detail:${id}`, 60000, (async () => {
    // 分集列表优先走原生 SDK：网页侧对限免/付费剧只公开前几集。
    const viaSdk = await fetchDetailFromSdk(id).catch(() => null);
    if (viaSdk) return viaSdk;
    return fetchDetailFromWeb(id);
  }));
}

async function probePublicVideo(vid) {
  const url = `${SITE}/video/public/${encodeURIComponent(vid)}/360p.mp4`;
  const check = async method => {
    // volc-dcdn 对同一个 URL 会随机回 404（实测约五五开），探测也要重试几次，
    // 否则「有没有预告片」这件事本身就成了掷骰子。
    for (let attempt = 0; attempt < 3; attempt++) {
      try {
        const response = await fetch(url, {
          method,
          headers: { 'User-Agent': UA, Referer: `${SITE}/`, ...(method === 'GET' ? { Range: 'bytes=0-1023' } : {}) },
          signal: AbortSignal.timeout(8000),
        });
        const type = response.headers.get('content-type') || '';
        const ok = (response.ok || response.status === 206) && /video|octet-stream/i.test(type);
        await response.body?.cancel().catch(() => {});
        if (ok) return url;
        if (response.status !== 404) return null;
      } catch {
        return null;
      }
      await new Promise(resolve => setTimeout(resolve, 150 * (attempt + 1)));
    }
    return null;
  };
  return (await check('HEAD')) || (await check('GET'));
}

// 官网公开片源只是「10 秒预告片」，不是整集。
// 实测（2026-11-02）：`/video/public/<vid>/360p.mp4` 对任意分集都返回
// 640×360、时长 10.0~10.1s 的短片（240 帧 @24fps，600KB~1.7MB），
// 与整集 40~170s 的实际时长无关；部分分集干脆 404。
// 因此这类地址必须打上 preview 标记，绝不能当作正片保存——否则会出现
// 「下载成功但只有 10 秒」的假成功（0.2.7 及以前就踩了这个坑）。
const PUBLIC_PREVIEW_SECONDS = 10;

export async function fetchWebPlayVariant(seriesId, vid) {
  const id = String(seriesId || '');
  const video = String(vid || '');
  if (!/^\d{6,30}$/.test(id) || !/^\d{6,30}$/.test(video)) return null;

  const makeVariant = url => ({
    vid: video,
    url,
    urls: [url],
    host: 'hongguoduanju.com',
    codec: 'h264',
    quality: '360p',
    width: 360,
    height: 640,
    bitrate: 0,
    contentKey: null,
    encrypted: false,
    shortUrl: url.split('?')[0],
    fallback: true,
    preview: true,
    previewSeconds: PUBLIC_PREVIEW_SECONDS,
  });

  // 官网公开源按 vid 命名，部分分集有 360p 直链，先探测再回退到页面 SEO。
  const direct = await probePublicVideo(video);
  if (direct) return makeVariant(direct);

  const html = await getText(`${SITE}/player/${encodeURIComponent(id)}/${encodeURIComponent(video)}`);
  const router = readRouterData(html);
  const page = router?.loaderData?.['player_(series_id)/(vid)/page'];
  const seo = page?.publicVideoSeo;
  if (!seo || seo.available === false) return null;
  // 必须确认返回的确实是当前集，避免拿第 1 集冒充。
  if (String(seo.itemId) !== video || String(seo.seriesId) !== id) return null;

  for (const match of html.matchAll(/<script\b[^>]*application\/ld\+json[^>]*>([\s\S]*?)<\/script\s*>/gi)) {
    let object;
    try { object = JSON.parse(match[1]); } catch { continue; }
    if (object?.['@type'] !== 'VideoObject') continue;
    const contentUrl = String(object.contentUrl || '').trim();
    if (!/^https:\/\/hongguoduanju\.com\/video\/public\//i.test(contentUrl)) continue;
    return makeVariant(contentUrl);
  }
  return null;
}

export function seasonInfo(title) {
  const text = String(title || '').normalize('NFKC').replace(/\s+/g, '').toLowerCase();
  const match = text.match(/^(.*?)(?:第([一二三四五六七八九十百零两\d]+)[季部]|[（(]([一二三四五六七八九十百零两\d]+)[）)]|season(\d+))$/i);
  if (!match) return { base: text, season: 1, explicit: false };
  const value = match[2] || match[3] || match[4];
  let season = Number(value);
  if (!Number.isFinite(season)) {
    const digits = { 零: 0, 一: 1, 二: 2, 两: 2, 三: 3, 四: 4, 五: 5, 六: 6, 七: 7, 八: 8, 九: 9 };
    let n = 0;
    let digit = 0;
    for (const char of value) {
      if (char === '十' || char === '百') {
        n += (digit || 1) * (char === '十' ? 10 : 100);
        digit = 0;
      } else digit = digits[char] || 0;
    }
    season = /[十百]/.test(value) ? n + digit : Number([...value].map(char => digits[char]).join(''));
  }
  if (match[3] && season > 99) return { base: text, season: 1, explicit: false };
  if (!Number.isSafeInteger(season) || season < 1) return { base: text, season: 1, explicit: false, invalid: true };
  return { base: match[1], season, explicit: true };
}

export async function findSeasons(title) {
  const parsed = seasonInfo(title);
  if (!parsed.base) return { base: parsed.base, season: parsed.season, seasons: [] };
  const found = await searchSeries(parsed.base, 1).catch(() => ({ results: [] }));
  const seasons = found.results
    .map(item => ({ ...item, season: seasonInfo(item.title) }))
    .filter(item => item.season.base === parsed.base && item.season.season !== parsed.season);
  seasons.sort((a, b) => a.season.season - b.season.season);
  return { base: parsed.base, season: parsed.season, seasons };
}

/** 用原生 SDK 的分集列表组装详情；拿不到返回 null，交给网页侧兜底。 */
async function buildDetailFromSdk(id) {
  const { episodes } = await sdkEpisodeList(id);
  if (!episodes.length) return null;
  const web = await cached(`detail-web:${id}`, 300000, () => fetchDetailFromWeb(id)).catch(() => null);
  return {
    seriesId: id,
    title: web?.title || '未命名短剧',
    cover: web?.cover || '',
    description: web?.description || '',
    tags: web?.tags || [],
    total: episodes.length,
    playable: episodes.filter(item => item.playable).length,
    accessible: episodes.length,
    source: 'sdk',
    episodes: episodes.map(item => ({
      vid: item.vid,
      index: item.index,
      title: item.title || `第${item.index}集`,
      playable: item.playable,
    })),
  };
}
