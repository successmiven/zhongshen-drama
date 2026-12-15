# 众神短剧OB

Windows 桌面端红果短剧播放器（Electron）。支持搜索、推荐流、1080p 在线播放、弹幕、评论、离线缓存与导出。

> 仅供个人学习与离线观看，所有内容版权归红果及版权方所有，请勿用于商业用途。

## 功能

- **发现短剧**：边输边搜（原生 SDK 通道），结果显示封面、集数、热度、点赞
- **推荐**：竖屏信息流，一屏一部剧，进屏直接播放第一集；滚轮/↑↓ 切换的是「下一部剧」，与普通播放器的「下一集」互不干扰
- **剧集详请**：原生 SDK 返回全量分集（例如 122 集全部可见）；网页只公开部分分集时也能显示真实总集数
- **播放**：
  - 红果 App 接口 v5 签名取流（Medusa / Helios / Khronos），自动选最高画质（1080p）
  - 取流失败的剧自动走官网公开兜底接口（整集明文 MP4）
  - 本地缓存后使用 `hg-media://` 自定义协议 Range 读取
- **弹幕 / 评论**：播放器左侧「评」按钮或快捷键打开评论区，自动续页；弹幕可开关
- **下载管理**：队列下载、失败自动重试、合集合并导出
- **观看记录 / 我的剧库**：剧库条目缺标题或封面时自动从 SDK 重新补全
- **账号**：设置里可扫码登录（可选，当前取流不依赖登录）
- **设置**：下载目录、并发、画质、评论快捷键等；「取流诊断」一键查看每一步 HTTP 状态与字节数

## 下载安装

到 [Releases](../../releases) 下载最新版：

| 文件 | 说明 |
|---|---|
| `众神短剧OB Setup x.y.z.exe` | 安装版（NSIS，可选安装目录） |
| `众神短剧OB x.y.z.exe` | 便携版，双击即可运行 |

系统要求：Windows 10/11 x64。

## 使用说明

1. **搜索**：左侧「发现短剧」→ 输入关键词 → 点击结果进入详情
2. **播放**：详情页点某一集即开始播放并自动缓存到本地
3. **推荐流**：左侧「推荐」→ 上滑/滚轮切换下一部剧，右上 ↑↓ 按钮同样可用
4. **选集**：播放器内右侧抽屉（或详情页选集）
5. **评论**：播放器左侧「评」按钮；快捷键默认 `C`，可在 设置 → 播放器快捷键 修改
6. **下载**：在详情页对单集右键可缓存/删除；「下载管理」查看队列与进度
7. **取流诊断**：设置 → 取流诊断 → 检测取流，显示每一步的 HTTP 状态、字节数、耗时（`0 字节` = 上游未发货）
8. **剧库修复**：打开「我的剧库」时自动补全缺失的标题与封面，无需手动删除

### 播放器快捷键

| 按键 | 作用 |
|---|---|
| 空格 | 播放 / 暂停 |
| ← / → | 快退 / 快进 5 秒 |
| ↑ / ↓ | 音量 +/- |
| F | 全屏 |
| M | 静音 |
| D | 弹幕开关 |
| C（可自定义） | 打开 / 收起评论 |
| Esc | 退出播放 / 关闭抽屉 |

## 从源码构建

需要 Node.js 22+（推荐 24）与 npm。

```bash
npm install
npm run build          # 编译 main + preload + renderer 到 out/
npx electron-builder --win --x64   # 产物输出到 dist/（安装版 + 便携版）
npm start              # 开发运行（electron-vite）
```

打包说明：

- 产物统一输出到 `dist/`，文件名自带版本号
- `openhongguo` 包内含 5MB 的 `openhongguo.wasm`，已配置 `asarUnpack`
- 打包前请结束正在运行的 Electron 进程

## 技术说明

- **运行时**：Electron 45 + electron-vite + React 19，主进程 Node 24
- **取流**：`src/main/core/sign-v5.js`（v5 播放签名，含 AesV3、hashF13、Medusa/Helios 报文）＋ `app-api.js` 的取流阶梯：v5 preload → video_model → 官网公开兜底 → 官网预告片（仅用户显式开启时）
- **分集 / 搜索**：npm 包 [`openhongguo`](https://github.com/beilunyang/openhongguo) 的原生 SDK（Go → WASM）`listEpisodes` / `search` / `getSeries`
- **封面**：SDK 返回的是签名 HEIC URL（Chromium 无法解码），已归一化为公开 CDN 的 `webp` 模板
- **评论 / 弹幕**：红果 comment API，复用弹幕签名（`danmaku-sign.js`）
- **评论区分页**：时间窗游标（`start_offset_time` / `end_offset_time`，30 秒一档）

### 目录结构

```
src/main/            主进程
  index.js           窗口、IPC、协议
  service.js         取流 / 下载 / 合并 / 队列
  web-api.js         详情、搜索（SDK 优先，网页兜底）
  feed.js            推荐流接口
  comments.js        评论接口
  account.js         扫码登录
  core/
    app-api.js       红果 App 接口（v5 取流阶梯、设备注册）
    sign-v5.js       v5 播放签名实现
    playback-signature.js  551 Argus/Ladon 签名
    pure-sign.js     旧版签名（推荐流等 reading 接口仍在用）
    sdk.js           openhongguo SDK 封装（分集、搜索、元数据）
    device.js        匿名设备注册
    mp4.js           CENC 解密 / 时长解析
src/preload/         preload 桥
src/renderer/        React 界面（pages/、Player.jsx、styles.css）
scripts/             自测脚本（test-sign、test-merge、probe-live 等）
```

## 已知限制

- 上游接口不定期变更（签名常量、字段、端点），出现 `HTTP 200 / 0 字节` 多半是上游改规则；可用「取流诊断」判断
- 红果网页只公开部分限免分集，App 侧付费内容仍需在官方 App 内观看；本工具只使用 SDK 返回的公开分集信息
- 评论昵称/头像对匿名身份不下发，界面显示「用户+ID 后四位」
- 安装包未做代码签名

## 第三方许可

- 播放签名移植自 [N3urda/hongguoTV](https://github.com/N3urda/hongguoTV) 与 [jackotom/hongguo-drama](https://github.com/jackotom/hongguo-drama)（GPL-3.0-only），文件头保留了 SPDX 声明
- 原生 SDK：[openhongguo](https://github.com/beilunyang/openhongguo)（Apache-2.0）
- 本仓库整体以 GPL-3.0 发布，见 [LICENSE](LICENSE)
