import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

export function resolveTools(settings = {}) {
  const suffix = process.platform === 'win32' ? '.exe' : '';
  const candidates = [
    settings.ffmpegPath ? path.dirname(settings.ffmpegPath) : '',
    process.resourcesPath ? path.join(process.resourcesPath, 'ffmpeg') : '',
  ].filter(Boolean);
  for (const dir of candidates) {
    const ffmpeg = path.join(dir, `ffmpeg${suffix}`);
    if (!fs.existsSync(ffmpeg)) continue;
    const ffprobe = path.join(dir, `ffprobe${suffix}`);
    return { ffmpeg, ffprobe: fs.existsSync(ffprobe) ? `${dir}${path.sep}ffprobe${suffix}` : `ffprobe${suffix}` };
  }
  return { ffmpeg: `ffmpeg${suffix}`, ffprobe: `ffprobe${suffix}` };
}

export function probeTool(command) {
  try {
    const result = spawnSync(command, ['-version'], { windowsHide: true, timeout: 4000, stdio: 'ignore' });
    return result.status === 0;
  } catch {
    return false;
  }
}

function run(command, args, { onProgress, duration = 0, signal } = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { windowsHide: true });
    let stderr = '';
    let stdout = '';
    const timer = setInterval(() => {}, 1000);
    child.stdout?.on('data', chunk => {
      stdout += chunk.toString();
      if (!onProgress || !duration) return;
      for (const line of stdout.split('\n')) {
        const match = line.match(/^out_time_us=(\d+)/);
        if (match) onProgress(Math.min(1, Number(match[1]) / 1e6 / duration));
      }
    });
    child.stderr?.on('data', chunk => {
      stderr += chunk.toString();
      if (stderr.length > 20000) stderr = stderr.slice(-20000);
    });
    const abort = () => child.kill('SIGKILL');
    signal?.addEventListener('abort', abort, { once: true });
    child.once('error', error => {
      clearInterval(timer);
      signal?.removeEventListener('abort', abort);
      reject(error.code === 'ENOENT' ? new Error('未找到 ffmpeg/ffprobe，请在设置里指定路径') : error);
    });
    child.once('close', code => {
      clearInterval(timer);
      signal?.removeEventListener('abort', abort);
      if (code === 0) resolve({ stdout, stderr });
      else reject(new Error(`ffmpeg 退出码 ${code}：${stderr.split('\n').filter(Boolean).slice(-3).join(' | ')}`));
    });
  });
}

export async function probe(file, settings) {
  const { ffprobe } = resolveTools(settings);
  return new Promise((resolve, reject) => {
    const child = spawn(ffprobe, ['-v', 'error', '-print_format', 'json', '-show_format', '-show_streams', file], { windowsHide: true });
    let out = '';
    let err = '';
    child.stdout.on('data', chunk => { out += chunk; });
    child.stderr.on('data', chunk => { err += chunk; });
    child.once('error', error => reject(error.code === 'ENOENT' ? new Error('未找到 ffprobe') : error));
    child.once('close', code => {
      if (code !== 0) return reject(new Error(err || `ffprobe 退出码 ${code}`));
      try { resolve(JSON.parse(out)); } catch { reject(new Error('ffprobe 输出无法解析')); }
    });
  });
}

export async function transcodeForPlayback(input, output, { settings, onProgress, signal } = {}) {
  const { ffmpeg } = resolveTools(settings);
  const info = await probe(input, settings);
  const duration = Number(info.format?.duration) || 0;
  await run(ffmpeg, [
    '-y', '-hide_banner', '-loglevel', 'error',
    '-i', input,
    '-map', '0:v:0', '-map', '0:a:0?',
    '-c:v', 'libx264', '-preset', 'veryfast', '-crf', '22', '-pix_fmt', 'yuv420p',
    '-c:a', 'aac', '-b:a', '128k',
    '-movflags', '+faststart',
    '-progress', 'pipe:1', '-nostats',
    output,
  ], { onProgress, duration, signal });
  return output;
}

function concatLine(file) {
  return `file '${file.replace(/\\/g, '/').replace(/'/g, "'\\''")}'`;
}

function concatArgs(listFile, output, copy) {
  const args = ['-y', '-hide_banner', '-loglevel', 'error', '-f', 'concat', '-safe', '0', '-i', listFile, '-map', '0:v:0', '-map', '0:a:0?'];
  if (copy) args.push('-c', 'copy');
  else args.push('-c:v', 'libx264', '-preset', 'veryfast', '-crf', '22', '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-b:a', '128k');
  args.push('-progress', 'pipe:1', '-nostats', output);
  return args;
}

function remuxArgs(input, output) {
  return ['-y', '-hide_banner', '-loglevel', 'error', '-i', input,
    '-map', '0:v:0', '-map', '0:a:0?', '-c', 'copy', '-f', 'mpegts', output];
}

// 分集转 TS 只换封装：HEVC 的 SPS/PPS 被搬进带内，后续 concat -c copy 才不会因
// 各集 MP4 的 extradata / 分辨率微差（如 1080x1920 与 1080x1924）而被强制重编码。
// 递归删除在部分 Windows 环境（含安全软件/沙箱）会被静默拦截，逐文件删更可靠。
function removeTree(dir) {
  let entries;
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return;
  }
  for (const entry of entries) {
    const target = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      removeTree(target);
      continue;
    }
    try {
      fs.unlinkSync(target);
    } catch {}
  }
  try {
    fs.rmdirSync(dir);
  } catch {}
}

const REMUX_WORKERS = 3;

export async function mergeEpisodes(files, output, { settings, onProgress, signal, tempDir, durations = [] } = {}) {
  const { ffmpeg } = resolveTools(settings);
  const workDir = tempDir || path.dirname(output);
  const stamp = Date.now();
  const tsDir = path.join(workDir, `merge-${stamp}`);
  fs.mkdirSync(tsDir, { recursive: true });
  const listFile = path.join(tsDir, 'concat.txt');
  const sourceList = path.join(tsDir, 'source.txt');

  const perEpisode = files.map((_, index) => Number(durations[index]) || 0);
  const expected = perEpisode.reduce((sum, value) => sum + value, 0);
  const report = value => onProgress?.(Math.min(1, Math.max(0, value)));
  let warning = '';

  try {
    try {
      const tsFiles = files.map((_, index) => path.join(tsDir, `${String(index + 1).padStart(4, '0')}.ts`));
      let next = 0;
      let done = 0;
      let failure = null;
      const worker = async () => {
        for (;;) {
          const index = next++;
          if (index >= files.length) return;
          if (signal?.aborted) throw new Error('合并已取消');
          try {
            await run(ffmpeg, remuxArgs(files[index], tsFiles[index]), { signal });
          } catch (error) {
            if (signal?.aborted) throw error;
            failure = failure || error;
            return;
          }
          done += 1;
          report((done / files.length) * 0.4);
        }
      };
      await Promise.all(Array.from({ length: Math.min(REMUX_WORKERS, files.length) }, worker));
      if (signal?.aborted) throw new Error('合并已取消');
      if (failure) throw failure;

      fs.writeFileSync(listFile, tsFiles.map(concatLine).join('\n'));
      await run(ffmpeg, [
        '-y', '-hide_banner', '-loglevel', 'error',
        '-f', 'concat', '-safe', '0', '-i', listFile,
        '-map', '0:v:0', '-map', '0:a:0?', '-c', 'copy',
        '-progress', 'pipe:1', '-nostats',
        output,
      ], { duration: expected, signal, onProgress: value => report(0.4 + value * 0.6) });

      const info = await probe(output, settings);
      const actual = Number(info?.format?.duration) || 0;
      const hasVideo = info?.streams?.some(stream => stream.codec_type === 'video');
      if (!actual || !hasVideo) throw new Error('合并结果无法解析');
      if (expected && Math.abs(actual - expected) > Math.max(3, expected * 0.03)) {
        throw new Error(`合并结果时长异常（${actual.toFixed(1)}s / 预期 ${expected.toFixed(1)}s）`);
      }
      return {
        output, compatible: true, lossless: true, episodes: files.length,
        duration: expected || actual, durations: perEpisode, warning,
      };
    } catch (error) {
      if (signal?.aborted) throw error;
      warning = `无损合并失败，已回退重编码（较慢）：${error.message}`;
    }

    fs.writeFileSync(sourceList, files.map(concatLine).join('\n'));
    await run(ffmpeg, concatArgs(sourceList, output, false), {
      duration: expected, signal, onProgress: value => report(0.4 + value * 0.6),
    });
    return {
      output, compatible: false, lossless: false, episodes: files.length,
      duration: expected, durations: perEpisode, warning,
    };
  } finally {
    removeTree(tsDir);
  }
}
