// 红果评论区。复用弹幕那套签名与端点，只是 body 不带弹幕时间窗参数。
// 实测：comment_type=20 返回评论列表（10 会报参数错误 103001）；
// 条目字段：comment_id / common.content.text / common.create_timestamp /
//          stat.digg_count / expand.offset_time / common.user_info.user_id
import crypto from 'node:crypto';
import { buildQuery, signCommentHeaders, NONCE_BYTES } from './core/danmaku-sign.js';

const BASE = 'https://api5-normal-sinfonlineb.fqnovel.com';
const PATH = vid => `/novel/commentapi/comment/list/${encodeURIComponent(vid)}/v1/`;
const UA = 'com.phoenix.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)';

function normalize(row) {
  const comment = row?.comment || {};
  const common = comment.common || {};
  const text = String(common.content?.text || '').trim();
  if (!text) return null;
  const user = common.user_info || {};
  const base = user.base_info || {};
  return {
    id: String(comment.comment_id || ''),
    text,
    time: Number(common.create_timestamp) || 0,
    likes: Number(comment.stat?.digg_count) || 0,
    replies: Number(comment.stat?.reply_count) || 0,
    userId: String(base.user_id || user.user_id || ''),
    nickname: String(base.nick_name || base.name || ''),
    avatar: String(base.avatar_url || base.avatar_thumb?.url_list?.[0] || ''),
  };
}

export async function fetchComments({ seriesId, vid, cursor = '', count = 20 }, identity) {
  const video = String(vid || '');
  if (!/^\d{6,30}$/.test(video)) throw new Error('集号无效');
  const stampMs = Date.now();
  const stamp = Math.floor(stampMs / 1000);
  const nonce = crypto.randomBytes(NONCE_BYTES);
  const rawQuery = buildQuery({ stampMs, deviceId: identity.deviceId, installId: identity.installId });
  const body = JSON.stringify({
    comment_source: 601, server_channel: 1000, group_id: video, group_type: 30,
    comment_type: 20, sort: 1, count, cursor: cursor || '', aid: 8662, compliance_status: 0,
    // 昵称/头像在 base_info 里，匿名身份默认不下发，带上这个开关试一下（拿不到就退回用户ID尾号）
    need_user_info: true,
    business_param: { book_id: String(seriesId || ''), need_user_info: true },
  });
  const response = await fetch(`${BASE}${PATH(video)}?${rawQuery}`, {
    method: 'POST',
    headers: {
      'User-Agent': UA, Accept: 'application/json', 'X-XS-From-Web': '0', 'Sdk-Version': '2',
      'Content-Type': 'application/json; charset=utf-8', 'Comment-Source': '601', 'Server-Channel': '1000',
      ...signCommentHeaders({ rawQuery, stamp, nonce }),
    },
    body,
    signal: AbortSignal.timeout(15000),
  });
  const text = await response.text();
  if (!text) throw new Error(`评论接口空响应（HTTP ${response.status}）`);
  let payload;
  try { payload = JSON.parse(text); } catch { throw new Error('评论接口返回非 JSON'); }
  const code = Number(payload?.code ?? payload?.Code ?? 0);
  if (code !== 0) throw new Error(`评论接口拒绝（${code} ${payload?.message || ''}）`.trim());
  const rows = Array.isArray(payload?.data?.data_list) ? payload.data.data_list : [];
  const info = payload?.data?.common_list_info || {};
  // 分页游标是一个 JSON 时间窗：{"start_offset_time":0,"end_offset_time":30000,...}
  // 下一页就把窗口往后推一个 30 秒桶，窗口内没有新条目时再推一格。
  let nextCursor = '';
  let hasMore = info.has_more === true;
  if (hasMore && info.cursor) {
    try {
      const parsed = JSON.parse(info.cursor);
      const end = Number(parsed.end_offset_time) || 0;
      const total = Number(parsed.danmaku_count) || 0;
      if (!total || end < total + 30000) {
        nextCursor = JSON.stringify({ ...parsed, start_offset_time: end, end_offset_time: end + 30000 });
      } else {
        hasMore = false;
      }
    } catch {
      nextCursor = '';
    }
  }
  return {
    items: rows.map(normalize).filter(Boolean),
    nextCursor,
    hasMore,
  };
}
