export function formatBytes(value) {
  const bytes = Number(value) || 0;
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 ** 2) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 ** 3) return `${(bytes / 1024 ** 2).toFixed(1)} MB`;
  return `${(bytes / 1024 ** 3).toFixed(2)} GB`;
}

export function formatTime(seconds) {
  const value = Math.max(0, Math.floor(Number(seconds) || 0));
  const m = Math.floor(value / 60);
  const s = value % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

export function formatDate(timestamp) {
  if (!timestamp) return '';
  const date = new Date(timestamp);
  const now = new Date();
  const sameDay = date.toDateString() === now.toDateString();
  if (sameDay) return `今天 ${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`;
  return `${date.getMonth() + 1}月${date.getDate()}日`;
}

export function canPlayHevc() {
  try {
    const video = document.createElement('video');
    return video.canPlayType('video/mp4; codecs="hvc1.1.6.L120.90"') !== ''
      || video.canPlayType('video/mp4; codecs="hev1.1.6.L120.90"') !== '';
  } catch {
    return false;
  }
}

export function phaseLabel(info) {
  if (!info) return '准备中';
  if (info.phase === 'resolve') return '正在获取片源';
  if (info.phase === 'download') {
    const size = info.total ? `${formatBytes(info.received)} / ${formatBytes(info.total)}` : '';
    return `正在缓存 ${size}`;
  }
  if (info.phase === 'decrypt') return '正在解密';
  return '准备中';
}
