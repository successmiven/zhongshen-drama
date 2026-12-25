// 探测红果登录后「云端观看记录」接口形态（只读探测，不写任何东西）。
// 用法：node tv/scripts/probe-history.mjs [seriesId]
import fs from 'node:fs';
import path from 'node:path';

const STORE = path.join(process.env.APPDATA, '众神短剧OB', 'data', 'data.json');
const data = JSON.parse(fs.readFileSync(STORE, 'utf8'));
const cookie = data.account?.cookie || '';
if (!cookie) { console.error('没有登录 Cookie'); process.exit(1); }

const WEB_BASE = 'https://hongguoduanju.com';
const UA = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36';
const WEB_QUERY = {
  aid: '513755',
  passport_jssdk_version: '3.4.10',
  passport_jssdk_type: 'normal',
  account_sdk_source: 'web',
  is_from_ttaccountsdk: '1',
  language: 'zh',
};

const seriesId = process.argv[2] || Object.keys(data.history || {})[0] || '';

async function tryGet(label, url, extraHeaders = {}) {
  try {
    const response = await fetch(url, {
      headers: {
        'User-Agent': UA,
        Referer: `${WEB_BASE}/`,
        Accept: 'application/json, text/plain, */*',
        Cookie: cookie,
        ...extraHeaders,
      },
      signal: AbortSignal.timeout(15000),
    });
    const text = await response.text();
    const head = text.slice(0, 300).replace(/\s+/g, ' ');
    console.log(`\n== ${label} == HTTP ${response.status} len=${text.length}`);
    console.log(head);
    return { status: response.status, text };
  } catch (error) {
    console.log(`\n== ${label} == 失败: ${error.message}`);
    return null;
  }
}

async function tryPost(label, url, body, extraHeaders = {}) {
  try {
    const response = await fetch(url, {
      method: 'POST',
      headers: {
        'User-Agent': UA,
        Referer: `${WEB_BASE}/`,
        Accept: 'application/json, text/plain, */*',
        'Content-Type': 'application/json',
        Cookie: cookie,
        ...extraHeaders,
      },
      body: typeof body === 'string' ? body : JSON.stringify(body),
      signal: AbortSignal.timeout(15000),
    });
    const text = await response.text();
    console.log(`\n== ${label} == HTTP ${response.status} len=${text.length}`);
    console.log(text.slice(0, 300).replace(/\s+/g, ' '));
    return { status: response.status, text };
  } catch (error) {
    console.log(`\n== ${label} == 失败: ${error.message}`);
    return null;
  }
}

function withQuery(url, params = {}) {
  const u = new URL(url);
  for (const [k, v] of Object.entries({ ...WEB_QUERY, ...params })) u.searchParams.set(k, String(v));
  return u.href;
}

console.log('seriesId =', seriesId);

// 账号信息（确认会话还活着）
await tryGet('account/info/v2', withQuery(`${WEB_BASE}/passport/account/info/v2/`));

// —— 候选观看记录接口 ——
// web 端「在看」/历史
await tryGet('web /api/history', withQuery(`${WEB_BASE}/api/history`));
await tryGet('web /api/watch/history', withQuery(`${WEB_BASE}/api/watch/history`));
await tryGet('web /api/progress', withQuery(`${WEB_BASE}/api/progress`));
await tryGet('web /api/user/history', withQuery(`${WEB_BASE}/api/user/history`));
await tryPost('web POST /api/history', `${WEB_BASE}/api/history`, {});

// 抖音系常见路径形态（passport 域与主站都试）
await tryGet('passport /api/history/v2', withQuery('https://passport.hongguoduanju.com/api/history/v2/', {}));

console.log('\ndone');