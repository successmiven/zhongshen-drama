import { writeFile } from 'node:fs/promises';
import { execFileSync } from 'node:child_process';
import { registerDevice } from '../src/main/core/device.js';
import { fetchPlayVariants, pickVariant } from '../src/main/core/app-api.js';
import { decryptCencMp4 } from '../src/main/core/mp4.js';

const vid = process.argv[2] || '7678722755537144857';

const identity = await registerDevice();
console.log('device', identity.device_id);
const { variants } = await fetchPlayVariants(vid, identity);
const best = pickVariant(variants, 'auto');
console.log('picked', best.quality, best.codec, best.shortUrl, best.contentKey ? 'encrypted' : 'plain');

const res = await fetch(best.url, { headers: { 'User-Agent': 'Mozilla/5.0' }, signal: AbortSignal.timeout(60000) });
console.log('download HTTP', res.status, res.headers.get('content-length'));
const encrypted = Buffer.from(await res.arrayBuffer());
await writeFile('probe-encrypted.mp4', encrypted);

const started = Date.now();
const plain = decryptCencMp4(encrypted, Buffer.from(best.contentKey, 'hex'));
await writeFile('probe-decrypted.mp4', plain);
console.log('decrypted', encrypted.length, '->', plain.length, 'in', Date.now() - started, 'ms');

for (const file of ['probe-encrypted.mp4', 'probe-decrypted.mp4']) {
  console.log(`\n=== ${file}`);
  try {
    const probe = execFileSync('ffprobe', ['-v', 'error', '-show_entries', 'stream=codec_name,codec_tag_string,width,height,duration', '-of', 'default=nw=1', file], { encoding: 'utf8' });
    console.log(probe.trim());
  } catch (error) {
    console.log('ffprobe failed:', String(error.stderr || error.message).slice(0, 300));
  }
  try {
    execFileSync('ffmpeg', ['-v', 'error', '-i', file, '-f', 'null', '-'], { encoding: 'utf8', stdio: 'pipe' });
    console.log('decode OK');
  } catch (error) {
    console.log('decode FAILED:', String(error.stderr || error.message).slice(0, 300));
  }
}
