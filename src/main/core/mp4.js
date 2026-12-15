import crypto from 'node:crypto';
import fsp from 'node:fs/promises';

const CONTAINERS = new Set(['moov', 'trak', 'mdia', 'minf', 'stbl', 'edts', 'dinf', 'udta', 'meta']);
const CENC_BOXES = new Set(['senc', 'saio', 'saiz', 'sgpd', 'sbgp']);

function parseBoxes(data, start, end) {
  const boxes = [];
  let offset = start;
  while (offset + 8 <= end) {
    let size = data.readUInt32BE(offset);
    const type = data.subarray(offset + 4, offset + 8).toString('latin1');
    let header = 8;
    if (size === 1) {
      size = Number(data.readBigUInt64BE(offset + 8));
      header = 16;
    } else if (size === 0) {
      size = end - offset;
    }
    if (size < header || offset + size > end) break;
    const children = CONTAINERS.has(type) ? parseBoxes(data, offset + header, offset + size) : null;
    boxes.push({ type, offset, size, header, children });
    offset += size;
  }
  return boxes;
}

function aesEcbEncrypt(key, data) {
  const cipher = crypto.createCipheriv('aes-128-ecb', key, null);
  cipher.setAutoPadding(false);
  return Buffer.concat([cipher.update(data), cipher.final()]);
}

function decryptSample(key, nonce, cipherText) {
  if (!cipherText.length) return Buffer.alloc(0);
  const blocks = Math.ceil(cipherText.length / 16);
  const counterBlocks = Buffer.alloc(blocks * 16);
  for (let i = 0; i < blocks; i++) {
    nonce.copy(counterBlocks, i * 16, 0, 8);
    counterBlocks.writeBigUInt64BE(BigInt(i), i * 16 + 8);
  }
  const keystream = aesEcbEncrypt(key, counterBlocks);
  const plain = Buffer.alloc(cipherText.length);
  for (let i = 0; i < cipherText.length; i++) plain[i] = cipherText[i] ^ keystream[i];
  return plain;
}

function walk(box, visit) {
  for (const child of box.children || []) {
    visit(child);
    walk(child, visit);
  }
}

function rebuildMoov(data, topBoxes) {
  const moov = topBoxes.find(box => box.type === 'moov');
  if (!moov) throw new Error('MP4 缺少 moov');

  const clone = box => ({
    type: box.type,
    offset: box.offset,
    size: box.size,
    header: box.header,
    children: box.children ? box.children.map(clone) : null,
  });

  const prune = box => {
    if (!box.children) return box;
    box.children = box.children.filter(child => !CENC_BOXES.has(child.type)).map(prune);
    return box;
  };

  const tree = prune(clone(moov));
  const patches = new Map();

  walk(tree, box => {
    if (box.type !== 'stsd') return;
    const content = box.offset + 8;
    const count = data.readUInt32BE(content + 4);
    let pointer = content + 8;
    const entries = [];
    for (let i = 0; i < count; i++) {
      const entrySize = data.readUInt32BE(pointer);
      const entryType = data.subarray(pointer + 4, pointer + 8).toString('latin1');
      if (entryType === 'encv' || entryType === 'enca') {
        const headerSize = entryType === 'encv' ? 78 : 28;
        const children = parseBoxes(data, pointer + 8 + headerSize, pointer + entrySize);
        let newType = 'mp4a';
        if (entryType === 'encv') {
          const sinf = children.find(child => child.type === 'sinf');
          const frma = sinf && parseBoxes(data, sinf.offset + sinf.header, sinf.offset + sinf.size)
            .find(child => child.type === 'frma');
          const original = frma && frma.size === frma.header + 4
            ? data.toString('latin1', frma.offset + frma.header, frma.offset + frma.header + 4)
            : null;
          const hasAvc = children.some(child => child.type === 'avcC');
          const hasHevc = children.some(child => child.type === 'hvcC');
          newType = original || (hasAvc && !hasHevc ? 'avc1' : hasHevc && !hasAvc ? 'hvc1' : null);
          if (!['avc1', 'avc3', 'hvc1', 'hev1'].includes(newType) ||
              (newType.startsWith('avc') ? !hasAvc || hasHevc : !hasHevc || hasAvc)) {
            throw new Error('无法确定加密视频的原始编码');
          }
        }
        const entry = Buffer.alloc(8 + headerSize);
        entry.write(newType, 4, 4, 'latin1');
        data.copy(entry, 8, pointer + 8, pointer + 8 + headerSize);
        const extra = Buffer.concat(children.filter(child => child.type !== 'sinf')
          .map(child => data.subarray(child.offset, child.offset + child.size)));
        const full = Buffer.concat([entry, extra]);
        full.writeUInt32BE(full.length, 0);
        entries.push(full);
      } else {
        entries.push(data.subarray(pointer, pointer + entrySize));
      }
      pointer += entrySize;
    }
    const header = Buffer.alloc(16);
    data.copy(header, 0, box.offset, content + 8);
    header.writeUInt32BE(entries.length, 12);
    const stsd = Buffer.concat([header, ...entries]);
    stsd.writeUInt32BE(stsd.length, 0);
    patches.set(box.offset, stsd);
  });

  const serialize = box => {
    if (!box.children) return patches.get(box.offset) || data.subarray(box.offset, box.offset + box.size);
    const body = Buffer.concat(box.children.map(serialize));
    const header = Buffer.alloc(box.header);
    data.copy(header, 0, box.offset, box.offset + box.header);
    if (box.header === 8) header.writeUInt32BE(8 + body.length, 0);
    else {
      header.writeUInt32BE(1, 0);
      header.writeBigUInt64BE(BigInt(16 + body.length), 8);
    }
    return Buffer.concat([header, body]);
  };

  const rebuilt = serialize(tree);
  const delta = moov.size - rebuilt.length;
  if (delta) {
    walk(tree, box => {
      if (box.type !== 'stco') return;
      const count = data.readUInt32BE(box.offset + 12);
      for (let i = 0; i < count; i++) {
        const value = data.readUInt32BE(box.offset + 16 + i * 4);
        if (value >= delta) data.writeUInt32BE(value - delta, box.offset + 16 + i * 4);
      }
    });
    return serialize(tree);
  }
  return rebuilt;
}

function tableBox(boxes, type) {
  return (boxes || []).find(box => box.type === type);
}

function collectSampleInfo(stbl, data) {
  const stsz = tableBox(stbl.children, 'stsz');
  const stco = tableBox(stbl.children, 'stco');
  const stsc = tableBox(stbl.children, 'stsc');
  const senc = tableBox(stbl.children, 'senc');
  if (!stsz || !stco || !stsc) return null;

  const sampleSize = data.readUInt32BE(stsz.offset + 12);
  const sampleCount = data.readUInt32BE(stsz.offset + 16);
  const sizes = sampleSize === 0
    ? Array.from({ length: sampleCount }, (_, i) => data.readUInt32BE(stsz.offset + 20 + i * 4))
    : new Array(sampleCount).fill(sampleSize);

  const chunkCount = data.readUInt32BE(stco.offset + 12);
  const chunkOffsets = Array.from({ length: chunkCount }, (_, i) => data.readUInt32BE(stco.offset + 16 + i * 4));

  const stscCount = data.readUInt32BE(stsc.offset + 12);
  const stscRows = Array.from({ length: stscCount }, (_, i) => [
    data.readUInt32BE(stsc.offset + 16 + i * 12),
    data.readUInt32BE(stsc.offset + 20 + i * 12),
  ]);

  const chunkSamples = {};
  for (let i = 0; i < stscRows.length; i++) {
    const first = stscRows[i][0];
    const perChunk = stscRows[i][1];
    const next = i + 1 < stscRows.length ? stscRows[i + 1][0] : chunkCount + 1;
    for (let ci = first - 1; ci < next - 1; ci++) chunkSamples[ci] = perChunk;
  }

  const offsets = [];
  let sampleIndex = 0;
  for (let ci = 0; ci < chunkCount; ci++) {
    let offset = chunkOffsets[ci];
    const perChunk = chunkSamples[ci] || 1;
    for (let s = 0; s < perChunk && sampleIndex < sampleCount; s++) {
      offsets.push(offset);
      offset += sizes[sampleIndex];
      sampleIndex++;
    }
  }

  const ivs = [];
  if (senc) {
    const count = data.readUInt32BE(senc.offset + 12);
    for (let i = 0; i < count; i++) {
      ivs.push(Buffer.from(data.subarray(senc.offset + 16 + i * 8, senc.offset + 24 + i * 8)));
    }
  }
  return { sizes, offsets, ivs };
}

export function decryptCencMp4(input, key) {
  const data = Buffer.from(input);
  const total = data.length;
  const top = parseBoxes(data, 0, total);
  if (!top.find(box => box.type === 'moov')) throw new Error('MP4 缺少 moov box');

  const stbls = [];
  const visit = box => {
    if (box.type === 'stbl') stbls.push(box);
    for (const child of box.children || []) visit(child);
  };
  top.forEach(visit);

  const tracks = stbls.map(stbl => collectSampleInfo(stbl, data)).filter(Boolean);
  if (!tracks.length) throw new Error('MP4 未找到样本表');

  for (const track of tracks) {
    for (let i = 0; i < track.offsets.length; i++) {
      const offset = track.offsets[i];
      const size = track.sizes[i];
      if (offset + size > total) continue;
      if (i >= track.ivs.length) continue;
      const plain = decryptSample(key, track.ivs[i].subarray(0, 8), data.subarray(offset, offset + size));
      plain.copy(data, offset);
    }
  }

  const moov = top.find(box => box.type === 'moov');
  const newMoov = rebuildMoov(data, top);
  const out = [];
  for (let offset = 0; offset < total;) {
    let size = data.readUInt32BE(offset);
    const type = data.subarray(offset + 4, offset + 8).toString('latin1');
    if (size === 1) size = Number(data.readBigUInt64BE(offset + 8));
    else if (size === 0) size = total - offset;
    out.push(type === 'moov' ? newMoov : data.subarray(offset, offset + size));
    offset += size;
  }
  return Buffer.concat(out);
}

/**
 * 只读 mvhd 解析时长（秒），避免为了拿时长而额外拉起 ffprobe。
 * moov 可能在文件头也可能在文件尾，这里按顶层 box 逐个 seek。
 */
export async function readMp4Duration(file) {
  const handle = await fsp.open(file, 'r');
  try {
    const { size } = await handle.stat();
    let offset = 0;
    while (offset + 8 <= size) {
      const head = Buffer.alloc(16);
      const { bytesRead } = await handle.read(head, 0, 16, offset);
      if (bytesRead < 8) break;
      let boxSize = head.readUInt32BE(0);
      const type = head.subarray(4, 8).toString('latin1');
      let header = 8;
      if (boxSize === 1) {
        if (bytesRead < 16) break;
        boxSize = Number(head.readBigUInt64BE(8));
        header = 16;
      } else if (boxSize === 0) {
        boxSize = size - offset;
      }
      if (boxSize < header) break;
      if (type === 'moov') {
        const moov = Buffer.alloc(boxSize - header);
        await handle.read(moov, 0, moov.length, offset + header);
        const index = moov.indexOf(Buffer.from('mvhd'));
        if (index < 0) return 0;
        const version = moov[index + 4];
        if (version === 1) {
          const timescale = moov.readUInt32BE(index + 24);
          const duration = Number(moov.readBigUInt64BE(index + 28));
          return timescale ? duration / timescale : 0;
        }
        const timescale = moov.readUInt32BE(index + 16);
        const duration = moov.readUInt32BE(index + 20);
        return timescale ? duration / timescale : 0;
      }
      offset += boxSize;
    }
    return 0;
  } finally {
    await handle.close();
  }
}
