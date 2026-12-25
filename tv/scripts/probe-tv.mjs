// 探针：验证推荐流签名请求与搜索接口在 Node 下是否可用（对照电视端实现）。
// 用法：node scripts/probe-tv.mjs
import fs from 'node:fs';
import path from 'node:path';
import { signedPost } from '../../src/main/core/app-api.js';
import { searchSeries } from '../../src/main/web-api.js';
import { registerDevice } from '../../src/main/core/device.js';

function loadIdentity() {
  const file = path.join(process.env.APPDATA, '众神短剧OB', 'data', 'data.json');
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8')).identity;
  } catch {
    return registerDevice();
  }
}

const identity = loadIdentity();
console.log('identity device_id =', identity?.device_id);

// 1) 推荐流
try {
  const json = await signedPost('/reading/distribution/category/landpage/v/', {
    req_scene: 'default', offset: 0, limit: 18, req_type: 'only_content',
    need_selector_panel: false, client_req_type: 3, session_id: 'probe-tv-001',
    filter_ids: '',
    select_items: { genre: ['short_play'], sort: [], gender: [], category_dim_theme: [], category_dim_role: [], category_dim_epoch: [], online_time: [], creation_status: [] },
  }, identity);
  const rows = json?.data?.video_data || [];
  console.log('[feed] OK rows =', rows.length, 'first title =', rows[0]?.title);
} catch (e) {
  console.log('[feed] FAIL:', e.message);
}

// 2) 搜索（网页接口直连 vs SDK 优先）
for (const kw of ['霸总']) {
  try {
    const r = await searchSeries(kw, 1);
    console.log('[search] OK via searchSeries (sdk优先), results =', r.results?.length ?? r);
  } catch (e) {
    console.log('[search] FAIL:', e.message);
  }
}
// 直连网页搜索接口（看 444 是否稳定复现）
try {
  const response = await fetch(`https://hongguoduanju.com/api/search/result?aid=8662&query=${encodeURIComponent('霸总')}&page=1`, {
    headers: {
      'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36',
      Referer: 'https://hongguoduanju.com/',
      'Accept': 'application/json, text/plain, */*',
      'Accept-Language': 'zh-CN,zh;q=0.9',
    },
    signal: AbortSignal.timeout(15000),
  });
  console.log('[search-web] status =', response.status);
} catch (e) {
  console.log('[search-web] FAIL:', e.message);
}