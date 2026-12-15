import fs from 'node:fs';
import path from 'node:path';

const DEFAULTS = {
  settings: {
    downloadDir: '',
    quality: 'auto',
    autoNext: true,
    volume: 0.8,
    muted: false,
    threads: 4,
    concurrency: 2,
    danmaku: true,
    danmakuOpacity: 0.85,
    danmakuSize: 22,
    // 官网公开源只有 10 秒预告片，默认不拿它当正片；用户可显式开启。
    previewFallback: false,
    // 播放器里打开评论面板的快捷键（单字符）。
    commentShortcut: 'c',
  },
  identity: null,
  library: {},
  history: {},
  tasks: [],
  // 登录会话（网页扫码拿到的 Cookie 串）
  account: { cookie: '', savedAt: 0 },
};

export class Store {
  constructor(file) {
    this.file = file;
    this.data = structuredClone(DEFAULTS);
    this.timer = null;
    this.load();
  }

  load() {
    try {
      const raw = JSON.parse(fs.readFileSync(this.file, 'utf8'));
      this.data = {
        ...structuredClone(DEFAULTS),
        ...raw,
        settings: { ...DEFAULTS.settings, ...(raw.settings || {}) },
        library: raw.library || {},
        history: raw.history || {},
        tasks: Array.isArray(raw.tasks) ? raw.tasks : [],
      };
    } catch {
      this.data = structuredClone(DEFAULTS);
    }
  }

  save() {
    clearTimeout(this.timer);
    this.timer = setTimeout(() => this.flush(), 250);
  }

  flush() {
    clearTimeout(this.timer);
    this.timer = null;
    try {
      fs.mkdirSync(path.dirname(this.file), { recursive: true });
      fs.writeFileSync(this.file, JSON.stringify(this.data, null, 2));
    } catch (error) {
      console.error('[store] save failed', error);
    }
  }

  get settings() { return this.data.settings; }
  get identity() { return this.data.identity; }
  set identity(value) { this.data.identity = value; this.save(); }
  get library() { return this.data.library; }
  get history() { return this.data.history; }
  get tasks() { return this.data.tasks; }
}
