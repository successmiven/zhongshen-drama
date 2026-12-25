// 播放签名 v5（Android v04.10.03 Medusa / Helios / Khronos）。
//
// 移植自 N3urda/hongguoTV@18c37c2a（GPL-3.0-only）的 Signer.kt / AesV3.kt，
// 文档见其 kotlin-tv/SIGNING_V5.md：2026-11-16 起旧的 v3 Medusa 请求一律
// 200 + 0 字节，必须换成这一套。
//
// 与 v3 的差别：
//   - hashF13 用固定种子 0x9d4a97c2、96 轮、状态选择 [96,1,3,4,0,6,5,2,0,7,7]、
//     最终校验和额外置 bit5；
//   - 分支要求 (iv & 15) == 12（用 _rticket 抖动命中）；
//   - Medusa v5 报文带 magic / license / 新 signKey，AES 变体用 v5 S-box；
//   - 播放请求头只保留 x-khronos / x-helios / x-medusa（另加正文相关头）。
import crypto from 'node:crypto';
import { gzipSync } from 'node:zlib';
import { sm3 } from './sm3.js';
import { V5_MAGIC, V5_LICENSE, V5_SIGN_KEY, V5_SBOX, V5_HASH_TABLE } from './v5-constants.js';

const u32 = value => Number(value) >>> 0;
const i32 = value => (u32(value) > 0x7fffffff ? u32(value) - 0x100000000 : u32(value));
const md5 = data => crypto.createHash('md5').update(Buffer.from(data)).digest();
const md5Upper = data => crypto.createHash('md5').update(Buffer.from(data)).digest('hex').toUpperCase();

function rol(x, n) {
  const shift = n & 31;
  return u32((u32(x) << shift) | (u32(x) >>> (32 - shift)));
}

function ror(x, n) {
  const shift = n & 31;
  return u32((u32(x) >>> shift) | (u32(x) << (32 - shift)));
}

const le32 = value => {
  const out = Buffer.alloc(4);
  out.writeUInt32LE(u32(value));
  return out;
};

const be32 = value => {
  const out = Buffer.alloc(4);
  out.writeUInt32BE(u32(value));
  return out;
};

const readLe32 = (buffer, offset) => buffer.readUInt32LE(offset >>> 0);
const readBe32 = (buffer, offset) => buffer.readUInt32BE(offset >>> 0);
const readU64Le = (buffer, offset) => buffer.readBigUInt64LE(offset >>> 0);

function xorBytes(a, b) {
  const out = Buffer.alloc(a.length);
  for (let index = 0; index < a.length; index += 1) out[index] = a[index] ^ b[index & (b.length - 1)];
  return out;
}

function varint(value) {
  let n = BigInt.asUintN(64, BigInt(Math.trunc(Number(value))));
  const parts = [];
  while (n > 127n) {
    parts.push(Number(n & 127n) | 128);
    n >>= 7n;
  }
  parts.push(Number(n));
  return Buffer.from(parts);
}

/** proto 字段：type = 'sint'（zigzag varint）| 'float'（4 字节小端）| 其它（长度前缀）。 */
function proto(fields) {
  const chunks = [];
  for (const field of fields) {
    const { tag, value, type } = field;
    if (type === 'sint') {
      const n = BigInt(Math.trunc(Number(value)));
      chunks.push(varint(BigInt(tag) << 3n));
      chunks.push(varint(n < 0n ? -n * 2n - 1n : n * 2n));
    } else if (type === 'float') {
      const buf = Buffer.alloc(4);
      buf.writeFloatLE(Number(value));
      chunks.push(varint((BigInt(tag) << 3n) | 5n), buf);
    } else {
      const bytes = Buffer.isBuffer(value) ? value : Buffer.from(String(value), 'utf8');
      if (bytes.length > 0) {
        chunks.push(varint((BigInt(tag) << 3n) | 2n), varint(bytes.length), bytes);
      }
    }
  }
  return Buffer.concat(chunks);
}

const f = (tag, value, type = 'string') => ({ tag, value, type });

function getIv(initial, data) {
  let value = initial | 0;
  for (let index = 0; index < data.length; index += 1) {
    if ((index & 1) === 0) {
      value = ((value >>> 4) ^ value ^ (value << 6) ^ data[index]) | 0;
    } else {
      value = ((value >>> 7) ^ value ^ (data[index] | (value << 12))) | 0;
      value = ~value;
    }
  }
  return value | 0;
}

const ivOf = (query, body, ts) => getIv(getIv(getIv(0x20230928, query), body), le32(ts));

/** v5 分支要求 (iv & 15) === 12。 */
function branchV5(query, body, ts) {
  return (ivOf(sm3(Buffer.from(query)), body ? md5(body) : Buffer.alloc(16), ts) & 15) === 12 ? 0 : 1;
}

function sumMd5(data) {
  let check = 0x20220420 | 0;
  for (let index = 0; index < 12; index += 1) {
    const temp = (check >>> ((index & 1) === 0 ? 3 : 5)) ^ check;
    if ((index & 1) === 0) check = (data[index] ^ (check << 7)) | 0;
    else check = ~(data[index] | (check << 11));
    check = (check ^ temp) | 0;
  }
  return ((check | 4) ^ 0x1000000) | 0;
}

/** v5 的 hashF13：固定种子 + 96 轮 + 校验和置 bit5。 */
function hashF13V5(query, body, ts) {
  const ivV1 = 0x9d4a97c2 | 0;
  const count = (ivV1 + ts) | 0;
  const table = V5_HASH_TABLE.map(value => ror(value, (count + 1) & 255));
  const shift = (count + 2) & 7;
  const pad = Buffer.from([0xfa, 0x45, 0x61, 0xd7].map(value => ((value | (value << 8)) >>> shift) & 0xff));
  const data = Buffer.concat([
    query, body, le32(ts), pad, Buffer.from('00000000000001a0', 'hex'),
  ]);
  const words = [];
  for (let offset = 0; offset + 4 <= data.length; offset += 4) words.push(readBe32(data, offset));
  // 参考实现里扩展轮取的是「上一轮的 di[i+1]」，等价于让 di0 每轮前进一格。
  let di0 = words[0];
  let wordCount = words.length;
  for (let index = 0; index < 112; index += 1) {
    const x = words[index + 1] | 0;
    const y = words[index + 14] | 0;
    words.push((di0 + words[index + 9]
      + (rol(x, 14) ^ rol(x, 25) ^ (x >>> 3))
      + (rol(y, 13) ^ rol(y, 15) ^ (y >>> 10))) | 0);
    wordCount += 1;
    di0 = x;
  }
  const initial = [
    i32(0x7aba4fc8), i32(0x67166507), i32(0x6403fa00), i32(0x340f512f),
    i32(984304912), i32(3005047866), i32(2874125293), i32(2152413264),
  ].map(value => ror(value, count));
  const chosen = [96, 1, 3, 4, 0, 6, 5, 2, 0, 7, 7];
  const state = initial.slice();
  for (let index = 0; index < chosen[0]; index += 1) {
    const base = (ivV1 + index) | 0;
    const n1 = ((state[chosen[3]] ^ state[chosen[4]]) & state[chosen[1]]) ^ state[chosen[3]];
    const n2 = rol(state[chosen[1]], 26) ^ rol(state[chosen[1]], 21) ^ rol(state[chosen[1]], 7);
    const n4 = (words[base & 127] + n1 + n2 + table[base & 63] + state[chosen[5]]) | 0;
    const n5 = rol(state[chosen[2]], 30) ^ rol(state[chosen[2]], 19) ^ rol(state[chosen[2]], 10);
    const n6 = (state[chosen[2]] & state[chosen[6]]) | ((state[chosen[2]] | state[chosen[6]]) & state[chosen[7]]);
    const old = state[chosen[9]];
    const moved = state.splice(7, 1)[0];
    state.unshift(moved);
    state[chosen[10]] = (n5 + n6 + n4) | 0;
    state[chosen[8]] = (old + n4) | 0;
  }
  const chunks = [];
  for (let index = 0; index < 8; index += 1) chunks.push(be32((state[index] + initial[index]) | 0));
  const ret = Buffer.concat(chunks);
  const folded = Buffer.alloc(16);
  for (let index = 0; index < 16; index += 1) folded[index] = ret[index] ^ ret[index + 16];
  return Buffer.concat([folded, le32((sumMd5(folded) | 0x20) | 0)]);
}

function xmxor(data, key) {
  const encoded = new Array(data.length).fill(0);
  for (let index = 0; index < data.length; index += 1) {
    const at = (index * 4) & 28;
    const d0 = key[at];
    const d1 = key[at + 1];
    const v = data[index];
    let d2 = ((((v << 4) | (v >>> 4)) & 255) + d0) & 255;
    d2 = (~d2 ^ d1) & 255;
    d2 = (((d2 & 255) << 3) | ((d2 & 255) >>> 5)) & 255;
    d2 = (d2 + d1) & 255;
    d2 = (d2 ^ d0) & 255;
    encoded[data.length - index - 1] = ~d2 & 255;
  }
  const last = encoded[encoded.length - 1] ^ encoded[encoded.length - 2];
  const first = encoded[0];
  encoded[0] = ((~last & 255) + first) & 255;
  encoded[1] = ((encoded[0] ^ encoded[encoded.length - 1] ^ 254) + encoded[1]) & 255;
  encoded[2] = (encoded[2] + (((last - first) ^ ((((encoded[1] << 3) | (encoded[1] >>> 5)) & 255)) ^ 2)) ) & 255;
  for (let index = 0; index < encoded.length - 4; index += 1) {
    const temp = ((((encoded[index + 2] << 3) | (encoded[index + 2] >>> 5)) & 255) ^ encoded[index + 1] ^ (index + 3)) & 255;
    encoded[index + 3] = ((~temp & 255) + encoded[index + 3]) & 255;
  }
  encoded[encoded.length - 1] = encoded[encoded.length - 1] ^ encoded[encoded.length - 2];
  let sum = 0;
  for (let index = 1; index < encoded.length; index += 1) sum += encoded[index];
  encoded[0] = ((encoded[0] ^ encoded[1]) + sum) & 255;
  return Buffer.from(encoded);
}

const V5_Con = [[2, 0, 3, 1], [1, 3, 2, 0], [3, 2, 1, 0], [2, 3, 1, 0]];
const V5_Order = [
  [0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11],
  [0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7],
  [0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7],
  [0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7],
];
const V5_Initial = [i32(0xbbb5de72), i32(0xd4638d5b), i32(0x92a5f73b), i32(0x89f8a1c9)];

class AesV3 {
  constructor(key, timestamp, v5 = false) {
    this.v5 = v5;
    this.word = timestamp & 3;
    this.box = (v5 ? V5_SBOX : V5_SBOX).subarray(this.word * 256, (this.word + 1) * 256);
    this.con = V5_Con[this.word];
    this.order = V5_Order[this.word];
    const initial = V5_Initial[this.word];
    const expanded = Buffer.concat([le32(initial), le32(initial), le32(initial), le32(initial)]);
    const state = new Array(48).fill(0);
    const mixed = xorBytes(expanded, key);
    for (let index = 0; index < 16; index += 1) state[index] = mixed[index];
    let rounds = 8;
    for (let index = 4; index < 12; index += 1) {
      const at = 4 * (index - 1);
      let a = state[at];
      let b = state[at + 1];
      let c = state[at + 2];
      let d = state[at + 3];
      if ((index & 3) === 0) {
        const t = ((initial >> (rounds & 24)) ^ this.box[b]) & 255;
        b = this.box[c];
        c = this.box[d];
        d = this.box[a];
        a = t;
      }
      rounds += 2;
      state[at + 4] = (a ^ state[at - 12]) & 255;
      state[at + 5] = (b ^ state[at - 11]) & 255;
      state[at + 6] = (c ^ state[at - 10]) & 255;
      state[at + 7] = (d ^ state[at - 9]) & 255;
    }
    this.keys = [];
    for (let index = 0; index < 12; index += 1) this.keys.push(state.slice(index * 4, index * 4 + 4));
  }

  block(value) {
    const rows = [0, 1, 2, 3].map(i => [0, 1, 2, 3].map(j => value[i * 4 + j]));
    const addCon = offset => {
      for (let i = 0; i < 4; i += 1) {
        for (let j = 0; j < 4; j += 1) rows[i][j] ^= this.keys[offset + i][this.con[j]];
      }
    };
    addCon(0);
    for (let round = 1; round <= 2; round += 1) {
      for (let i = 0; i < 4; i += 1) for (let j = 0; j < 4; j += 1) rows[i][j] = this.box[rows[i][j]];
      const before = rows.map(row => row.slice());
      for (let i = 0; i < 4; i += 1) rows[i] = before[this.con[i]].slice();
      const flat = rows.flat();
      for (let i = 0; i < 16; i += 1) rows[(i / 4) | 0][i % 4] = flat[this.order[i]];
      if (round === 1) {
        for (let i = 0; i < 4; i += 1) {
          const old = rows[i].slice();
          rows[i] = [0, 1, 2, 3].map(k => old[this.con[k]]);
        }
        const xt = x => (((x << 1) ^ ((x & 128) !== 0 ? 0x1b : 0)) & 255);
        for (let i = 0; i < 4; i += 1) {
          const t = rows[0][i] ^ rows[1][i] ^ rows[2][i] ^ rows[3][i];
          const u = rows[0][i];
          rows[0][i] = (rows[0][i] ^ t ^ xt(rows[0][i] ^ rows[1][i])) & 255;
          rows[1][i] = (rows[1][i] ^ t ^ xt(rows[1][i] ^ rows[2][i])) & 255;
          rows[2][i] = (rows[2][i] ^ t ^ xt(rows[2][i] ^ rows[3][i])) & 255;
          rows[3][i] = (rows[3][i] ^ t ^ xt(rows[3][i] ^ u)) & 255;
        }
      }
      addCon(round * 4);
    }
    for (let i = 0; i < 4; i += 1) for (let j = 0; j < 4; j += 1) rows[i][j] ^= this.keys[4 + i][j];
    return Buffer.from(rows.flat().map(item => item & 255));
  }

  encrypt(source, iv) {
    if (source.length < 248) throw new Error(`AesV3 需要至少 248 字节，收到 ${source.length}`);
    const plaintext = Buffer.alloc(32);
    const wire = [6, 5, 3, 4, 2, 7, 1, 0];
    const compact = [1, 7, 3, 6, 2, 0, 4, 5];
    for (let i = 0; i < 31; i += 1) {
      for (let j = 0; j < 8; j += 1) {
        plaintext[i] |= ((source[i * 8 + j] >>> wire[j]) & 1) << compact[j];
      }
    }
    plaintext[31] = 1;
    const first = this.block(xorBytes(plaintext.subarray(0, 16), iv));
    const key = Buffer.concat([first, this.block(xorBytes(plaintext.subarray(16, 32), first))]);
    const out = Buffer.from(source);
    for (let i = 0; i < 31; i += 1) {
      for (let j = 0; j < 8; j += 1) {
        const at = i * 8 + j;
        out[at] = ((out[at] & ~(1 << wire[j])) | (((key[i] >>> compact[j]) & 1) << wire[j])) & 255;
      }
    }
    return Buffer.concat([Buffer.from([key[key.length - 1]]), out]);
  }
}

function ror64(value, bits) {
  const n = BigInt(bits & 63);
  return BigInt.asUintN(64, (value >> n) | (value << (64n - n)));
}

function heliosV5(ts) {
  const random = (Math.random() * 4294967296) | 0;
  const ascii = Buffer.from(md5(Buffer.concat([le32(random), Buffer.from('8662')])).toString('hex'), 'latin1');
  const words = [0, 1, 2, 3].map(index => readU64Le(ascii, index * 8));
  const table = [words[0]];
  let b0 = words.shift();
  let b8 = words.shift();
  for (let index = 0; index < 34; index += 1) {
    let x8 = BigInt.asUintN(64, ror64(b8, 8) + b0) ^ BigInt(index);
    words.push(x8);
    x8 = x8 ^ ror64(b0, 61);
    table.push(x8);
    b0 = x8;
    b8 = words.shift();
  }
  const text = Buffer.from(`${ts}-${V5_LICENSE}-8662`);
  const padding = 16 - (text.length % 16);
  const data = Buffer.concat([text, Buffer.alloc(padding, padding)]);
  const out = [le32(random)];
  for (let at = 0; at < data.length; at += 16) {
    let a = readU64Le(data, at);
    let b = readU64Le(data, at + 8);
    for (let index = 0; index < 34; index += 1) {
      b = table[index] ^ BigInt.asUintN(64, a + ror64(b, 8));
      a = b ^ ror64(a, 61);
    }
    const buf = Buffer.alloc(16);
    buf.writeBigUInt64LE(BigInt.asUintN(64, a), 0);
    buf.writeBigUInt64LE(BigInt.asUintN(64, b), 8);
    out.push(buf);
  }
  return Buffer.concat(out).toString('base64');
}

function medusaV5(url, body, ts, who, field21 = 369) {
  const query = sm3(Buffer.from(url.slice(url.indexOf('?') + 1)));
  const f13 = hashF13V5(query, body ? md5(body) : Buffer.alloc(16), ts);
  // 2026-11-25 上游要求：flags 不再是全零，设备信封补到字段 38（共 36 个已观测字段），
  // 且 f5/f16 放 25 位设备令牌（'A' + 24 位 processNonce）。
  const flags = Buffer.from('4480000000000000', 'hex');
  const version = who.version_name;
  const brand = who.device_brand && who.device_brand.length ? who.device_brand : 'HONOR';
  const type = who.device_type;
  const envLaunch = 100 + Math.floor(Math.random() * 21);
  const envPid = 10001 + Math.floor(Math.random() * 2000);
  const deviceInfo = proto([
    f(1, 1, 'sint'), f(2, 2, 'sint'), f(3, '8662'), f(4, who.device_id),
    f(5, deviceToken()), f(6, '!noperm!'),
    f(7, -888888, 'sint'), f(8, -888888, 'sint'), f(9, 3, 'sint'), f(10, -888888, 'sint'),
    f(11, '!notset!'), f(12, 'Asia/Shanghai,8'), f(13, 'zh_CN'), f(14, 4, 'sint'),
    f(16, 0, 'float'), f(17, 0, 'float'), f(18, 0, 'float'),
    f(19, 0, 'float'), f(20, 0, 'float'), f(21, 0, 'float'),
    f(22, who.os_version), f(23, 41, 'sint'), f(24, 36, 'sint'),
    f(25, processStarted, 'sint'), f(26, processStarted, 'sint'),
    f(27, processStarted, 'sint'), f(28, Date.now(), 'sint'),
    f(29, -1, 'sint'), f(30, type), f(31, brand), f(32, type), f(33, type),
    f(34, brand), f(35, brand), f(36, brand), f(38, 31, 'sint'),
  ]);
  const env = proto([
    f(1, envLaunch, 'sint'), f(2, 247235599, 'sint'), f(3, 247235596, 'sint'),
    f(5, 7, 'sint'), f(6, 'v04.10.03.04-bugfix'), f(7, envPid, 'sint'),
    f(8, who.channel), f(12, deviceInfo),
    f(13, proto([f(1, ts, 'sint'), f(2, -2, 'sint'), f(4, 200, 'sint')])),
    f(14, version),
  ]);
  const message = proto([
    f(1, V5_MAGIC), f(2, 5, 'sint'), f(3, (Math.random() * 4294967296) | 0, 'sint'),
    f(4, '8662'), f(5, who.device_id), f(6, V5_LICENSE),
    f(7, version), f(8, 'v04.10.03-ml-android'), f(9, i32(0x040a0300), 'sint'),
    f(10, flags), f(12, ts, 'sint'), f(13, f13), f(14, query.subarray(0, 6)),
    f(15, proto([f(1, 305, 'sint'), f(2, 4, 'sint'), f(3, 694367, 'sint'), f(5, 1621072674, 'sint')])),
    f(16, deviceToken()),
    f(17, ts, 'sint'), f(20, 'none'), f(21, field21, 'sint'), f(23, env),
    f(24, '{"cmr":16777216,"cmr2":16777216,"un_h":11,"vpn":0,"kd":0,"dyn":"","do":1,"tk":true}'),
  ]);
  const nonce = (Math.random() * 4294967296) | 0;
  const key = V5_SIGN_KEY;
  const hash = sm3(Buffer.concat([key, le32(nonce), key]));
  const high = (nonce >>> 16) & 255;
  const seed = le32(~(((high << 11) | (nonce >>> 24)) ^ (high >>> 5) ^ high));
  const transformed = Buffer.from(Buffer.concat([flags, xmxor(message, hash)]).reverse());
  for (let index = 0; index < transformed.length; index += 1) {
    transformed[index] ^= seed[(~index) & 3];
  }
  const check = 0x18000001 | ((query[0] & 63) << 14) | ((f13[0] & 63) << 8);
  const packed = Buffer.concat([
    Buffer.from([0xca]),
    le32((Math.random() * 4294967296) | 0),
    le32(check),
    transformed,
    Buffer.from([(nonce >>> 16) & 255, (nonce >>> 24) & 255]),
  ]);
  const encrypted = new AesV3(md5(key.subarray(0, 16)), ts, true)
    .encrypt(packed, md5(key.subarray(16, 32)));
  const prefix = Buffer.concat([le32(5), V5_MAGIC]);
  const tsBytes = le32(ts);
  for (let index = 0; index < prefix.length; index += 1) prefix[index] ^= tsBytes[index & 3];
  return Buffer.concat([
    prefix,
    Buffer.from([nonce & 255, (nonce >>> 8) & 255, 0, 1]),
    encrypted,
  ]).toString('base64');
}

const processStarted = Date.now();
let cachedNonce = '';
function deviceToken() {
  const value = nonceBase64();
  return value.length === 25 && value.startsWith('A') ? value : 'A' + (value + 'AAAAAAAAAAAAAAAAAAAAAAAA').slice(0, 24);
}

function nonceBase64() {
  if (!cachedNonce) {
    cachedNonce = crypto.randomBytes(16).toString('base64')
      .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }
  return cachedNonce;
}

// 2026-11-26 起播放走 reading.snssdk.com 的 preload 端点（旧 sinfonlinea/player/v1 已停发）
const V5_HOST = 'reading.snssdk.com';
const V5_PATH = '/novel/player/multi_video_model/preload/v1';
// 与 VendorConstants.PLAYER_UA 一致（签名后仍用它，覆盖 okhttp 默认 UA）
// currentApp 协议用 okhttp 默认 UA（服务端按这个形态放行）
const V5_UA = 'okhttp/4.12.0';

function encodeValue(value) {
  return encodeURIComponent(String(value)).replace(/%7E/g, '~');
}

/**
 * 构造 v5 播放请求。
 * @param {string} vid 分集 id
 * @param {{device_id:string, iid:string, cdid:string}} identity 注册身份
 * @param {{host?:string}} options
 */
export function buildPlaybackV5(vid, identity, overrides = {}) {
  const { host = V5_HOST, ua = V5_UA, values: valueOverride = null, scene = 'preload', level = 2, pathOverride = null, field21 = 369, bodyJson = null } = overrides;
  const ids = Array.isArray(vid) ? vid.map(String) : [String(vid)];
  const payload = bodyJson ? JSON.stringify(bodyJson) : JSON.stringify({
    biz_param: {
      detail_page_version: 0,
      device_level: level,
      disable_digg_stat: false,
      disable_video_relate_book: false,
      need_all_video_definition: true,
      need_mp4_align: false,
      use_os_player: false,
      use_server_dns: false,
      video_platform: 1024,
    },
    mixed_video_id_map: { 1004: ids },
    dr_scene: scene,
  });
  const body = gzipSync(Buffer.from(payload, 'utf8'));
  const now = Date.now();
  const ts = Math.floor(now / 1000);

  const values = valueOverride || {
    aid: '8662',
    app_name: 'novelread',
    version_code: '74532',
    version_name: '7.4.5.32',
    update_version_code: '74532',
    manifest_version_code: '74532',
    os: 'android',
    ssmix: 'a',
    channel: 'update_64',
    device_platform: 'android',
    device_type: '25053RT47C',
    device_brand: 'Redmi',
    os_version: '16',
    os_api: '36',
    ac: 'wifi',
    language: 'zh',
    host_abi: 'arm64-v8a',
    iid: identity.iid,
    cdid: identity.cdid,
    device_id: identity.device_id,
    device_brand: 'Redmi',
  };

  // 用 _rticket 抖动把 v5 分支（iv & 15 == 12）撞出来，最多 1024 次。
  let query = '';
  let ticket = now;
  let hit = false;
  for (let offset = 0; offset < 1024; offset += 1) {
    ticket = now + offset;
    const pairs = Object.entries({ ...values, _rticket: String(ticket) })
      .map(([key, value]) => `${encodeValue(key)}=${encodeValue(value)}`);
    query = pairs.join('&');
    if (branchV5(query, body, ts) === 0) { hit = true; break; }
  }
  if (!hit) throw new Error('无法生成 v5 播放签名（1024 次抖动仍未命中分支 12）');

  const url = `https://${host}${pathOverride || V5_PATH}?${query}`;
  return {
    url,
    body,
    headers: {
      'User-Agent': ua,
      Accept: 'application/json',
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Encoding': 'gzip',
      'x-ss-stub': md5Upper(body),
      'x-khronos': String(ts),
      'x-helios': heliosV5(ts),
      'x-medusa': medusaV5(url, body, ts, values, field21),
    },
  };
}

export { V5_HOST, V5_PATH, hashF13V5, branchV5, AesV3 };
