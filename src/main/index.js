import { app, BrowserWindow, ipcMain, protocol, dialog, shell, Menu } from 'electron';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { Readable } from 'node:stream';
import { Store } from './store.js';
import { Service } from './service.js';
import { fetchFeed, FEED_GENRES } from './feed.js';
import { diagnoseStream, setSessionCookie, setAppVersion } from './core/app-api.js';
import { startQrLogin, pollQrLogin, cancelQrLogin } from './account.js';
import { fetchComments } from './comments.js';
import { ensureIdentity as ensureDanmakuIdentity } from './core/danmaku.js';
import { searchSeries, fetchSeriesDetail, findSeasons } from './web-api.js';
import { normalizeCoverUrl } from './core/sdk.js';

protocol.registerSchemesAsPrivileged([
  { scheme: 'hg-media', privileges: { standard: true, secure: true, supportFetchAPI: true, stream: true, bypassCSP: true } },
]);

const APP_NAME = '众神短剧OB';
const LEGACY_APP_NAME = '红果播放器';
app.setName(APP_NAME);

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (!win) return;
    if (win.isMinimized()) win.restore();
    win.focus();
  });
}

let win = null;
let store = null;
let service = null;
const mergeControllers = new Map();

function emit(channel, payload) {
  if (win && !win.isDestroyed()) win.webContents.send(channel, payload);
}

function mediaUrl(filePath) {
  return `hg-media://file/${encodeURIComponent(filePath)}`;
}

function allowedRoots() {
  return [
    path.resolve(service.downloadRoot),
    path.resolve(app.getPath('userData'), 'data'),
  ];
}

function assertAllowed(filePath) {
  const resolved = path.resolve(filePath);
  if (!allowedRoots().some(root => resolved.toLowerCase().startsWith(root.toLowerCase()))) {
    throw new Error('不允许访问该路径');
  }
  return resolved;
}

async function serveMedia(request) {
  const url = new URL(request.url);
  const filePath = assertAllowed(decodeURIComponent(url.pathname.replace(/^\//, '')));
  const stat = await fsp.stat(filePath);
  const range = request.headers.get('range');
  const ext = path.extname(filePath).toLowerCase();
  const type = ext === '.mp4' ? 'video/mp4'
    : ext === '.jpg' || ext === '.jpeg' ? 'image/jpeg'
      : ext === '.png' ? 'image/png'
        : ext === '.webp' ? 'image/webp'
          : 'application/octet-stream';
  if (range) {
    const match = /bytes=(\d*)-(\d*)/.exec(range);
    const start = match?.[1] ? Number(match[1]) : 0;
    const end = match?.[2] ? Number(match[2]) : stat.size - 1;
    if (start >= stat.size) {
      return new Response(null, { status: 416, headers: { 'Content-Range': `bytes */${stat.size}` } });
    }
    const stream = fs.createReadStream(filePath, { start, end });
    return new Response(Readable.toWeb(stream), {
      status: 206,
      headers: {
        'Content-Type': type,
        'Content-Length': String(end - start + 1),
        'Content-Range': `bytes ${start}-${end}/${stat.size}`,
        'Accept-Ranges': 'bytes',
      },
    });
  }
  return new Response(Readable.toWeb(fs.createReadStream(filePath)), {
    status: 200,
    headers: { 'Content-Type': type, 'Content-Length': String(stat.size), 'Accept-Ranges': 'bytes' },
  });
}

function migrateUserData() {
  try {
    const target = app.getPath('userData');
    if (fs.existsSync(path.join(target, 'data', 'data.json'))) return;
    const legacy = path.join(app.getPath('appData'), LEGACY_APP_NAME, 'data', 'data.json');
    if (!fs.existsSync(legacy)) return;
    fs.mkdirSync(path.join(target, 'data'), { recursive: true });
    fs.cpSync(path.dirname(legacy), path.join(target, 'data'), { recursive: true });
    console.log('[migrate] userData from', path.dirname(legacy));
  } catch (error) {
    console.error('[migrate] failed', error);
  }
}

function createWindow() {
  win = new BrowserWindow({
    width: 1440,
    height: 900,
    minWidth: 1080,
    minHeight: 680,
    title: APP_NAME,
    backgroundColor: '#0d0f13',
    show: false,
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, '../preload/index.cjs'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
    },
  });
  win.once('ready-to-show', () => win.show());
  win.webContents.setWindowOpenHandler(({ url }) => {
    shell.openExternal(url);
    return { action: 'deny' };
  });

  if (process.env.ELECTRON_RENDERER_URL) {
    win.loadURL(process.env.ELECTRON_RENDERER_URL);
  } else {
    win.loadFile(path.join(__dirname, '../renderer/index.html'));
  }

  if (process.env.HG_SCREENSHOT) {
    win.webContents.once('did-finish-load', () => {
      setTimeout(async () => {
        const image = await win.webContents.capturePage();
        await fsp.writeFile(process.env.HG_SCREENSHOT, image.toPNG());
        console.log('[screenshot]', process.env.HG_SCREENSHOT);
      }, 4000);
    });
  }
}

function registerIpc() {
  ipcMain.handle('settings:get', () => ({
    version: app.getVersion(),
    settings: store.settings,
    downloadRoot: service.downloadRoot,
    tools: service.toolStatus(),
  }));

  ipcMain.handle('settings:set', (_event, patch) => {
    Object.assign(store.settings, patch || {});
    store.save();
    service.pump();
    return { settings: store.settings, downloadRoot: service.downloadRoot };
  });

  ipcMain.handle('dialog:pickDir', async () => {
    const result = await dialog.showOpenDialog(win, { properties: ['openDirectory', 'createDirectory'] });
    return result.canceled ? null : result.filePaths[0];
  });

  ipcMain.handle('search', async (_event, keyword, page) => {
    // 页面读的是 response.results；SDK 通道返回数组，这里统一成对象。
    const list = await searchSeries(keyword, page);
    return { results: Array.isArray(list) ? list : (list?.results || []) };
  });
  ipcMain.handle('comments:get', async (_event, { seriesId, vid, cursor }) => {
    const saved = store.data.danmakuIdentity;
    const identity = ensureDanmakuIdentity(saved);
    if (identity.deviceId !== saved?.deviceId || identity.installId !== saved?.installId) {
      store.data.danmakuIdentity = identity;
      store.save();
    }
    return fetchComments({ seriesId, vid, cursor }, identity);
  });
  ipcMain.handle('feed:genres', () => FEED_GENRES);
  ipcMain.handle('account:state', async () => {
    const cookie = store.data.account?.cookie || '';
    return { loggedIn: Boolean(cookie), savedAt: store.data.account?.savedAt || 0 };
  });
  ipcMain.handle('account:qr-start', async () => {
    try { return { ok: true, ...(await startQrLogin()) }; }
    catch (error) { return { ok: false, error: error.message }; }
  });
  ipcMain.handle('account:qr-poll', async (_event, loginId) => {
    try {
      const result = await pollQrLogin(loginId);
      if (result.status === 'signed-in' && result.cookie) {
        store.data.account = { cookie: result.cookie, savedAt: Date.now() };
        store.save();
        setSessionCookie(result.cookie);
      }
      return { ok: true, status: result.status };
    } catch (error) { return { ok: false, error: error.message, status: 'error' }; }
  });
  ipcMain.handle('account:qr-cancel', (_event, loginId) => cancelQrLogin(loginId));
  ipcMain.handle('account:logout', async () => {
    store.data.account = { cookie: '', savedAt: 0 };
    store.save();
    setSessionCookie('');
    return true;
  });

  ipcMain.handle('diag:stream', async (_event, vid) => {
    const identity = await service.ensureIdentity(true).catch(() => service.ensureIdentity());
    return diagnoseStream(vid || '7699522762213182488', identity);
  });
  ipcMain.handle('feed:get', async (_event, payload) => {
    const identity = await service.ensureIdentity();
    return fetchFeed(payload || {}, identity);
  });
  ipcMain.handle('detail', (_event, seriesId) => fetchSeriesDetail(seriesId));
  ipcMain.handle('seasons', (_event, title) => findSeasons(title));

  ipcMain.handle('history:list', () => Object.values(store.history).sort((a, b) => b.updatedAt - a.updatedAt));
  ipcMain.handle('history:save', (_event, payload) => {
    const id = String(payload.seriesId);
    store.history[id] = {
      seriesId: id,
      title: payload.title,
      cover: payload.cover || '',
      total: payload.total || 0,
      index: payload.index,
      position: payload.position,
      duration: payload.duration,
      updatedAt: Date.now(),
    };
    store.save();
    return store.history[id];
  });
  ipcMain.handle('history:remove', (_event, seriesId) => {
    delete store.history[String(seriesId)];
    store.save();
    return true;
  });

  ipcMain.handle('library:list', async () => {
    const list = Object.values(store.library).sort((a, b) => b.addedAt - a.addedAt);
    // 剧库是“加入时的快照”。之前详情元数据取网页失败，存成了「未命名短剧」+ 无封面，
    // 这里按 seriesId 重新取一次 SDK 元数据并写回，自动治愈旧的坏条目。
    let dirty = false;
    await Promise.all(list.map(async (entry) => {
      const fixedCover = normalizeCoverUrl(entry.cover);
      if (fixedCover && fixedCover !== entry.cover) { entry.cover = fixedCover; dirty = true; }
      const broken = !entry.title || entry.title === '未命名短剧' || !entry.cover;
      if (!broken) return;
      try {
        const detail = await fetchSeriesDetail(entry.seriesId);
        if (detail?.title && detail.title !== '未命名短剧') { entry.title = detail.title; dirty = true; }
        if (detail?.cover) { entry.cover = detail.cover; dirty = true; }
        if (detail?.total) { entry.total = detail.total; dirty = true; }
      } catch { /* 单条失败不影响整个列表 */ }
    }));
    if (dirty) store.save();
    return list;
  });
  ipcMain.handle('library:toggle', (_event, series) => {
    const id = String(series.seriesId);
    if (store.library[id]) delete store.library[id];
    else {
      store.library[id] = {
        seriesId: id,
        title: series.title,
        cover: series.cover || '',
        total: series.total || 0,
        addedAt: Date.now(),
      };
    }
    store.save();
    return { inLibrary: !!store.library[id] };
  });

  ipcMain.handle('play:prepare', async (_event, payload) => {
    const { series, episode, quality, requestId, neighbours } = payload;
    return service.prepareEpisode({ series, episode, quality, neighbours }, info => {
      emit('prepare:progress', { requestId, ...info });
    });
  });

  ipcMain.handle('play:local', async (_event, { series, episode, canPlayHevc, requestId }) => {
    const local = await service.ensurePlayable({ series, episode }, canPlayHevc);
    return { ...local, url: mediaUrl(local.path) };
  });

  ipcMain.handle('download:enqueue', (_event, series, episodes) => service.enqueue(series, episodes));
  ipcMain.handle('download:tasks', () => service.publicTasks());
  ipcMain.handle('download:pause', (_event, id) => service.pauseTask(id));
  ipcMain.handle('download:resume', (_event, id) => service.resumeTask(id));
  ipcMain.handle('download:resume-all', () => service.resumeAll());
  ipcMain.handle('danmaku:get', (_event, { series, episode }) => service.getDanmaku(series, episode));
  ipcMain.handle('download:local-map', async (_event, series) => {
    const map = {};
    for (let index = 1; index <= series.total; index++) {
      const local = await service.localEpisode(series, index);
      if (local) {
        map[index] = {
          size: local.size,
          codec: local.codec,
          quality: local.quality,
          duration: Number(local.duration) || 0,
          preview: !!local.preview,
        };
      }
    }
    return map;
  });
  ipcMain.handle('download:audit', () => service.auditLibrary());
  ipcMain.handle('download:remove-episodes', (_event, entries) => service.removeEpisodes(entries));
  ipcMain.handle('download:cover', async (_event, series) => {
    const file = service.localCover(series);
    return file ? mediaUrl(file) : '';
  });
  ipcMain.handle('download:clear', (_event, statuses) => {
    store.data.tasks = store.tasks.filter(task => !statuses.includes(task.status));
    store.save();
    emit('download:update', service.publicTasks());
    return service.publicTasks();
  });

  ipcMain.handle('merge:start', async (_event, series) => {
    const id = `${series.seriesId}-${Date.now()}`;
    const controller = new AbortController();
    mergeControllers.set(id, controller);
    const title = series.title || '';
    emit('merge:update', { id, status: 'running', progress: 0, seriesId: series.seriesId, title });
    service.merge(series, {
      signal: controller.signal,
      onProgress: progress => emit('merge:update', { id, status: 'running', progress, seriesId: series.seriesId, title }),
    }).then(result => {
      emit('merge:update', { id, status: 'done', progress: 1, seriesId: series.seriesId, title, ...result });
    }).catch(error => {
      emit('merge:update', { id, status: 'error', error: error.message, seriesId: series.seriesId, title });
    }).finally(() => mergeControllers.delete(id));
    return { id };
  });

  ipcMain.handle('merge:cancel', (_event, id) => {
    mergeControllers.get(id)?.abort();
    return true;
  });

  ipcMain.handle('media:url', (_event, filePath) => mediaUrl(assertAllowed(filePath)));
  ipcMain.handle('open:folder', async (_event, target) => {
    if (!target) return false;
    const dir = fs.existsSync(target) && fs.statSync(target).isDirectory() ? target : path.dirname(target);
    await shell.openPath(dir);
    return true;
  });

}

app.whenReady().then(() => {
  Menu.setApplicationMenu(null);
  migrateUserData();
  const dataDir = path.join(app.getPath('userData'), 'data');
  fs.mkdirSync(dataDir, { recursive: true });
  const defaultDownloadDir = path.join(app.getPath('videos'), APP_NAME);
  store = new Store(path.join(dataDir, 'data.json'));
  if (!store.settings.downloadDir) store.settings.downloadDir = defaultDownloadDir;
  service = new Service(store, { defaultDownloadDir, emit });

  protocol.handle('hg-media', serveMedia);
  registerIpc();
  createWindow();
  setAppVersion(app.getVersion());
  service.resumeOnStartup();
  if (store.data.account?.cookie) setSessionCookie(store.data.account.cookie);

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
});

app.on('window-all-closed', () => {
  store?.flush();
  if (process.platform !== 'darwin') app.quit();
});
