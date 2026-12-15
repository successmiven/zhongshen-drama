// 诊断探针：复用 data.json 里已注册的设备身份，实测取流 + 片源可下载性。
// 用法：node scripts/probe-live.mjs <vid> [<vid> ...]
import fs from 'node:fs';
import path from 'node:path';
import { fetchPlayVariants, pickVariant } from '../src/main/core/app-api.js';
import { registerDevice } from '../src/main/core/device.js';
import { fetchWebPlayVariant } from '../src/main/web-api.js';

const DL_UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36';

function loadIdentity() {
  const file = path.join(process.env.APPDATA, '众神短剧OB', 'data', 'data.json');
  const raw = JSON.parse(fs.readFileSync(file, 'utf8'));
  return raw.identity;
}

async function ranged(url, headers = {}, range = 'bytes=0-1') {
  try {
    const response = await fetch(url, { headers: { 'User-Agent': DL_UA, Range: range, ...headers }, signal: AbortSignal.timeout(20000) });
    const total = (() => {
      const m = /bytes\s+\d+-\d+\/(\d+)/i.exec(response.headers.get('content-range') || '');
      return m ? Number(m[1]) : Number(response.headers.get('content-length')) || 0;
    })();
    await response.body?.cancel().catch(() => {});
    return { status: response.status, total, type: response.headers.get('content-type') || '' };
  } catch (error) {
    return { status: 0, total: 0, type: '', error: error.message };
  }
}

const identity = loadIdentity();
console.log('identity device_id =', identity?.device_id, 'ttreq =', identity?.ttreq ? 'yes' : 'no');

// 不带参数时自动从本机片库挑几集来测，方便“一条命令看取流是否正常”。
let vids = process.argv.slice(2);
if (!vids.length) {
  const root = 'C:\\Users\\Administrator\\Videos\\红果短剧';
  const dirs = fs.existsSync(root) ? fs.readdirSync(root, { withFileTypes: true }).filter(d => d.isDirectory()) : [];
  for (const dir of dirs) {
    const metas = fs.readdirSync(path.join(root, dir.name)).filter(n => /^\d{4}\.json$/.test(n)).sort();
    for (const name of metas.slice(0, 2)) {
      try {
        const meta = JSON.parse(fs.readFileSync(path.join(root, dir.name, name), 'utf8'));
        if (meta.vid) vids.push(String(meta.vid));
      } catch {}
    }
    if (vids.length >= 3) break;
  }
  if (!vids.length) vids = ['7691432601294212120'];
  console.log('（未传 vid，自动挑选 %d 集）', vids.length);
}

for (const vid of vids) {
  console.log(`\n===== vid ${vid}`);
  const started = Date.now();
  try {
    const { variants, rawModelKeys } = await fetchPlayVariants(vid, identity, { timeout: 20000, rotateIdentity: async () => registerDevice() });
    console.log(`取流成功 (${Date.now() - started}ms) model keys:`, rawModelKeys.join(','));
    for (const variant of variants) {
      const head = await ranged(variant.url);
      console.log(`  ${String(variant.quality).padEnd(8)} ${variant.codec.padEnd(5)} ${variant.width}x${variant.height} enc=${variant.encrypted ? 'y' : 'n'} bytes=${head.total} status=${head.status} host=${variant.host}`);
      console.log(`    ${variant.shortUrl}`);
    }
    const best = pickVariant(variants, 'auto');
    if (best) console.log('  best ->', best.quality, best.codec, best.shortUrl, 'bytes=', (await ranged(best.url)).total);
  } catch (error) {
    console.log(`取流失败 (${Date.now() - started}ms):`, error.message);
  }

  try {
    const web = await fetchWebPlayVariant('7691333725090483262', vid);
    if (web) {
      const head = await ranged(web.url);
      console.log(`  [web fallback] ${web.quality} bytes=${head.total} status=${head.status} ${web.shortUrl}`);
    } else {
      console.log('  [web fallback] 无直链');
    }
  } catch (error) {
    console.log('  [web fallback] 失败:', error.message);
  }
}
