// 账号登录（扫码）+ 会话 Cookie。
//
// 上游播放取流只对登录账号放行；手机端能看就是因为登录态。
// 登录走红果 passport 的二维码接口（参考实现 account-session.js 同口径）：
//   GET /passport/web/get_qrcode/      → token + base64 二维码
//   GET /passport/web/check_qrconnect/ → 扫码状态；confirmed 时给 redirect_url
//   跟随 redirect_url 拿到 sessionid / sessionid_ss，即为登录态。
// 注意：直接打开 /passport/web/login 页面会返回「非法应用 error_code 22」，
// 因为它要求 passport_jssdk 那一套参数，所以这里自己走接口。
import crypto from 'node:crypto';

const WEB_BASE = 'https://hongguoduanju.com';
const WEB_UA = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36';
const WEB_QUERY = {
  aid: '513755',
  passport_jssdk_version: '3.4.10',
  passport_jssdk_type: 'normal',
  account_sdk_source: 'web',
  is_from_ttaccountsdk: '1',
  language: 'zh',
};
const SESSION_COOKIE_NAMES = ['sessionid', 'sessionid_ss'];
const QR_TTL_MS = 3 * 60 * 1000;

/** 极简 cookie jar：只管写回与拼接。 */
class CookieJar {
  constructor(seed = '') {
    this.map = new Map();
    if (seed) {
      for (const piece of seed.split(';')) {
        const index = piece.indexOf('=');
        if (index > 0) this.map.set(piece.slice(0, index).trim(), piece.slice(index + 1).trim());
      }
    }
  }

  absorb(headers) {
    const list = typeof headers.getSetCookie === 'function' ? headers.getSetCookie() : [];
    for (const line of list) {
      const first = String(line).split(';')[0];
      const index = first.indexOf('=');
      if (index <= 0) continue;
      const name = first.slice(0, index).trim();
      const value = first.slice(index + 1).trim();
      if (name) this.map.set(name, value);
    }
  }

  header() {
    return [...this.map.entries()].map(([name, value]) => `${name}=${value}`).join('; ');
  }

  hasSession() {
    return SESSION_COOKIE_NAMES.some(name => this.map.get(name));
  }
}

async function webGet(pathname, params, jar) {
  const url = new URL(pathname, WEB_BASE);
  for (const [name, value] of Object.entries({ ...WEB_QUERY, ...params })) url.searchParams.set(name, value);
  const cookie = jar.header();
  const response = await fetch(url.href, {
    headers: {
      'User-Agent': WEB_UA,
      Referer: `${WEB_BASE}/`,
      Origin: WEB_BASE,
      Accept: 'application/json, text/javascript',
      ...(cookie ? { Cookie: cookie } : {}),
    },
    redirect: 'manual',
    signal: AbortSignal.timeout(15000),
  });
  jar.absorb(response.headers);
  const text = await response.text();
  if (!text.trim()) throw new Error(`登录接口空响应（HTTP ${response.status}）`);
  let payload;
  try { payload = JSON.parse(text); } catch { throw new Error('登录接口返回非 JSON'); }
  return payload;
}

function dataOf(payload) {
  if (payload?.data && typeof payload.data === 'object') return payload.data;
  return payload || {};
}

const sessions = new Map();

/** 取一张登录二维码。 */
export async function startQrLogin() {
  const jar = new CookieJar();
  const payload = await webGet('/passport/web/get_qrcode/', { next: `${WEB_BASE}/` }, jar);
  const data = dataOf(payload);
  const token = String(data.token || '').trim();
  const source = String(data.qrcode || '').trim();
  if (!token || !source) {
    const message = payload?.message || data.description || '二维码接口返回异常';
    throw new Error(`获取二维码失败：${message}`);
  }
  const image = /^data:image\//i.test(source) ? source : `data:image/png;base64,${source.split('base64,').pop()}`;
  const expire = Number(data.expire_time) || 0;
  const expiresIn = expire > 1_000_000_000
    ? Math.max(0, Math.min(600, expire - Math.floor(Date.now() / 1000)))
    : Math.max(60, Math.min(600, expire || 180));
  const loginId = crypto.randomUUID();
  sessions.set(loginId, { token, jar, expiresAt: Date.now() + Math.min(QR_TTL_MS, expiresIn * 1000) });
  return { loginId, image, expiresIn };
}

/** 跟随 redirect_url 把会话 cookie 收全（最多 5 跳，只允许 hongguoduanju.com）。 */
async function finishRedirect(value, jar) {
  let url = new URL(value, WEB_BASE);
  for (let hop = 0; hop < 5; hop++) {
    if (url.protocol !== 'https:' || !(url.hostname === 'hongguoduanju.com' || url.hostname.endsWith('.hongguoduanju.com'))) {
      throw new Error('登录确认跳转到了不支持的站点');
    }
    const response = await fetch(url.href, {
      headers: { 'User-Agent': WEB_UA, Referer: `${WEB_BASE}/`, Cookie: jar.header() },
      redirect: 'manual',
      signal: AbortSignal.timeout(15000),
    });
    jar.absorb(response.headers);
    const location = response.headers.get('location');
    if ([301, 302, 303, 307, 308].includes(response.status) && location) {
      url = new URL(location, url);
      continue;
    }
    break;
  }
}

/** 用 Cookie 调账号信息接口，确认会话有效。 */
export async function verifySession(cookie) {
  if (!cookie) return false;
  try {
    const response = await fetch(`${WEB_BASE}/passport/account/info/v2/`, {
      headers: {
        'User-Agent': WEB_UA,
        Referer: `${WEB_BASE}/`,
        Accept: 'application/json, text/javascript',
        Cookie: cookie,
      },
      signal: AbortSignal.timeout(12000),
    });
    const text = await response.text();
    if (!text.trim()) return false;
    const data = dataOf(JSON.parse(text));
    return Boolean(data?.user_id_str || data?.user_id || data?.nickname || data?.screen_name);
  } catch {
    return false;
  }
}

/**
 * 轮询扫码状态。
 * @returns {Promise<{ status: 'pending'|'signed-in'|'expired'|'cancelled', cookie?: string }>}
 */
export async function pollQrLogin(loginId) {
  const session = sessions.get(String(loginId));
  if (!session) return { status: 'expired' };
  if (Date.now() > session.expiresAt) {
    sessions.delete(String(loginId));
    return { status: 'expired' };
  }
  const data = dataOf(await webGet('/passport/web/check_qrconnect/', { next: `${WEB_BASE}/`, token: session.token }, session.jar));
  const status = String(data.status || '');
  if (['5', 'expired'].includes(status)) {
    sessions.delete(String(loginId));
    return { status: 'expired' };
  }
  if (!['3', 'confirmed'].includes(status)) return { status: 'pending' };

  if (data.redirect_url) await finishRedirect(String(data.redirect_url), session.jar);
  if (!session.jar.hasSession()) return { status: 'pending' };

  const cookie = session.jar.header();
  const ok = await verifySession(cookie);
  if (!ok) return { status: 'pending' };
  sessions.delete(String(loginId));
  return { status: 'signed-in', cookie };
}

export function cancelQrLogin(loginId) {
  sessions.delete(String(loginId));
  return true;
}
