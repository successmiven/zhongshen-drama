// 原生 SDK 通道（npm 包 openhongguo，Go SDK 的 JS 构建）。
//
// 网页侧对限免/付费剧只公开前几集（episode_cnt 122 / accessible 5），
// App 侧的 SDK 能一次拿到全量分集（数字 id，可直接喂给现有 v5 取流）。
// 匿名身份取流仍会被上游拒绝（anonymous response was empty），所以这里只用来取分集列表，
// 播放继续走我们自己的 v5 prelude 通道。
import path from 'node:path';

let clientPromise = null;

/**
 * SDK 返回的封面是签名 URL（p3-reading-sign.fqnovelpic.com/...~tplv-...:400:0.heic），
 * 内容是 HEIC —— Chromium 在 Windows 上解不了，图片就会加载失败。
 * 同一个对象换到公开 CDN 上按 webp 模板取即可（无需签名，实测 200 image/webp）。
 */
export function normalizeCoverUrl(value) {
  const text = String(value || '').trim();
  if (!text) return '';
  try {
    const url = new URL(text);
    if (!/(^|\.)(fqnovelpic\.com|byteimg\.com)$/i.test(url.hostname)) return text;
    const path = url.pathname.replace(/~.*$/, '');
    if (!path) return text;
    return `https://p3-novel.byteimg.com${path}~tplv-shrink:400:0.webp`;
  } catch {
    return text;
  }
}

async function getClient(profilePath) {
  if (!clientPromise) {
    clientPromise = (async () => {
      const sdk = await import('openhongguo');
      const store = profilePath ? sdk.fileProfileStore(profilePath) : sdk.memoryProfileStore();
      return sdk.createClient({ profile: store, transport: sdk.nodeTransport(), retryAttempts: 1 });
    })().catch(error => {
      clientPromise = null;
      throw error;
    });
  }
  return clientPromise;
}

/**
 * 取整部剧的分集列表（SDK 一次返回全部，has_more 为 false）。
 * @returns {Promise<{ episodes: Array<{ vid: string, index: number, title: string, playable: boolean }> }>}
 */
export async function sdkEpisodeList(seriesId, { profilePath } = {}) {
  const id = String(seriesId || '');
  if (!/^\d{6,30}$/.test(id)) throw new Error('剧集 ID 无效');
  const client = await getClient(profilePath || null);
  const result = await client.listEpisodes(id);
  const items = Array.isArray(result?.items) ? result.items : [];
  const episodes = items
    .map(item => ({
      vid: String(item?.id || ''),
      index: Number(item?.number) || 0,
      title: String(item?.title || ''),
      playable: item?.playable !== false,
    }))
    .filter(item => /^\d{6,30}$/.test(item.vid) && item.index > 0)
    .sort((a, b) => a.index - b.index);
  if (!episodes.length) throw new Error('SDK 未返回分集');
  return { episodes };
}

/**
 * 搜索（SDK 通道）。网页搜索接口 2026-12 起对非浏览器请求直接 444，SDK 仍可用。
 * 返回结构与网页侧（seriesId/title/intro/total）保持一致，便于上层无缝替换。
 */
/** 单剧元数据（SDK getSeries）：标题、简介、封面、集数、热度、播放/点赞。 */
export async function sdkSeriesInfo(seriesId, { profilePath } = {}) {
  const id = String(seriesId || '');
  if (!/^\d{6,30}$/.test(id)) throw new Error('剧集 ID 无效');
  const client = await getClient(profilePath || null);
  const info = await client.getSeries(id);
  if (!info || !info.id) throw new Error('SDK 未返回剧集信息');
  return {
    seriesId: id,
    title: String(info.title || ''),
    intro: String(info.description || ''),
    cover: normalizeCoverUrl(info.cover_url),
    total: Number(info.episode_count) || 0,
    heat: info.heat != null ? String(info.heat) : '',
    playCount: Number(info.play_count) || 0,
    likeCount: Number(info.follow_count) || 0,
    tags: Array.isArray(info.subtitles) ? info.subtitles.map(String).filter(Boolean).slice(0, 4) : [],
    raw: info,
  };
}

export async function sdkSearch(keyword, page = 1, { profilePath } = {}) {
  const text = String(keyword || '').trim();
  if (!text) return [];
  const client = await getClient(profilePath || null);
  const collect = [];
  let cursor;
  for (let round = 0; round < Math.max(1, page); round += 1) {
    const result = await client.search(text, cursor ? { cursor } : undefined);
    collect.push(...(Array.isArray(result?.items) ? result.items : []));
    if (!result?.has_more || !result?.cursor) break;
    cursor = result.cursor;
  }
  // SDK 搜索项不带封面/热度，用 getSeries 并发补齐（6 条左右，约 0.3s）。
  const enriched = await Promise.all(collect.map(async item => {
    const id = String(item?.id || '');
    if (!/^\d{6,30}$/.test(id)) return null;
    let extra = null;
    try { extra = await sdkSeriesInfo(id, { profilePath }); } catch { /* 补不到就用搜索自带字段 */ }
    const total = extra?.total || Number(item?.episode_count) || 0;
    return {
      seriesId: id,
      title: extra?.title || String(item?.title || ''),
      intro: extra?.intro || String(item?.description || ''),
      total,
      episodeCount: total,
      cover: extra?.cover || '',
      heat: extra?.heat || '',
      likes: extra?.likeCount ? `${extra.likeCount} 点赞` : '',
      tags: extra?.tags || [],
    };
  }));
  return enriched.filter(Boolean);
}
