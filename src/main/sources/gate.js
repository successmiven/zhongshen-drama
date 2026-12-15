// 「其他源」的密码门禁。
//
// 只在本机存 scrypt 派生值（salt 随机 16 字节），不存明文；校验用 timingSafeEqual。
// 解锁状态只在主进程内存里，重启软件后需要重新输入。
import crypto from 'node:crypto';

const KEY_LEN = 32;

export function createPasswordRecord(password) {
  const value = String(password ?? '');
  if (value.length < 4) throw new Error('密码至少 4 位');
  const salt = crypto.randomBytes(16).toString('hex');
  const hash = crypto.scryptSync(value, salt, KEY_LEN).toString('hex');
  return { salt, hash };
}

export function verifyPassword(record, password) {
  if (!record?.salt || !record?.hash) return false;
  const expected = Buffer.from(String(record.hash), 'hex');
  if (expected.length !== KEY_LEN) return false;
  let actual;
  try {
    actual = crypto.scryptSync(String(password ?? ''), String(record.salt), KEY_LEN);
  } catch {
    return false;
  }
  return crypto.timingSafeEqual(actual, expected);
}
