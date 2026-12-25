// 用 node 生成弹幕签名自检向量，供 Kotlin 单测比对
import { buildQuery, signCommentHeaders, newDeviceId } from '../../src/main/core/danmaku-sign.js';
import crypto from 'node:crypto';

const deviceId = '1234567890123456789';
const installId = '9876543210987654321';
const stampMs = 1765000000123;
const nonce = crypto.randomBytes(11);

// buildQuery
const q = buildQuery({ stampMs, deviceId, installId });
console.log('QUERY=' + q);

// 固定 nonce 的三头签名（单独导出验证用）
const fixedNonce = Buffer.from([3, 14, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99]);
const headers = signCommentHeaders({ rawQuery: q, stamp: Math.floor(stampMs / 1000), nonce: fixedNonce });
for (const k of Object.keys(headers).sort()) console.log(k + '=' + headers[k]);

// newDeviceId 范围校验
for (let i = 0; i < 5; i++) {
  const id = newDeviceId();
  console.log('DEVID_LEN=' + id.length + ' OK=' + /^\d{19}$/.test(id));
}
