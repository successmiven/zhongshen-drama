import { sm3 } from '../src/main/core/sm3.js';
import { registerDevice } from '../src/main/core/device.js';
import { fetchPlayVariants, pickVariant } from '../src/main/core/app-api.js';
import { writeFile } from 'node:fs/promises';

const vid = process.argv[2] || '7678722755537144857';

function hex(data) { return Buffer.from(data).toString('hex'); }

async function main() {
  console.log('SM3("abc") =', hex(sm3('abc')));
  console.log('expected   = 66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0');

  console.log('\n[1] 注册匿名设备...');
  const identity = await registerDevice();
  console.log('device_id =', identity.device_id);
  console.log('iid       =', identity.iid);
  console.log('cdid      =', identity.cdid);

  console.log('\n[2] 请求 App 片源，vid =', vid);
  const { variants, rawModelKeys } = await fetchPlayVariants(vid, identity);
  console.log('model keys =', rawModelKeys.join(','));
  console.log('variants   =', variants.length);
  for (const v of variants) {
    console.log(`  ${String(v.quality).padEnd(6)} ${v.codec.padEnd(5)} ${v.width}x${v.height} key=${v.encrypted ? 'yes' : 'no '} ${v.host}`);
    console.log(`    ${v.shortUrl}`);
  }
  const best = pickVariant(variants, 'auto');
  if (!best) throw new Error('没有可用片源');
  console.log('\nbest =', best.quality, best.codec, best.shortUrl, 'key=', !!best.contentKey);

  console.log('\n[3] Range 拉取前 2MB 检查是否加密...');
  const res = await fetch(best.url, {
    headers: { 'User-Agent': 'Mozilla/5.0', Range: 'bytes=0-2097151' },
    signal: AbortSignal.timeout(30000),
  });
  console.log('HTTP', res.status, res.headers.get('content-type'), res.headers.get('content-range'));
  const buf = Buffer.from(await res.arrayBuffer());
  console.log('bytes', buf.length);
  for (const type of ['ftyp', 'moov', 'mdat', 'senc', 'saiz', 'encv', 'avc1', 'hvc1']) {
    console.log(`  ${type}:`, buf.indexOf(Buffer.from(type)) >= 0 ? 'found' : '-');
  }
  await writeFile('probe-sample.bin', buf);
  console.log('saved probe-sample.bin');
}

main().catch(error => {
  console.error('\nFAILED:', error.message);
  console.error(error.stack);
  process.exit(1);
});
