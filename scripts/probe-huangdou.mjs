// 黄豆协议探针：验证 AES/HMAC/签名头是否被接受，并找列表接口。
import crypto from 'node:crypto';
import zlib from 'node:zlib';

const HOST = process.env.HD_HOST || 'https://tideember.cc';
const PLATFORM_KEY = '7961beb44246e3012ce228d6b5ced05a';
const VERSION = '2.0.0';

function keyOf(rid) {
  return crypto.createHmac('sha256', PLATFORM_KEY).update(Buffer.from(rid.replace(/-/g, ''), 'hex')).digest();
}

function encrypt(plain, key, iv) {
  const cipher = crypto.createCipheriv('aes-256-cbc', key, iv);
  return Buffer.concat([cipher.update(plain), cipher.final()]);
}

function decrypt(blob, key) {
  if (blob.length < 32) return null;
  const iv = blob.subarray(0, 16);
  const decipher = crypto.createDecipheriv('aes-256-cbc', key, blob.subarray(16));
  return Buffer.concat([decipher.update(blob.subarray(16)), decipher.final()]);
}

async function call(path, data = {}, sessionId = crypto.randomBytes(8).toString('hex'), deviceId = sessionId) {
  const rid = crypto.randomUUID();
  const key = keyOf(rid);
  const iv = crypto.randomBytes(16);
  const plain = zlib.gzipSync(Buffer.from(JSON.stringify({ token: '', deviceId, data })));
  const body = Buffer.concat([iv, encrypt(plain, key, iv)]);
  const time = String(Math.floor(Date.now() / 1000));
  const sign = crypto.createHash('sha256').update(`Dart|${sessionId}|${rid}|${time}|${path}`).digest('hex') + '-' + time;
  const response = await fetch(HOST + '/api' + path, {
    method: 'POST',
    headers: {
      'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36',
      Accept: '*/*',
      Origin: HOST,
      Referer: HOST + '/home',
      'Content-Type': 'application/octet-stream',
      version: VERSION,
      deviceType: 'web',
      requestId: rid,
      sessionId,
      time,
      sign,
    },
    body,
    signal: AbortSignal.timeout(20000),
  });
  const blob = Buffer.from(await response.arrayBuffer());
  let text = '';
  try {
    text = decrypt(blob, key).toString('utf8');
  } catch (error) {
    text = `[decrypt failed: ${error.message}] ` + blob.subarray(0, 120).toString('utf8');
  }
  return { status: response.status, bytes: blob.length, text: text.slice(0, 400) };
}

const session = crypto.randomBytes(8).toString('hex');
for (const path of ['/drama/list', '/drama/home', '/drama/hot', '/drama/recommend', '/drama/category/list', '/drama/index']) {
  try {
    const r = await call(path, {}, session);
    console.log(path, '->', r.status, r.bytes, 'bytes\n ', r.text.replace(/\s+/g, ' ').slice(0, 300));
  } catch (error) {
    console.log(path, '-> ERR', error.message);
  }
  await new Promise(resolve => setTimeout(resolve, 500));
}
