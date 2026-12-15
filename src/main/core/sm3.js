const IV = [0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600, 0xa96f30bc, 0x163138aa, 0xe38dee4d, 0xb0fb0e4e];

const rotl = (x, n) => {
  const s = n & 31;
  return ((x << s) | (x >>> (32 - s))) >>> 0;
};

const p0 = x => (x ^ rotl(x, 9) ^ rotl(x, 17)) >>> 0;
const p1 = x => (x ^ rotl(x, 15) ^ rotl(x, 23)) >>> 0;

function compress(v, block) {
  const w = new Array(68);
  for (let i = 0; i < 16; i++) w[i] = block.readUInt32BE(i * 4);
  for (let j = 16; j < 68; j++) {
    w[j] = (p1(w[j - 16] ^ w[j - 9] ^ rotl(w[j - 3], 15)) ^ rotl(w[j - 13], 7) ^ w[j - 6]) >>> 0;
  }
  const w1 = new Array(64);
  for (let j = 0; j < 64; j++) w1[j] = (w[j] ^ w[j + 4]) >>> 0;

  let [a, b, c, d, e, f, g, h] = v;
  for (let j = 0; j < 64; j++) {
    const tj = j < 16 ? 0x79cc4519 : 0x7a879d8a;
    const ss1 = rotl((rotl(a, 12) + e + rotl(tj, j)) >>> 0, 7);
    const ss2 = (ss1 ^ rotl(a, 12)) >>> 0;
    const ff = j < 16 ? (a ^ b ^ c) : ((a & b) | (a & c) | (b & c));
    const gg = j < 16 ? (e ^ f ^ g) : ((e & f) | (~e & g));
    const tt1 = (ff + d + ss2 + w1[j]) >>> 0;
    const tt2 = (gg + h + ss1 + w[j]) >>> 0;
    d = c;
    c = rotl(b, 9);
    b = a;
    a = tt1;
    h = g;
    g = rotl(f, 19);
    f = e;
    e = p0(tt2);
  }
  return [
    (a ^ v[0]) >>> 0, (b ^ v[1]) >>> 0, (c ^ v[2]) >>> 0, (d ^ v[3]) >>> 0,
    (e ^ v[4]) >>> 0, (f ^ v[5]) >>> 0, (g ^ v[6]) >>> 0, (h ^ v[7]) >>> 0,
  ];
}

export function sm3(input) {
  const data = Buffer.isBuffer(input) ? input : Buffer.from(input);
  const bitLength = BigInt(data.length) * 8n;
  const padLength = ((data.length + 9 + 63) & ~63);
  const padded = Buffer.alloc(padLength);
  data.copy(padded);
  padded[data.length] = 0x80;
  padded.writeBigUInt64BE(bitLength, padLength - 8);

  let v = IV.slice();
  for (let off = 0; off < padLength; off += 64) {
    v = compress(v, padded.subarray(off, off + 64));
  }
  const out = Buffer.alloc(32);
  for (let i = 0; i < 8; i++) out.writeUInt32BE(v[i], i * 4);
  return out;
}
