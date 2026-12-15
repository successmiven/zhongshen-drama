// 其他源的注册表。
//
// 每个源提供：分类、列表、详情、播放（缓存）。新增源只要在这里挂一项，
// 主进程 IPC 与前端页面都不用改。
import * as huangguo from './huangguo.js';

/**
 * @typedef {object} SourceAdapter
 * @property {string} id
 * @property {string} name
 * @property {{id: string, name: string}[]} categories
 * @property {(payload: { category: string }) => Promise<{ items: object[] }>} list
 * @property {(payload: { id: string }) => Promise<object>} detail
 * @property {(payload: object) => Promise<{ streamUrl: string, kind: 'hls' }>} play
 * @property {(payload: object) => Promise<{ path: string, duration?: number, cached?: boolean }>} [cache]
 * @property {(payload: object) => Promise<number>} [clear]
 */

/** @type {SourceAdapter[]} */
export const SOURCES = [
  {
    id: 'huangguo',
    name: '黄果',
    categories: huangguo.HUANGGUO_CATEGORIES,
    list: ({ category }) => huangguo.listCategory(category),
    detail: ({ id }) => huangguo.getDetail(id),
    // 左键：实时播放（m3u8 交给 hls.js），不落盘
    play: payload => huangguo.resolveEpisodeStream(payload),
    // 右键：无损缓存成 mp4 后可离线播放
    cache: payload => huangguo.ensureEpisodeLocal(payload),
    clear: payload => huangguo.clearEpisodeCache(payload),
  },
];

export function findSource(id) {
  const key = String(id || '');
  return SOURCES.find(source => source.id === key) || null;
}

export function sourceCatalog() {
  return SOURCES.map(source => ({
    id: source.id,
    name: source.name,
    categories: source.categories,
  }));
}
