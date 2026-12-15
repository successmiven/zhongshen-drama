import crypto from 'node:crypto';

const SPADE_CONSTANTS = Buffer.from(
  '4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524' +
  'f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58',
  'hex',
);

function base64(value) {
  return Buffer.from(String(value).replace(/-/g, '+').replace(/_/g, '/'), 'base64');
}

function bitCount(value) {
  return value.toString(2).split('1').length - 1;
}

/** spade_a -> 16 字节内容密钥 */
export function deriveContentKey(spadeA) {
  const raw = base64(spadeA);
  if (raw.length < 3) throw new Error('spade_a 过短');
  let len = raw.length - (raw[0] ^ raw[1] ^ raw[2]) + 47;
  len = Math.min(len, raw.length - 1);
  if (len < 33) throw new Error('spade_a 长度无效');
  const work = Buffer.from(raw.subarray(1, 1 + len));
  let a = 85;
  let b = 246;
  for (let i = 0; i < len; i++) {
    const old = work[i];
    const previous = i & 1 ? a : b;
    if (i & 1) a = old; else b = old;
    work[i] = (-21 - bitCount(i) + (previous ^ old)) & 0xff;
  }
  const hex = work.subarray(1, 33).toString('ascii');
  if (!/^[0-9a-f]{32}$/i.test(hex)) throw new Error('App 视频密钥格式无效');
  return Buffer.from(hex, 'hex');
}

/** key_seed 加密的片源 URL -> 明文 URL */
export function decryptSpadeUrl(value, seed) {
  const encoded = String(value || '');
  if (!encoded) return '';
  const raw = base64(encoded);
  if (raw.length < 5) throw new Error('spade URL 密文过短');
  if (raw[0] !== 0xa8 || raw[2] !== 0x01 || raw[3] !== 0x00) throw new Error('spade URL 头部格式不符');
  const cipherLength = Math.floor((raw.length - 4) / 16) * 16;
  if (!cipherLength) throw new Error('spade URL 没有完整密文块');
  const h1 = crypto.createHash('sha512').update(seed).digest();
  const h2 = crypto.createHash('sha512').update(Buffer.concat([h1, SPADE_CONSTANTS])).digest();
  const decipher = crypto.createDecipheriv('aes-128-cbc', h2.subarray(0, 16), h2.subarray(16, 32));
  decipher.setAutoPadding(false);
  let plaintext = Buffer.concat([decipher.update(raw.subarray(4, 4 + cipherLength)), decipher.final()]);
  if (plaintext.length) {
    const padding = plaintext[plaintext.length - 1];
    if (padding >= 1 && padding <= 16 && padding <= plaintext.length) {
      plaintext = plaintext.subarray(0, plaintext.length - padding);
    }
  }
  while (plaintext.length && plaintext[plaintext.length - 1] === 0) {
    plaintext = plaintext.subarray(0, plaintext.length - 1);
  }
  return plaintext.toString('utf8');
}
