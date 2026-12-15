// 红果「推荐」信息流（抖音式竖滑）。
//
// 接口来自 App 侧 distribution 分类页：
//   POST /reading/distribution/category/landpage/v/
//   { req_scene, offset, limit:18, req_type:'only_content', client_req_type:3|2,
//     session_id, filter_ids, select_items:{ genre:[键], ... } }
//   → data.video_data[] / has_more / next_offset / session_id
//
// genre 键（实测）：short_play=真人剧(scene default) comic_series=漫剧 ai_series=AI剧
import crypto from 'node:crypto';
import { signedPost } from './core/app-api.js';

export const FEED_GENRES = [
  { id: 'short_play', name: '真人剧', scene: 'default' },
  { id: 'comic_series', name: '漫剧', scene: 'comic_series' },
  { id: 'ai_series', name: 'AI剧', scene: 'ai_series' },
];

function normalize(row) {
  if (!row?.series_id) return null;
  // sub_title_list 是对象数组（{content, data_type, ...}），取 content 才是可读文案
  const tags = Array.isArray(row.sub_title_list)
    ? row.sub_title_list.map(item => (typeof item === 'string' ? item : String(item?.content || ''))).filter(Boolean).slice(0, 3)
    : [];
  return {
    seriesId: String(row.series_id),
    vid: String(row.vid || ''),
    title: String(row.title || '未命名'),
    cover: String(row.cover || ''),
    duration: Math.round((Number(row.duration) || 0) / 1000),
    episodes: Number(row.episode_cnt) || 0,
    plays: Number(row.play_cnt) || 0,
    comments: Number(row.comment_count) || 0,
    score: Number(row.score) || 0,
    tags,
    desc: String(row.video_desc || ''),
  };
}

/**
 * 拉一页推荐。seen 传已展示过的 seriesId，避免重复。
 */
export async function fetchFeed({ genre = 'short_play', offset = 0, sessionId = '', seen = [] }, identity) {
  const key = FEED_GENRES.find(item => item.id === genre) || FEED_GENRES[0];
  const payload = {
    req_scene: key.scene,
    offset: offset > 0 ? offset : 0,
    limit: 18,
    req_type: 'only_content',
    need_selector_panel: false,
    client_req_type: offset > 0 ? 2 : 3,
    // 服务端按 session 分发：固定 session 每次都会拿到同一份默认序，所以每次新会话都换一个。
    session_id: sessionId || crypto.randomUUID(),
    filter_ids: [...new Set(seen)].slice(-60).join(','),
    select_items: {
      genre: [key.id], sort: [], gender: [],
      category_dim_theme: [], category_dim_role: [], category_dim_epoch: [],
      online_time: [], creation_status: [],
    },
  };
  const json = await signedPost('/reading/distribution/category/landpage/v/', payload, identity);
  const data = json.data || {};
  const rows = Array.isArray(data.video_data) ? data.video_data : [];
  const items = rows.map(normalize).filter(Boolean);
  return {
    items,
    nextOffset: Number(data.next_offset) || offset + items.length,
    hasMore: data.has_more === true,
    sessionId: String(data.session_id || sessionId || ''),
  };
}
