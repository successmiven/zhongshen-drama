const SCROLL_SECONDS = 9;
const FIXED_SECONDS = 4;
const REPEAT_SECONDS = 1;

const FULL_WIDTH = /[\u1100-\u115f\u2e80-\u303e\u3041-\u33ff\u3400-\u4dbf\u4e00-\u9fff\ua000-\ua4cf\uac00-\ud7a3\uf900-\ufaff\ufe30-\ufe4f\uff00-\uff60\uffe0-\uffe6]/;

// 弹幕接口会把同一条内容以相差几毫秒的时间戳重复返回（复读/多条记录），
// 直接排进字幕会同一时刻出现两遍，这里按文本做时间窗去重。
export function dedupeDanmaku(items, window = REPEAT_SECONDS) {
  const last = new Map();
  const out = [];
  for (const item of items || []) {
    if (!item || typeof item.time !== 'number' || !item.text) continue;
    const prev = last.get(item.text);
    if (prev !== undefined && item.time - prev <= window) continue;
    last.set(item.text, item.time);
    out.push(item);
  }
  return out;
}

function textWidth(text, size) {
  let units = 0;
  for (const char of String(text)) units += FULL_WIDTH.test(char) ? 1 : 0.55;
  return Math.max(1, Math.round(units * size));
}

function assColor(color) {
  const match = /^#?([0-9a-f]{6})$/i.exec(String(color || '').trim());
  if (!match) return '&H00FFFFFF&';
  const hex = match[1];
  return `&H00${hex.slice(4, 6)}${hex.slice(2, 4)}${hex.slice(0, 2)}&`.toUpperCase();
}

function escapeText(text) {
  return String(text)
    .replace(/\r?\n/g, ' ')
    .replace(/[{}]/g, char => (char === '{' ? '（' : '）'))
    .replace(/\\/g, '＼');
}

function stamp(seconds) {
  const total = Math.max(0, Math.round(Number(seconds) * 100));
  const centis = total % 100;
  const totalSeconds = Math.floor(total / 100);
  const secs = totalSeconds % 60;
  const minutes = Math.floor(totalSeconds / 60) % 60;
  const hours = Math.floor(totalSeconds / 3600);
  return `${hours}:${String(minutes).padStart(2, '0')}:${String(secs).padStart(2, '0')}.${String(centis).padStart(2, '0')}`;
}

function laneReady(lane, width, speed, stageWidth) {
  if (!lane) return 0;
  const tailClear = lane.start + lane.width / lane.speed;
  const noCatchUp = lane.start + (stageWidth + lane.width) / lane.speed - stageWidth / speed;
  return Math.max(tailClear, noCatchUp);
}

export function buildAss(items, { width = 1080, height = 1920, title = '' } = {}) {
  const stageWidth = Math.max(2, Math.round(Number(width) || 1080));
  const stageHeight = Math.max(2, Math.round(Number(height) || 1920));
  const size = Math.max(22, Math.round(Math.min(stageWidth, stageHeight) * 0.045));
  const line = Math.round(size * 1.35);
  const scrollLanes = Math.max(1, Math.floor((stageHeight * 0.7) / line));
  const fixedLanes = Math.max(1, Math.min(3, Math.floor((stageHeight * 0.25) / line)));
  const lanes = { scroll: new Array(scrollLanes).fill(null), top: [], bottom: [] };
  const events = [];
  const list = dedupeDanmaku((items || [])
    .filter(item => item && typeof item.time === 'number' && item.text)
    .slice()
    .sort((a, b) => a.time - b.time));

  const header = [
    '[Script Info]',
    `Title: ${title || '弹幕'}`,
    'ScriptType: v4.00+',
    'WrapStyle: 2',
    'ScaledBorderAndShadow: yes',
    'YCbCr Matrix: None',
    `PlayResX: ${stageWidth}`,
    `PlayResY: ${stageHeight}`,
    '',
    '[V4+ Styles]',
    'Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding',
    `Style: DMScroll,Microsoft YaHei,${size},&H00FFFFFF,&H00FFFFFF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,2,1,7,0,0,0,1`,
    `Style: DMTop,Microsoft YaHei,${size},&H00FFFFFF,&H00FFFFFF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,2,1,8,0,0,0,1`,
    `Style: DMBottom,Microsoft YaHei,${size},&H00FFFFFF,&H00FFFFFF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,2,1,2,0,0,0,1`,
    '',
    '[Events]',
    'Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text',
  ];

  for (const item of list) {
    const time = Math.max(0, Number(item.time) || 0);
    const text = escapeText(item.text);
    const color = assColor(item.color);
    const colorTag = color === '&H00FFFFFF&' ? '' : `\\c${color}`;

    if (item.mode === 'top' || item.mode === 'bottom') {
      const pool = lanes[item.mode];
      let lane = pool.findIndex(entry => !entry || entry <= time);
      if (lane < 0 && pool.length < fixedLanes) {
        lane = pool.length;
        pool.push(0);
      }
      if (lane < 0) continue;
      pool[lane] = time + FIXED_SECONDS;
      const y = item.mode === 'top'
        ? 10 + lane * line
        : stageHeight - 10 - (lane + 1) * line;
      events.push(`Dialogue: 0,${stamp(time)},${stamp(time + FIXED_SECONDS)},${item.mode === 'top' ? 'DMTop' : 'DMBottom'},,0,0,0,,{\\pos(${Math.round(stageWidth / 2)},${Math.round(y)})${colorTag}}${text}`);
      continue;
    }

    const textWidthPx = textWidth(item.text, size);
    const speed = Math.max(70, (stageWidth + textWidthPx) / SCROLL_SECONDS);
    let lane = -1;
    for (let i = 0; i < lanes.scroll.length; i++) {
      if (laneReady(lanes.scroll[i], textWidthPx, speed, stageWidth) <= time) {
        lane = i;
        break;
      }
    }
    if (lane < 0) continue;
    lanes.scroll[lane] = { start: time, width: textWidthPx, speed };
    const y = 10 + lane * line;
    events.push(`Dialogue: 0,${stamp(time)},${stamp(time + SCROLL_SECONDS)},DMScroll,,0,0,0,,{\\an7\\move(${stageWidth + 2},${Math.round(y)},${-textWidthPx - 2},${Math.round(y)})${colorTag}}${text}`);
  }

  return `${header.join('\n')}\n${events.join('\n')}\n`;
}
