// 签名回归：hashF13 三分支固定向量 + 六头签名形状。
// 向量取自 sunnysky123/hongguo-web 1.2.2 的自检（PR #23）：
// branch 0 曾因展开循环里 di0 不前进而整段算错，签名被上游判为无效，
// 表现是 HTTP 200 + 0 字节——和「设备被限流」一模一样，所以必须锁住。
// 用法：node scripts/test-sign.mjs
import { hashF13Hex, branchOf, sign } from '../src/main/core/pure-sign.js';
import { buildPlayRequest } from '../src/main/core/app-api.js';

let failures = 0;
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? ` — ${detail}` : ''}`);
  if (!ok) failures += 1;
};

const vectors = [
  ['aid=8662&device_id=700000000000000&ts=1793620000', 1793620000,
    'b93e5ea3f34b2ed5f8ebfecbe8968697bb6cb5c68df4652941caf652a366f2d875118e1b'],
  ['aid=8662&device_id=700000000000000&ts=1793620001', 1793620001, '9453f32d76ec1dc1df9e872f5d57f1957e141939'],
  ['aid=8662&device_id=700000000000000&ts=1793620008', 1793620008, '7f94ed4fe11d6eabf12267334798b66cd57d2845'],
];
for (const [query, ts, want] of vectors) {
  const got = hashF13Hex(query, '{"a":1}', ts);
  check(`hashF13 branch 向量 ts=${ts}`, got === want, got === want ? '' : got);
}

// 六头必须齐全（少一个上游就不认）
const identity = { device_id: '7691432549670718488', iid: '7691432549670718489', cdid: 'x', ttreq: 't' };
const request = buildPlayRequest('7691432601294212120', identity);
const headers = Object.keys(request.headers).map(name => name.toLowerCase());
for (const name of ['x-gorgon', 'x-khronos', 'x-ladon', 'x-argus', 'x-helios', 'x-medusa']) {
  check(`签名头 ${name}`, headers.includes(name));
}
check('query 含 ts 与 _rticket', /[?&]ts=\d+/.test(request.url) && /[?&]_rticket=\d+/.test(request.url));
check('* 不编码（resolution=1280*2772）', request.url.includes('resolution=1280*2772'), request.url.match(/resolution=[^&]*/)?.[0]);
check('branchOf === 0（当前时间戳抖动命中）', branchOf(request.url, Buffer.from(request.body), Number(/[?&]ts=(\d+)/.exec(request.url)[1])) === 0);

// 同一毫秒内连续构造应稳定命中 branch 0（抖动窗口 128ms）
let branchHits = 0;
for (let i = 0; i < 5; i++) {
  const req = buildPlayRequest('7691432601294212120', identity);
  const khronos = Number(/[?&]ts=(\d+)/.exec(req.url)[1]);
  if (branchOf(req.url, Buffer.from(req.body), khronos) === 0) branchHits += 1;
}
check('连续 5 次构造都能命中 branch 0', branchHits === 5, `命中 ${branchHits}/5`);

const signed = sign(request.url, Buffer.from(request.body), Number(/[?&]ts=(\d+)/.exec(request.url)[1]));
check('sign() 输出六项', Object.keys(signed).length === 6, Object.keys(signed).join(','));

console.log(failures ? `\n${failures} 项失败` : '\n全部通过');
process.exit(failures ? 1 : 0);
