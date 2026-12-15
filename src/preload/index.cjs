const { contextBridge, ipcRenderer } = require('electron');

function subscribe(channel, callback) {
  const handler = (_event, payload) => callback(payload);
  ipcRenderer.on(channel, handler);
  return () => ipcRenderer.removeListener(channel, handler);
}

contextBridge.exposeInMainWorld('api', {
  settings: {
    get: () => ipcRenderer.invoke('settings:get'),
    set: patch => ipcRenderer.invoke('settings:set', patch),
  },
  pickDir: () => ipcRenderer.invoke('dialog:pickDir'),
  search: (keyword, page) => ipcRenderer.invoke('search', keyword, page),
  account: {
    state: () => ipcRenderer.invoke('account:state'),
    qrStart: () => ipcRenderer.invoke('account:qr-start'),
    qrPoll: loginId => ipcRenderer.invoke('account:qr-poll', loginId),
    qrCancel: loginId => ipcRenderer.invoke('account:qr-cancel', loginId),
    logout: () => ipcRenderer.invoke('account:logout'),
  },

  diag: { stream: vid => ipcRenderer.invoke('diag:stream', vid) },

  feed: {
    genres: () => ipcRenderer.invoke('feed:genres'),
    get: payload => ipcRenderer.invoke('feed:get', payload),
  },
  detail: seriesId => ipcRenderer.invoke('detail', seriesId),
  seasons: title => ipcRenderer.invoke('seasons', title),

  history: {
    list: () => ipcRenderer.invoke('history:list'),
    save: payload => ipcRenderer.invoke('history:save', payload),
    remove: seriesId => ipcRenderer.invoke('history:remove', seriesId),
  },
  library: {
    list: () => ipcRenderer.invoke('library:list'),
    toggle: series => ipcRenderer.invoke('library:toggle', series),
  },

  play: {
    prepare: payload => ipcRenderer.invoke('play:prepare', payload),
    local: payload => ipcRenderer.invoke('play:local', payload),
    onProgress: callback => subscribe('prepare:progress', callback),
  },

  downloads: {
    enqueue: (series, episodes) => ipcRenderer.invoke('download:enqueue', series, episodes),
    tasks: () => ipcRenderer.invoke('download:tasks'),
    localMap: series => ipcRenderer.invoke('download:local-map', series),
    cover: series => ipcRenderer.invoke('download:cover', series),
    clear: statuses => ipcRenderer.invoke('download:clear', statuses),
    pause: id => ipcRenderer.invoke('download:pause', id),
    resume: id => ipcRenderer.invoke('download:resume', id),
    resumeAll: () => ipcRenderer.invoke('download:resume-all'),
    audit: () => ipcRenderer.invoke('download:audit'),
    removeEpisodes: entries => ipcRenderer.invoke('download:remove-episodes', entries),
    onUpdate: callback => subscribe('download:update', callback),
  },

  comments: {
    get: payload => ipcRenderer.invoke('comments:get', payload),
  },

  danmaku: {
    get: payload => ipcRenderer.invoke('danmaku:get', payload),
  },

  merge: {
    start: series => ipcRenderer.invoke('merge:start', series),
    cancel: id => ipcRenderer.invoke('merge:cancel', id),
    onUpdate: callback => subscribe('merge:update', callback),
  },

  mediaUrl: filePath => ipcRenderer.invoke('media:url', filePath),
  openFolder: target => ipcRenderer.invoke('open:folder', target),
});
