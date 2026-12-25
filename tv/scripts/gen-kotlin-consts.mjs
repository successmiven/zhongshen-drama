// 从 PC 版 JS 源码提取协议常量表，生成 Kotlin 常量文件。
// 用法：node scripts/gen-kotlin-consts.mjs <repoRoot> <outDir>
import fs from 'node:fs';
import path from 'node:path';

const [repoRoot, outDir] = process.argv.slice(2);
const core = p => fs.readFileSync(path.join(repoRoot, 'src/main/core', p), 'utf8');

const pureSign = core('pure-sign.js');
const v5 = core('v5-constants.js');
const danmakuSign = core('danmaku-sign.js');
const device = core('device.js');
const spade = core('spade.js');

/** hex 字符串按行折叠成 Kotlin 多行拼接（const val）。 */
function hexConst(name, hex, perLine = 128) {
  const lines = [];
  for (let i = 0; i < hex.length; i += perLine) {
    lines.push(`    "${hex.slice(i, i + perLine)}"`);
  }
  return `    const val ${name}: String =\n${lines.join(' +\n')}\n`;
}

/** int 数组按行折叠。值统一转成有符号十进制（无符号超界的字面量会被 Kotlin 推断为 Long）。 */
function intArray(name, values, perLine = 4) {
  const nums = values.map(v => {
    const n = typeof v === 'string' ? parseInt(v, 16) : v;
    return (n | 0); // |0 把无符号 32 位折成有符号 Int
  });
  const rows = [];
  for (let i = 0; i < nums.length; i += perLine) {
    rows.push('    ' + nums.slice(i, i + perLine).join(', ') + ',');
  }
  return `    val ${name}: IntArray = intArrayOf(\n${rows.join('\n')})\n`;
}

/** 二维小表。 */
function int2(name, rows) {
  const body = rows.map(r => '        intArrayOf(' + r.join(', ') + ')').join(',\n');
  return `    val ${name}: Array<IntArray> = arrayOf(\n${body})\n`;
}

const out = [];
out.push('// 由 scripts/gen-kotlin-consts.mjs 从 PC 版 JS 源码生成，勿手改。');
out.push('package com.zhongshen.hongguotv.core');
out.push('');
out.push('/** 协议常量（十六进制/整数表）。 */');
out.push('object ProtocolConstants {');
out.push('    fun unhex(text: String): ByteArray {');
out.push('        val clean = text.trim()');
out.push('        val out = ByteArray(clean.length / 2)');
out.push('        for (i in out.indices) {');
out.push('            out[i] = ((Character.digit(clean[i * 2], 16) shl 4) or Character.digit(clean[i * 2 + 1], 16)).toByte()');
out.push('        }');
out.push('        return out');
out.push('    }');
out.push('');

// ---- pure-sign.js 常量 ----
const sv = pureSign.match(/const BRANCH2_SV = \[([\s\S]*?)\];/)[1]
  .split(',').map(s => s.trim()).filter(Boolean);
out.push(intArray('BRANCH2_SV', sv));

const ordersHex = [...pureSign.matchAll(/'([0-9a-f]+)'\s*\n?\s*\+\s*'([0-9a-f]+)'/g)]
  .map(m => m[1] + m[2]).join('');
out.push(hexConst('BRANCH2_ORDERS_HEX', ordersHex));

const sboxB64 = pureSign.match(/const SBOX = Buffer\.from\(\s*'([^']+)',\s*'base64'\)/)[1];
out.push(`    const val SBOX_B64: String = "${sboxB64}"`);
out.push('');

const tt02 = pureSign.match(/const tt02 = \[([\s\S]*?)\];/)[1]
  .split(',').map(s => s.trim()).filter(Boolean);
out.push(intArray('TT02', tt02));

const ivV1 = pureSign.match(/const ivV1List = \[([\s\S]*?)\];/)[1]
  .split(',').map(s => s.trim()).filter(Boolean);
out.push(intArray('IV_V1_LIST', ivV1));

// medusa v3 常量
out.push(hexConst('MEDUSA_SIGN_KEY_HEX', pureSign.match(/const MEDUSA_SIGN_KEY = unhex\(\s*'([0-9a-f]+)'/)[1]));
for (const [name, re] of [
  ['MEDUSA_AES_KEY_HEX', /const MEDUSA_AES_KEY = unhex\('([0-9a-f]+)'\)/],
  ['MEDUSA_AES_IV_HEX', /const MEDUSA_AES_IV = unhex\('([0-9a-f]+)'\)/],
  ['MEDUSA_MAGIC16_HEX', /const MEDUSA_MAGIC16 = unhex\('([0-9a-f]+)'\)/],
  ['MEDUSA_MAGIC8_HEX', /const MEDUSA_MAGIC8 = unhex\('([0-9a-f]+)'\)/],
]) out.push(hexConst(name, pureSign.match(re)[1]));

// AesV3 v3 变体查表
const con2 = pureSign.match(/const con2Table = \[([\s\S]*?)\];/)[1];
out.push(int2('AES_CON2_TABLE', con2.split('],').map(s => s.replace(/[\[\]]/g, '').split(',').map(x => parseInt(x.trim(), 10) | 0))));
const order = pureSign.match(/const orderTable = \[([\s\S]*?)\];/)[1];
out.push(int2('AES_ORDER_TABLE', order.split('],').map(s => s.replace(/[\[\]]/g, '').split(',').map(x => parseInt(x.trim(), 10) | 0))));

// ---- v5 常量 ----
out.push(hexConst('V5_MAGIC_HEX', v5.match(/V5_MAGIC = Buffer\.from\('([0-9a-f]+)'/)[1]));
out.push(`    const val V5_LICENSE: String = "${v5.match(/V5_LICENSE = '([^']+)'/)[1]}"`);
out.push(hexConst('V5_SIGN_KEY_HEX', v5.match(/V5_SIGN_KEY = Buffer\.from\('([0-9a-f]+)'/)[1]));
out.push(hexConst('V5_SBOX_HEX', v5.match(/V5_SBOX = Buffer\.from\('([0-9a-f]+)'/)[1]));
const hashTable = v5.match(/V5_HASH_TABLE = \[([\s\S]*?)\];/)[1]
  .split(',').map(s => parseInt(s.trim(), 10));
out.push(intArray('V5_HASH_TABLE', hashTable));

// ---- danmaku-sign.js ----
out.push(hexConst('ARGUS_COMMENT_KEY_HEX', danmakuSign.match(/const ARGUS_KEY = Buffer\.from\('([0-9a-f]+)'/)[1]));

// ---- device.js / spade.js ----
out.push(hexConst('SPADE_CONSTANTS_HEX', spade.match(/const SPADE_CONSTANTS = Buffer\.from\(\s*'([0-9a-f]+)'/)[1]));
out.push(`    const val REGISTER_UA: String = "${device.match(/const REGISTER_UA = '([^']+)'/)[1]}"`);
out.push(`    const val REGISTER_URL: String = "${device.match(/const REGISTER_URL = '([^']+)'/)[1]}"`);

out.push('}');
out.push('');

fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(path.join(outDir, 'ProtocolConstants.kt'), out.join('\n'), 'utf8');
console.log('written', path.join(outDir, 'ProtocolConstants.kt'), out.join('\n').length, 'chars');