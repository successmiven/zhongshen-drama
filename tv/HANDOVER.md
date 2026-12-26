# 红果短剧 TV 版交接文档（2026-12-26 · 0.1.40 Android 4.4.2 兼容版）

> 本文件顶部是当前交付的 Android 4.4.2 兼容线；下方保留 0.1.39 主线在 Android 11 TCL 电视上的完整验收记录，作为功能基线。

## 零、Android 4.4.2（API 19）兼容版

### 0.1 基线、分支与交付物

- **主线先提交再分叉**：0.1.39 原始工作区已完整提交到 `main`，commit `7039070522315ea7bd73ab5e878ca9ebab07a830`（`feat(tv): 0.1.39 播放观感、个人区块与账号分类升级`），附注标签 `tv-v0.1.39`。兼容改动全部在分支 `feat/android4.4-kitkat`，不污染主线提交。
- **交付 APK**：`E:\code\红果短剧\dist\hongguotv-0.1.40-android4.4-debug.apk`，标签 `tv-v0.1.40-android4.4`。
  - 大小 `12,173,948` 字节；SHA-256 `F8CDCBDEDEF2D37B0C9CA82A28F42FC77105FBF36F0615D40A3F4FEFCFFDA3F1`。
  - `applicationId=com.zhongshen.hongguotv.android44`、`versionCode=41`、`versionName=0.1.40-android4.4`、应用名「众神短剧TV·安卓4.4版」。
  - `minSdk=19`、`compileSdk=36`、`targetSdk=36`；3 个 DEX（`classes.dex`、`classes2.dex`、`classes3.dex`），纯 Java/Kotlin 无自带 `.so`；debug 签名，`apksigner` 实测 v1（API19 必需）与 v2 校验通过。
  - 独立包名，可与主线 0.1.39 同时安装；旧兼容版已禁用应用内自更新，避免拉取现代主线 APK 自覆盖；账号 Cookie/数据库/明文缓存为该包私有，新装独立包需自行登录，不能读取另一包的数据。
  - **交付为 debug 签名测试包**，不是商店正式签名发布包。构建命令：`gradle :app:assembleDebug`（本机 `gradle.bat` 位于 Gradle 9.5.0 wrapper 缓存；项目未带 wrapper 脚本）。

### 0.2 真机目标与验证强度

- **真实目标机**：`adb -s 192.168.1.186:5555`，型号 **JmGO_J6（坚果投影/盒子，MBX/meson8，Amlogic）**，**Android 4.4.2 / API 19**，**armeabi-v7a**，1920×1080。不是模拟器或只改 manifest。`adb install -r -t` 最终包覆盖安装成功；旧机 `adb exec-out` 会断开，截图用 `adb shell screencap -p /sdcard/...` 再 `adb pull`，私有文件用 `run-as com.zhongshen.hongguotv.android44`。
- **已实测**：冷启动、真实账号昵称/头像、真人/漫剧/电影入口、真实推荐封面/详情/选集、v5 多档 HEVC 取流、CENC 下载解密、**视频解码起播/首帧渲染/进度推进/暂停/继续/跳转/播完自动下一集/遥控上下切集/弹幕加载**。
- **验证边界**：真机强证据来自旧电视 JmGO_J6；没有多品牌 API19 真机矩阵。旧固件的原生解码器能力因厂商而异，本包不能给没有 HEVC 解码能力的硬件凭空添解码器。已登录账号资料正常，但本轮未重新走退出/扫码登录全流程；未做真人听感/响度测量。`screencap` 在这台机不包含独立硬件视频层，截图里视频区域呈黑，实际画面由 `MediaPlayer` 首帧回调及 Amlogic `amplayer` 状态/音视频缓冲推进交叉证实（原生坚果播放器同样截不到视频层）。

### 0.3 依赖、构建与运行兼容改造

- 固定仍有 API19 描述的依赖：`androidx.multidex:multidex:2.0.1`、`core-ktx:1.10.1`、`appcompat:1.6.1`、`lifecycle-runtime-ktx:2.6.2`、`kotlinx-coroutines-android:1.10.2`、Media3 `1.4.1`（exoplayer/ui/datasource）、Glide `4.16.0`、JUnit `4.13.2`；移除未使用的 leanback/browser、Coil 2 和外部 `org.json`（用系统自带）。`multiDexEnabled=true`；`App : MultiDexApplication`。保留旧 `CencDecryptDataSource.kt` 等源码但播放器不再使用它。
- **图片栈**：Coil→Glide；红果封面原始 HEIC 在 API19 无法解，`Compat.legacySafeImageUrl()` 对 `fqnovelpic.com`/`byteimg.com` 且路径含 `~tplv-` 的封面改走官方公开图片 CDN 的 `~tplv-shrink:400:0.jpeg`，实测 HTTP200 JPEG；普通头像 URL 不动。首页、详情、搜索、登录/账号、个人区块等全部改 Glide 入口。
- **TLS**：API<20 安装默认 `HttpsURLConnection` 兼容层：TLSv1.2 优先 + 系统信任库与内置 DigiCert Global Root G2 联合校验（**不是 trust-all**，域名验证仍由系统默认执行）。旧 ROM 缺该根，导致接口/封面/站点证书校验失败；`res/raw/digicert_global_root_g2.cer` 是从真实链提取并校验过自签的公开根证书。实测启动日志 `API19 TLS兼容层已启用 TLSv1.2优先 + DigiCert Global Root G2`，v5、用户/历史/收藏接口、封面 CDN、hongguoduanju.com 都恢复 200。
- **API/绘制降级**：`getColor/getDrawable`→`hgColor/hgDrawable`（AppCompat）；API21 的 progress tint/Indeterminate tint 用 `Compat.kt` 的 DrawableCompat/分层 Drawable 回退；`PosterCard` 的 `foreground` 改自绘焦点红环；去掉 `clipToOutline` 改 `CircleImageView` Canvas 裁切；去掉 `java.util.Base64` 改 `android.util.Base64`；替换 `computeIfAbsent`、`contentLengthLong` 等 NewApi；字号/弹幕/控制条/个人区块逻辑保持。
- **启动**：兼容包更新按钮改不可点的「Android 4.4 兼容版」并移除 UpdateChecker 调用；leanback `required=false` 保留普通桌面入口。Gradle 构建通过；`lintDebug` 成功（仍有既有 UnsafeOptIn/UseKtx 等提示；**NewApi/InlinedApi 为 0**）。

### 0.4 关键突破：旧机的 HEVC 走系统 MediaPlayer/amplayer，不是 Media3 软解

- **问题**：TV 上游 v5 的实际片源全是 `bytevc1`（HEVC Main、hvc1、AAC-LC，5 档 360p–1080p，整样本 CENC）。ExoPlayer/Media3 在旧机用 MediaCodec 只能看见 `OMX.amlogic.avc.decoder.awesome` 与 `OMX.google.h265.decoder`，均报 `NoSupport [codec.profileLevel, hvc1.1.6.L186, video/hevc]`，Surface 黑屏后立刻 `ENDED` 自动跳下一集。
- **H.264 支路排查**：对公开 fallback_api 的原样、`codec_type=1`、`codec_type=0&force_codec=h264`、`codec_type=3` 四种请求做过临时探针，返回分别仍全部是 `bytevc1` 或 `h265`，**上游没有给出 H.264**。探针/临时缓存写入/调试日志已从源码全部清除，只保留选流时旧机优先 AVC 的通用策略。不能把“找到 H264”当作本版前提。
- **实际解法**：`PlayerActivity` 在 `Build.VERSION.SDK_INT < 21` 使用 **`android.media.MediaPlayer`**（同一 Activity、SurfaceView、控制条、弹幕、遥控切集、进度上报），API21+ 保持 ExoPlayer 原路径。业务仍走同一 v5+CENC 本地明文 MP4，只换最后解码后端；`setMediaAndPrepare` 在旧机分支到 `setLegacyMedia`。固件把系统 MediaPlayer 接到 Amlogic 私有 `amplayer`，它能识别本机 HEVC 硬解，MediaCodec 列表里看不到它。
- **实测旧机解码日志**：`hevc decoder exist` → `VIDEO_TYPE_HEVC` → `amplayer status=INIT_OK/START_PLAY/PLAYING err=0x0`，`abuflevel`/`vbublevel` 与 `abufrp`/`vbufrp` 持续推进；我们 App 的 `MediaPlayer.OnInfoListener` 收到 `what=3`（`MEDIA_INFO_VIDEO_RENDERING_START`），日志 `旧机原生 MediaPlayer 就绪并起播 … engine=amplayer`、`首帧已渲染`。证据：`build/logcat-live-hg.txt`、`build/logcat-live-amplayer.txt`、`build/logcat-final-smoke-hg.txt`；上述最终 SHA-256 的清理后重建包也已在同一真机经「首页→详情→播放」实跑，`build/logcat-f8cd-playback.txt` 记录 `duration=127000ms 1080x1920`、`首帧已渲染`，随后 amplayer `PLAYING err=0x0 curtime=7/8 fulltime=127`。
- **整条播放体验已在真机跑通**：
  - 起播后控制条真实显示 `00:45 / 01:21` 并推进（`build/kitkat-native-controls.png`）；再测另一集 `00:18 / 02:07`（`build/kitkat-final-playing.png`），日志 `duration=127000ms 1080x1920`、`首帧已渲染 vid=7554370674790255641`、amplayer `status=PLAYING err=0x0 curtime=19 fulltime=127`。
  - 中键呼出控制条后暂停：进度冻结在 `64,952ms` 多次读取不变，截图 `00:45→01:04`（`build/kitkat-paused.png`）；再 OK 继续，位置涨到 `68,5xx` 并持续到本集结束。
  - 控制条聚焦进度条后右键连续跳转：日志逐次 `跳转完成 position=11760/16464/21175/25956ms`，UI 更新为 `00:29 / 01:24`（`build/kitkat-seeked2.png`）。
  - ep1 播完：`旧机原生 MediaPlayer 播放完成` → `本集播放结束，自动切下一集 ep=2` → `开始播放 … ep=2 source=预加载明文缓存命中` → amplayer 新实例 pid5 `START_PLAY/PLAYING`，首帧就绪约 0.19s（22:41:43.257 开始 → .437 就绪）。
  - 遥控下键 ep2→ep3（新 amplayer pid6，`VIDEO_TYPE_HEVC`、首帧）；上键 ep3→ep2（pid7）恢复成功。控制条隐藏时保留原上下切集逻辑。
- **局限**：这是对已实测 JmGO_J6 / meson8 / Android 4.4.2 固件的实际可用方案；其他 API19 盒子若厂商原生播放器也没有该编码器，仍会由 MediaPlayer 报错，本包不会把 HEVC 变 H264。未在主线 Android 11+ 上做回归运行，但那些版本仍走原 ExoPlayer 条件分支，差异仅集中在旧机分支与 API19 兼容层。

---

# 以下为 0.1.39 主线归档记录（2026-12-25，TCL Android 11）

> 工程：`E:\code\红果短剧\tv`（原生 Kotlin + ExoPlayer/Media3 1.8.0，移植自 Electron PC 版 `E:\code\红果短剧`）
> 电视：TCL tcl_mt5879_cn（Android 11 / API 30），adb `192.168.1.79:5555`
> 开发机：`192.168.1.2`；发布服务 `http://192.168.1.2:8111`

## 一、当前状态（2026-12-25 18:29，0.1.39 已上电视验证）

| 项目 | 状态 |
|---|---|
| 电视已装版本 | **versionCode 40 / versionName 0.1.39**，lastUpdateTime `2026-12-25 18:27:53`（18:27 应用内自动更新、点安装器确认后安装成功） |
| 发布服务 | **运行中** `build\publish.pid` 父进程 `25100`，实际监听端口 8111 的 pwsh 子进程 `42404`；`http://192.168.1.2:8111/version.json` 清单 versionCode 40 / 0.1.39，size `9444347`，sha256 `30245463e42da0959f8c1ee06d932dc270de6e831f6d0f06d519b28df9e1802e`，发布时间 `2026-12-25T18:27:24+08:00`（发布重启需停实际监听子进程，停父进程可能留孤儿占端口） |
| dist 最新包 | `E:\code\红果短剧\dist\hongguotv-0.1.39-debug.apk`（与 app-debug.apk 一致） |
| 已登录账号资料 | ✅ 首页左上改为紧凑账号名片：圆形头像（Coil 加载真实头像）+ 真实昵称 +「· 已登录」，整张名片可聚焦点击去登录管理。Cookie 不打印、不写日志。资料读取 `/reading/user/info/v1/`（昵称/头像齐全）；老登录只存了 Cookie 没 UID，网页账号资料兜底 UID，再按需 `/reading/user/profile/get/v`。昵称/头像/UID 原子存本机仅用于先显示缓存再刷新；占位昵称不覆盖真实昵称。0.1.39 实测 `nameLen=4 placeholder=false avatar=true uidAvailable=true`，截图 `tv-0.1.39-home-top.png` | 
| 四个独立个人区块 | ✅ 首页推荐流下方依次为 **观看历史 / 我的收藏 / 我的点赞 / 我的预约**，各有独立标题、数量、真实卡片与不同数据源/角标，不再是一条混合的「继续观看」。0.1.39 电视真账号接口计数 `history=57 favorites=1 likes=1 reservations=1`；首屏截图见 `tv-0.1.39-home-top.png`（历史）、`tv-0.1.39-home-sections-a.png`（收藏+点赞）、`tv-0.1.39-home-sections-b.png`（点赞+预约） |
| 分类展示 | ✅ 顶部三个分类胶囊 **真人 / 漫剧 / 电影**，选中为实心红并保持焦点，未选中获焦红描边；左右切换，OK重选分类，↓进入对应推荐。真人/漫剧继续走 distribution landpage（分别实测 18 条），电影走官方书城 `tab_type=14 bottom_tab_type=0` 实测 **25 部**真实片库（如《我心依旧》《大学生轶事》《水浒传》，每条有封面和分钟数）；点电影卡可进详情（实测全1集与简介，网络1377ms）。0.1.39 最终复验截图 `tv-0.1.39-home-top.png`（真人默认）、`tv-0.1.39-category-comic.png`、`tv-0.1.39-category-film.png`；0.1.34 起切分类取消旧请求/序号校验，旧分类迟到数据不会覆盖新分类 |
| 首屏遥控焦点 | ✅ 0.1.39 修复：电视经触摸/安装器后处于 touch mode，旧 PosterCard 不能代码 requestFocus，冷启首卡无焦点。给 PosterCard 开 `isFocusableInTouchMode=true` 并在 onWindowFocus 布局后补焦（仅当仍无任何焦点时，绝不抢用户操作后的焦点）；实测冷启 `首屏焦点 post 请求 ok=true focused=true`，uiautomator focused 节点是推荐首卡 `[35,375][393,687]`，截图 `tv-0.1.39-home-top.png` 首卡红色放大环 |
| 播放路线 | ✅ App v5 全量路线（openhongguo v0.4.2 同款签名）→ 1080p HEVC/AAC CENC → 本地逐样本解密 → 播放。0.1.25–0.1.31 均保持 |
| 弹幕 | ✅ **真实渲染已通**：拉取接口返回有效条数（第1集14条/其他集8~11条，首轮曾261条，上游分页有波动）；白色文字+黑描边，自右向左滚动，按播放时间发射；开关状态持久化到 `Settings.danmaku` |
| 遥控中键控制层 | ✅ 中键/ENTER 呼出底部半透明层：**进度条 + 当前/总时长 + 进度条上方右侧「弹幕 开/关」「字号 小/中/大」两个胶囊**；默认焦点在进度条可左右 seek，↑ 到弹幕开关，→ 到字号按钮；OK 切换/循环；6 秒无操作或返回键收起（当次返回键 DOWN/UP 均消费，不会退出播放） |
| 遥控上下键切集 | ✅ **0.1.33 实测**：控制条隐藏时，下键=下一集、上键=上一集；加载中提示稍候、首/末集给出边界提示，不越界；已预加载下一集则瞬时命中明文缓存，未预加载沿用中央加载动效。实测 `17:14:09 第30集→第31集`、`17:14:19 第31集→第30集`，均 `source=预加载明文缓存命中`；早先还验证了 1→2→3 与自动连续播放 |
| 进度条获焦样式 | ✅ **肉眼+截图验收**：去掉红色外框，细进度条不放大；获焦时仅把进度红 `#FF2E4D→#FF7386`、底轨 `#596170→#8E98A8`、thumb `#F2F3F5→#FFFFFF` 提亮一档、alpha `0.88→1.0`，失焦恢复；`seekBar.background=null`。证据 `tv-0.1.33-size-small-focus.png`（字号获焦时底部进度条仍无红框）及 `tv-0.1.33-controls.png` |
| 推荐/详情数据缓存与预热 | ✅ **查明慢点**：图片缓存只省封面解码，此前冷启仍等推荐接口、进详情仍等详情接口。新增 `net/ContentCache.kt`（`cacheDir/content_cache`，原子 JSON）：推荐 `feed_short_play.json` TTL 10分钟，详情 `detail_<seriesId>.json` TTL 6小时。启动先同步读盘直接渲染旧内容，过期保留并后台刷新；首页前8张详情后台预热，入详情先命中磁盘缓存。**0.1.33 电视实测**：冷启 `am start -W TotalTime=3069ms`，启动后约1.8s即读缓存出首页（数据等待消失，余下主要是 Android 冷进程/JIT），后台刷新2.427s完成后替换；点首卡 `详情命中磁盘缓存 … ageMs=870440 首屏=104ms`。0.1.32 时另一首卡冷缓存命中154ms |
| 弹幕字号 | ✅ 弹幕开关右侧新增「字号 小/中/大」胶囊，OK 按 小(18)→中(22)→大(26)→小 循环并写入 `Settings.danmakuSize`，重启保留；默认中=56.16px/9车道，小=46.0512px/11车道，大=69.6384px/7车道；切换后立即按新字号重建当前时间窗弹幕。**真实弹幕截图** `tv-0.1.33-danmaku-medium.png`（中号，胶囊字样「中」）、`tv-0.1.33-danmaku-large-actual.png`（大号实际滚动多行，日志 `textSize=69.6384`、`scale=1.24`）；实测后已通过遥控循环回中号，电视持久化值 `danmakuSize=22` |
| 防屏保 | ✅ `PlayerActivity.onCreate` 加 `window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)`，与参考工程 `D:\code\安卓\安卓tv\MainActivity.kt:70-73` 相同做法；dumpsys window 实测 `fl=KEEP_SCREEN_ON`，窗口管理器持有 SCREEN_BRIGHT_WAKE_LOCK |
| 图片缓存 | ✅ `App : ImageLoaderFactory` 显式配置 Coil：内存 20%、磁盘 `cache/image_cache` 上限256MB、`respectCacheHeaders(false)`；电视实测 image_cache 约80MB、多个封面缓存文件；封面/详情图全部走该单例 |
| 下一集预加载 | ✅ 当前播放开始后后台取邻居片源元数据，并实际下载+解密 **下一集** 明文 MP4 到 `cache/decrypted`；实测 ep1 就绪后预加载 ep2 10.9MB/2.95s；ep31→ep32 9.79MB/2.58s；ep32→ep33 14.58MB/3.15s。同一 vid 预加载/前台 prepare 用 per-vid 锁合并，不重复下载 |
| 自动切集 | ✅ 实测 ep31 播完自动切 ep32：日志「本集播放结束…明文缓存=true」→「开始播放 … ep=32 source=预加载明文缓存命中」，无网络等待、无转圈 |
| 未预加载加载动效 | ✅ 未命中明文缓存时屏幕中央深色圆角卡片 + 红色 ProgressBar 旋转 + 文案「正在加载剧集…／正在加载第N集…」；直到 ExoPlayer READY/开始播放才隐藏。实测点未缓存的第31集，截图 `tv-0.1.31-loading-ep31.png`，随后 v5 1080p 解密并正常播放 |
| 应用 LOGO/图标 | ✅ 新品牌图标：珊瑚红→玫红渐变圆角方+白色播放键+金色四角星；`mipmap-{m,h,xh,xxh,xxxh}dpi/ic_launcher(.round).png` 及 adaptive 风格；1280×720 TV Banner `drawable-nodpi/tv_banner.png`「众神短剧 TV」；`app_icon.xml` 占位也换成品牌矢量。Manifest icon/roundIcon/banner 已换；**TCL 桌面有 icon 缓存，重启桌面后新图标正常显示**（`tv-0.1.31-tv-launcher-apps2.png`） |
| 全量/画面比例/焦点/登录 | ✅ 0.1.24 已验收：v5全量1080p、FIT居中留黑边、焦点高亮、已登录；本轮未回退（后来用户实际看了多部剧，缓存里还有多集明文） |

## 九、2026-12-25 17:47–18:29 本轮改动（0.1.34 → 0.1.39，最新）

### A. 已登录账号昵称/头像（新增 `net/AccountCenter.kt`、`QrLogin.fetchWebAccount`、`data/Store.accountProfile`）
- 首页左上原「已登录·点击管理」纯文字改为紧凑账号名片：48dp 圆形 ImageView（背景 oval + clipToOutline，Coil 加载）＋粗体真实昵称＋「· 已登录」，整卡可点击进登录页；未登录仍显示默认图标+扫码提示。
- 资料只读顺序：① `GET /reading/user/info/v1/`（带现有 Cookie/六头签名），按 `ugc_user.base_info`、`user_info.base_info`、`user_info`、`profile`、`author_info`、根 data 的 `user_name/screen_name/name/nickname` 与 `user_avatar/expand_user_avatar/avatar_url/expand_avatar_url/avatar` 解析；② 真机实测 info 返回 `uid=false name=true placeholder=false avatar=true`，老 Cookie 没存 UID，因此用已有 `QrLogin.fetchWebAccount` 读 `https://hongguoduanju.com/passport/account/info/v2/` 取 `user_id`（也取昵称/头像作兜底）；③ 资料缺少真实昵称或头像再 `GET /reading/user/profile/get/v?target_user_id=<UID>&user_id=<UID>`，按显式 user_id 校验不串他人资料；占位名「用户123456」「红果用户」或缺失不覆盖已有真实值。
- 结果（uid/name/avatarUrl，非凭证）存 `hongguotv.xml` 的 `account_profile`，冷启先同步显示缓存再网络更新；退出登录清空资料与列表。日志只打 `nameLen/placeholder/avatar布尔/uidAvailable`，不打印昵称、头像 URL、Cookie、UID 原值或接口原始响应。
- 实测：`账号资料已更新 nameLen=4 placeholder=false avatar=true uidAvailable=true`；首页真实圆形头像+「众神OB · 已登录」见 `tv-0.1.39-home-top.png`。

### B. 首页四个独立个人区块（`AppState.refreshPersonalData` + `MainActivity.renderPersonalBlocks`）
- 推荐流下方依次 **观看历史 / 我的收藏 / 我的点赞 / 我的预约**，各是独立标题+数量+卡片行，不再混在一条「继续观看」。四类并发刷新，单类失败只在自己区块提示可重试，不清空其它；回到首页自动重拉。卡片点击进现有详情。
- **观看历史**：继续取 `CloudSync.pullHistory` 的云端 `read_history/list/v` 全部分页（已登录取云端优先、未登录/首次加载或云端空时本机历史兜底），每行最多20张，角标「看到第N集」。实测云端57部。注意旧本机历史仍保留，云端正常会替换显示。
- **我的收藏**：实测新路径 `GET /reading/bookapi/bookshelf/video/list/v1/?target_user_id=<UID>` 返回 `data.video_shelf_info[]`，兼容旧 `/list/v`；过滤 `is_delete/is_deleted/deleted`，19位 `series_id` 全字符串，按 `collect_time` 新→旧。书架只给 ID，先调官方批量 `/novel/player/multi_video_detail/preload/v1` 补标题/封面；该接口在电视回 HTTP200空体（专用 V5 详情签名，普通云签名不适用），故自动改用现有已验证的 `SeriesApi.fetchSeriesDetail` 逐部补全（每行最多补前8部缺资料，其余保留「剧集信息暂未加载」占位，不丢收藏身份）。真账号1部收藏补全 `1/1`，真实封面+标题+「已收藏」，见 `tv-0.1.39-home-sections-a.png`。
- **我的点赞**：`GET /reading/ugc/action/mget/v?object_type_list=6,15,10&action_type=3&offset=…&count=100`，逐页 `mixed_data_list[].video_data`（`video_detail` 补标题/封面，`user_digg_timestamp_ms` 排序，`vid` 去重）。**action_type=3 才是真账号当前点赞列表**，旧 type=1 会返回空；按剧聚合，多集赞角标「已赞N集」，单集「已赞」。仅真实已赞集，不用整剧热度冒充。实测1部、2集不同VID → 「已赞2集」，真实封面标题，见 `tv-0.1.39-home-sections-a.png`。
- **我的预约**：`GET /reading/user/subscribe/list/v1/?tab_type=13&subscribe_order_type=0&swipe_type=0&need_calendar_schema=false&limit=20&offset=…&subscribe_offset=0&is_online=false/true`，分别读待上线/已上线，带服务端 `next_offset/session_id` 翻页；取 `subscribe_data` 标题/封面/series_id，行封面/名称兜底，角标「待上线」/「已上线」。实测待上线1部《盲眼孟先生第三季》，真实封面+标题+「待上线」，见 `tv-0.1.39-home-sections-b.png`。
- 首屏个人刷新只读接口、不改云端记录；约1.6–3.9s内全部到齐（资料/历史/点赞/预约并行，点赞和预约先回，收藏缺资料走逐部详情较慢）；修复后收藏有真实封面。数据模型 `AccountSeries`、`AccountSection(items,total,loaded,error)`，curRevision驱动重绘；刷新时若焦点在个人卡片，按 `PosterCard.tag=seriesId` 恢复，不把焦点抢回顶部。

### C. 真人 / 漫剧 / 电影分类（`MainActivity` 分类胶囊 + 新增 `net/MovieFeed.kt`）
- 顶部推荐标题上方三胶囊，文案精确「真人」「漫剧」「电影」。选中=实心珊瑚红+白字（获焦额外白描边）；未选中默认深色卡片，获焦红描边白字。点击/OK切换，左右可换，焦点留在分类按钮不自动跳走，↓进入新分类卡片行。初始仍自动聚焦真人推荐首卡。
- 真人 → 现有 `Feed.fetch("short_play")` distribution landpage，实测18条；漫剧 → `Feed.fetch("comic_series")` 实测18条，真实漫画封面（0.1.39最终复验 `tv-0.1.39-category-comic.png`；首次0.1.35 `tv-0.1.35-category-comic.png`）。两路缓存键与网络重试保留；切换分类取消旧协程并带 `feedRequestSeq` 序号校验，旧分类迟到结果不覆盖新分类，不沿用旧分类的 `seenSeries/sessionId`。
- 电影 → `MovieFeed`：从开源 openhongguo SDK 的已核对频道协议移植，`GET /reading/bookapi/bookmall/tab/v?tab_type=14&offset=0&client_req_type=3&bottom_tab_type=0&bottom_tab_type_list=7,0,1,2,3,4`，再取官方返回的 `session_id/cell_id/show_type/client_template`，`GET /reading/bookapi/bookmall/cell/change/v?...` 补「为你推荐」无限流。设备参数/ts/_rticket/六头Gorgon+Medusa与现有搜索GET同族，`_rticket`抖动分支0。解析 `data.tab_item[tab_type=14].cell_data[]` 递归 `video_data`/`cell_data`，按 series_id 去重，标题/封面取真实电影海报，duration已是秒所以角标转「89分钟」等。实测 `items=25 首部=我心依旧 续页句柄=true`，写缓存 `feed_film.json` items=25（首次 bytes9028，最终复验9042，封面签名参数会随请求变化）；首次网络1786ms（0.1.35首测1549ms），电视真实显示《我心依旧》《大学生轶事》《水浒传》《一剪梅》《雷锋》等25部封面与时长（0.1.39最终截图 `tv-0.1.39-category-film.png`，早期 `tv-0.1.35-category-film.png`）。点《大学生轶事》正常进入详情，全1集、简介/播放按钮/选集1，网络1377ms（`tv-0.1.35-film-detail.png`）；电影分类不做短剧逐张详情预热，避免首屏额外负载。
- 0.1.39 最终版真遥控复验：冷启自动聚焦真人推荐首卡（uiautomator focused 节点 bounds `[35,375][393,687]`）；UP → 无焦点的分类栏落在「漫剧」红描边，RIGHT → 「电影」，OK → 加载电影25部且焦点仍在实心红的电影胶囊；再 LEFT →「漫剧」，OK → 显示漫剧18部。0.1.35 阶段另实测从电影胶囊 DOWN 进入电影卡片红色放大环、OK 进入《大学生轶事》详情全1集/简介/播放。冷启最终日志 `build/logcat-0.1.39-final.txt`，分类最终截图为 `tv-0.1.39-category-film.png` / `tv-0.1.39-category-comic.png`。

### D. 首屏焦点回归修复
- 现象：新版冷启首页无任何视图获焦，按第一下方向键才出现焦点。日志显示 `首屏焦点 post 请求 ok=false focused=false attached=true windowFocused=false`；`dumpsys window mInTouchMode=true`（此前 adb tap 安装器/滑动使电视处于 touch mode），`PosterCard.isFocusableInTouchMode=false` 导致代码 requestFocus 失败，而实体遥控方向键会先退出 touch mode 所以按键后才正常。
- 修复：PosterCard `isFocusableInTouchMode=true`（保留 true的focusable），并在 `onWindowFocusChanged(true)` 布局后若仍 `currentFocus==null` 延迟350ms补一次；只有仍无焦点才补，用户已经按键/滑动产生焦点就不再抢。0.1.39 实测 post 直接成功 `ok=true focused=true`，UI dump focused节点为首卡；滚到下方点/滑后返回仍可遥控。未改播放器/切集/进度条/弹幕相关0.1.33逻辑。

### E. 版本轨迹（本轮）
| 版本 | code | 说明 |
|---|---|---|
|0.1.34|35|首版接入资料/四区块/分类；电视真实接口四类数据到齐，收藏标题占位，账号名片占满顶栏|
|0.1.35|36|账号名片紧凑；收藏批量接口空体后逐部详情补全1/1；四区块真实封面标题；分类成功|
|0.1.36|37|尝试窗口焦点补首卡，实机发现post返回false|
|0.1.37|38|首屏焦点诊断日志，定位touch mode|
|0.1.38|39|窗口获焦后延迟350ms补焦，仍false|
|0.1.39|40|**最终**：PosterCard支持touch mode获焦，冷启首卡直接成功；其余沿用0.1.35已验证功能。发布sha见顶表|

最终证据：`tv-0.1.39-home-top.png`（首卡红环+账号头像昵称+三分类+历史57）、`tv-0.1.39-home-sections-a.png`（历史尾部+我的收藏真实封面+点赞）、`tv-0.1.39-home-sections-b.png`（点赞+预约）、`tv-0.1.39-category-comic.png`、`tv-0.1.39-category-film.png`、`tv-0.1.35-film-detail.png`、`build/logcat-0.1.39-final.txt`。全部实际电视验证；账号名/头像为真实登录账号，不在文档/日志抄录凭据。

---

## 八、2026-12-25 16:30–17:20 改动（0.1.32 → 0.1.33）

### A. 遥控上下键切集（`ui/PlayerActivity.kt`）
- `dispatchKeyEvent`：仅当控制条隐藏时拦截 `KEYCODE_DPAD_UP/DOWN`（DOWN 触发、UP/长按 repeat 消费不重复切）；控制条显示时上下仍用于焦点导航，不误切集。
- `switchEpisodeByKey(delta)`：上=-1、下=+1；加载中显示 transient「正在加载，请稍候…」不重复操作；越界显示「已经是第一集了／已经是最后一集了」；正常时先 `reportProgressNow()` 再 `playEpisode(target, 0L)`，log 形如 `遥控下键切集：第30集 -> 第31集 vid=… 预加载缓存=true`、`遥控上键切集：第31集 -> 第30集 …`。预加载缓存存在时直接起播，无预加载仍沿中央转圈，不新增提示 UI。
- 0.1.33 强化返回键：此前控制条可见时 BACK/ESC 的 DOWN 收起控制条后，紧随的 UP 未消费；新增 `swallowedBackKeyCode` 连同 repeat/UP 一起吞掉，确保同一次返回只关控制条。电视实测中键→BACK，Activity 仍为 `PlayerActivity`，截图 `tv-0.1.33-after-back.png` 无控制条且弹幕/画面继续，没有退出到详情。
- 0.1.33 电视按键实测（logcat）：17:14:09 `第30集→第31集`，缓存命中；17:14:19 `第31集→第30集`，缓存命中。0.1.32 时测过 1→2（预加载缓存命中）、2→3；先前自动连播 26→27→28 保持。直切时内存中详情页集数顺序为全集列表，不依赖进度上报成功。

### B. 进度条聚焦只“稍微提亮”
- 原因定位：旧 `updateSeekBarStyle` 在获焦时换红色外框/加粗等强高亮（截图中大红框）与播放器整体安静底栏不衬。
- 现实现：始终 `seekBar.background=null`，不画外框，不改轨道厚度/高度；获焦仅把进度色 `#FF2E4D→#FF7386`、底轨色 `#596170→#8E98A8`、thumb `#F2F3F5→#FFFFFF`、alpha `0.88→1` 提亮一档，失焦恢复。文字/弹幕胶囊焦点仍保留较克制描边，属于可点击按钮，不与进度条混淆。
- 证据：`tv-0.1.33-size-small-focus.png`（按钮获焦、底部只有细进度条）、`tv-0.1.33-controls.png`（中键刚呼出默认聚焦进度条仍无红框）；0.1.32 `tv-0.1.32-controls-focus-seek.png`。

### C. 为什么图片缓存了仍慢 & 数据缓存/预热
- **定位**：Coil 只缓存封面位图，启动页等待的是推荐接口；点卡片后详情页又同步等待详情接口，所以“图片在磁盘”不等于“页面有数据”。升级后首个冷启还遇到身份风控一度等推荐网络 18.314s（见旧诊断），之后同一身份正常。
- **实现**：新增 `net/ContentCache.kt`，文件位于 `context.cacheDir/content_cache`，写临时文件再原子改名、损坏/截断 JSON 自动当无缓存；推荐键 `feed_short_play.json`（10分钟 TTL，序列化现有 FeedItem 数据结构），详情键 `detail_<seriesId>.json`（6小时 TTL，全量集数一并落盘）。
  - `MainActivity.loadFeed(reset)` 先同步读磁盘缓存：命中立刻清行/重置焦点/`addFeedRow`/隐藏 loading，不再等网络；10分钟内新鲜则直接不发推荐请求；过期仍保留旧内容并后台刷新，新数据回包才替换并存盘。成功后调用 `warmDetailsInBackground(items.take(8))`，把前8张尚未新鲜的详情串行取回并缓存，冷启动后进这些详情不用再等接口。
  - `DetailActivity.loadDetail` 先同步读 `loadDetail(seriesId)`：命中立即 `bind`（封面由 Coil 磁盘缓存命中），首屏无需加载占位网络；6小时内直接 return；过期/无缓存才走 `SeriesApi.fetchSeriesDetail`，成功回写；过期刷新失败保留旧详情；新旧内容等价时不重复绑定。
  - 缓存在 `cacheDir`，系统/用户“清除缓存”会回收（不要清应用数据，否则登录与设置丢失）；被回收后自动回退网络，不妨碍正确性。
- **实测**：0.1.32 升级后首启推荐网络 18.314s（一次性旧身份风控），同次后台预热前8张详情完成并落盘；之后第二次冷启 `Start proc 17:05:02.620 → Displayed +2s467ms`，`启动命中推荐缓存 items=18 … 直接渲染`、`推荐缓存仍新鲜…跳过网络请求`，cache 日志 17:05:04.490。详情点首卡 `详情命中磁盘缓存 seriesId=7463112267664460824「荒年全村饿我家满谷仓」全60集 ageMs=67079 首屏=154ms`，截图 `tv-0.1.32-detail-cache-hit.png`。
- **0.1.33 复验**：17:18:27.706 冷启缓存已过期（ageMs=832328）：`启动命中推荐缓存 items=18 ageMs=832328 直接渲染`（约1.8s即出首页，已渲染后才等网络），约2.4s后网络返回18条并写盘/替换，不白屏；`am start -W TotalTime=3069ms`。第二次进入首卡（新推荐流）`详情命中磁盘缓存 seriesId=7554359965050211353「年代翻身离婚你说的后悔别找我」全60集 ageMs=870440 首屏=104ms`，截图 `tv-0.1.33-detail-hit.png`。结论：数据等待/白屏已消掉，剩余约2–3s主要是 Android 冷进程启动+首帧，属系统/Compose开销而非接口等待。
- 数据缓存位置和TTL只在 `ContentCache.kt` 顶部改常量即可；缓存值来自正常接口原样，不含凭据。

### D. 弹幕文字大小调节（`DanmakuView.kt` + `PlayerActivity.kt`）
- 控件：在已有右上行「弹幕 开/关」右侧加「字号 小/中/大」胶囊（间距16dp，右对齐）；两者均可聚焦，D-pad ←/→ 互切、↓ 回进度条，OK 在字号上循环 `小(18)→中(22)→大(26)→小`；`Settings.danmakuSize` 默认22并持久化，`App.store.settings.copy` 保存，重启保留（0.1.33 最终实测持久化值 `danmakuSize":"22`，电视已回中号）。
- 绘制：`DanmakuView` 原字号硬编码改为 `textScale`（小0.82/中1.0/大1.24），`recomputeMetrics(w,h)` 以 `max(34px, min(w,h)*0.052)*textScale` 重算真实字号、字距与车道数；`setTextScale` 变更后重算 metrics、清空活动/对象池、`lastTimeSec=-1` 从当前时间窗重建，不残留旧字号。控制条/加速数据源时旧日志：中 `56.16px / 9车道`，小 `46.0512px / 11车道`，大 `69.6384px / 7车道`。
- 视觉实测（本剧真实滚动弹幕）：`tv-0.1.33-danmaku-medium.png` 中号实际弹幕并显示「字号 中」；`tv-0.1.33-danmaku-large-actual.png` 大号多行实际弹幕并显示「字号 大」；日志 `17:15:59 弹幕字号切换 scale=1.24 文字=69.6384px 车道=7`、`17:16:07 弹幕入队 … textSize=69.6384 … lanes=7`，实际 onDraw/上屏。恢复中号日志 `17:17:54 弹幕字号切换 scale=1.0 文字=56.16px 车道=9`、`弹幕字号 -> 中 (22)`。`tv-0.1.33-danmaku-large.png` 是切换瞬间只带控件的补充截图（实际滚动大字以上一张 actual 为准）。
- 注意：切字号会清空当前屏的字幕并从当前位置重新发射（可能短暂少几条，正常视频继续），不会永久跳过；该剧上游无弹幕时仅控件/日志切换不显示字，属接口无数据，不回归真实弹幕剧。

### E. 版本与验证轨迹
| 版本 | code | 说明 |
|---|---|---|
|0.1.32|33|四项功能落地：上下键切集、进度条仅提亮、推荐/详情缓存与预热、字号胶囊；0.1.32 电视实测切1→2→3/30↔31、缓存数据合格|
|0.1.33|34|**最终版**：新增 `swallowedBackKeyCode` 强化收起控制条返回键，防止返回 UP 漏给 Activity；其余同0.1.32。发布 `version.json` sha256 `811a0682629edf788d41237470741dcff868bc00c9ccc23b503e793b0c680184`，app 自动更新安装 lastUpdateTime `2026-12-25 17:12:12`。电视验收：冷启缓存、详情104ms、上/下切集30↔31、中键→BACK不出播放、真实中/大弹幕及恢复中号。
- 设备最终行为：0.1.33 已安装且是最新；电视最终停留在首页（home截图 `tv-0.1.33-home.png`）；测试后弹幕开、字号中、已登录未改动。证据均为 `tv\build\`。

---

## 六、2026-12-25 16:00–16:26 改动（0.1.25 → 0.1.31，历史）

### A. 弹幕为什么“没实现”——三个叠加的真实原因
原代码已有 `Danmaku.fetch`、`DanmakuView` 和 `preloadDanmaku`，但实际不出字：
1. **时钟不前进**：`DanmakuView.updatePosition` 只在 ExoPlayer 状态/播放态变化时被调一次，`positionMs` 几乎固定；每帧 tick 用的还是这个旧值，正常播放不再发射新弹幕。→ 给 `DanmakuView` 增加 `timeProvider: (() -> Long)?`，PlayerActivity 设 `{ player?.currentPosition ?: 0L }`；每帧用真实 `System.nanoTime()` 求 dt（上限0.1s）；暂停冻结；seek 跳变（后退>0.75s或前进>3s）清屏并按新位置重建发射索引。
2. **数据晚到吞掉最早弹幕**：setData 后 `lastTimeSec=-1` 触发重建，旧二分用 `items[mid].time < timeSec`，若数据在播放1.5s才回来，1.31s首条会被永久跳过。→ 改为 `target = timeSec - 2.5` 宽容窗口，保留2.5秒内该发未发的；日志「弹幕时钟从 0.49s 发射，起始索引=0/14」→「弹幕发射 t=1.31s…」。
3. **最致命：车道被 reset 清空**：`DanmakuView.reset()` 里 `scrollLanes.clear()`，而 `setData(data)` 会调用 reset，把 `onSizeChanged` 按画布高度建好的车道全删了。此后 spawn 进入滚动分支 `lane<0` 直接 return，表面上有“弹幕发射”日志，active 永远0，onDraw无内容。→ reset 只把每条 Lane 的 readyAt/width/speed 归零，不清空列表；`setDanmakuEnabled(true)` 时重置 lastTimeSec。修复后日志 `弹幕入队 active=1 lane=0 lanes=9 x=1920 y=10.0 textSize=56.16 widthPx=864.864 speed=309.4`、`弹幕onDraw active=1 enabled=true willNotDraw=false view=1920x1080 first=(1914.9,10.0)`，截图 `tv-0.1.31-danmaku.png` 顶部两行白字黑描边「为张旋而来[鼓掌]…」「[思考]这剧太好看了，导演太会选角了…」正常滚动。
- 同步优化：弹幕层从 AspectRatioFrameLayout 移到 root 层并排在 SurfaceView 之后（root 层级 1920×1080，文字56px、9条车道，白字黑描边 opacity0.85）；`init{setWillNotDraw(false)}`；可读性提高；开关关闭立即 active.clear + invalidate，开启后从当前时间±2.5窗口继续，不补发旧弹幕；数据返回若已切集（activeVid/episodeIndex不匹配）丢弃，避免上一集弹幕盖新集。
- 拉取条数上游会波动：同一 ep1 多次 `ok=true total=14` 或 `total=12/261`，接口都真实返回并正常显示；日志 `弹幕加载 vid=… ok=true total=… first=…` 可查。

### B. 遥控中键控制层（全代码绘制，无新依赖）
- `PlayerActivity.dispatchKeyEvent` 拦截 `DPAD_CENTER / ENTER / NUMPAD_ENTER / BUTTON_A`：隐藏时 → `showControls()`；显示时：焦点在弹幕开关 → 切换；在进度条 → 播放/暂停；其他 → 聚焦进度条。`BACK/ESCAPE` 在控制层可见时先隐藏，不退出播放。
- `buildControlsOverlay`：底部纵向 LinearLayout，上排右对齐 TextView「弹幕  开/关」胶囊（开=红底白字、关=深灰底描边；获焦亮色描边）；下排 `当前时间 mm:ss` + `SeekBar(max=1000,红色进度/白thumb)` + `总时长`。0.1.25 时 `SeekBar` 获焦曾显示红描边放大（已废弃；0.1.32 起改为仅颜色轻提亮，无红框，见第八节 B）。
- 点击/遥控左右调 SeekBar `onProgressChanged(fromUser)` → `player.seekTo(dur*progress/1000)`；进度每250ms刷新；用户调整后550ms内不回写避免抢滑块；↑↓通过 `nextFocusDownId/nextFocusUpId` 在开关↔进度条移动；6秒自动隐藏（每次按键重计时）。
- 验收：`tv-0.1.25-controls-visible.png`（进度01:22/01:57 + 弹幕开胶囊 + 进度条红框）；`tv-0.1.31-danmaku.png`（控制层和弹幕同时可见）；日志 `遥控中键：显示播放控制条 + 弹幕开关`、`弹幕开关 -> 关/开`。用户当时也用实体遥控实际切换过。

### C. 防屏保
- 参考 `D:\code\安卓\安卓tv\app\src\main\java\com\livetv\MainActivity.kt`：
```
// Otherwise the TV's screensaver kicks in during playback.
window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
```
- 在 `PlayerActivity.onCreate`、`super.onCreate` 后立即加同一句；无需 WAKE_LOCK 权限。`dumpsys window windows` 中 PlayerActivity `fl=KEEP_SCREEN_ON … HARDWARE_ACCELERATED`；`dumpsys power` mWakefulness=Awake、SCREEN_BRIGHT_WAKE_LOCK uid1000 WorkSource{10070} 活跃。Activity 销毁/退出自动释放。

### D. 图片缓存 + 文件/数据缓存
- `App` 实现 `coil.ImageLoaderFactory`，`newImageLoader()`：`memoryCache maxSizePercent(0.20)`、`diskCache directory(cache/image_cache) maxSizeBytes(256MB)`、`respectCacheHeaders(false)`（签名URL参数变化仍命中）、crossfade。启动日志 `封面图片缓存启用 memory=20% disk=/data/user/0/com.zhongshen.hongguotv/cache/image_cache max=256MB`；实测 `du -sk cache/image_cache`≈81776KB，多个hash文件。占位图 `R.drawable.app_icon` 新品牌矢量。
- 视频缓存：`Mp4CencDecryptor.cachedFile(context,vid)`；`prepare()` 用 `ConcurrentHashMap<String,Any>` per-vid 锁，同一集预加载和前台调用串行，后到者直接命中已解明文；缓存目录 `cache/decrypted/v5-<vid>.mp4`。
- 预加载调度：`playEpisode` 起播后 `prefetchNeighborhood(index)`：先 `Playback.fetchBatch([index-1,index,index+1])`，若为空/缺（典型：直接命中明文缓存没走 resolveVariant 换身份）自动 `rotateIdentity()` 再取 missing；成功后对 `index+1` 取 `Playback.pickVariant`，非缓存则后台 `Mp4CencDecryptor.prepare`。日志「下一集预加载开始 ep=… vid=… 1080p 1080x1920」「CENC 下载加密源 …」「下一集预加载完成 ep=… size=… 耗时=…ms」。注意预加载不阻塞当前播放；只预下一集，不主动预上一集文件。
- 预加载实效：ep31开始播放后 ep32 2.58s预完成；ep31结束自动切 ep32 直接「预加载明文缓存命中」，同时开始预加载 ep33，3.15s后完成14.58MB。证据 `logcat-0.1.31-loading-ep31.txt`、`tv-0.1.31-autonext-ep32-cache.png`。

### E. 未预加载中央加载动效
- `buildLoadingOverlay()`：居中深色圆角（#E612151C, radius28dp）卡片，内部 `ProgressBar(progressBarStyleLarge)` 染色 `hg_accent #FF2E4D` 自旋 + 24sp白色文案；`showLoading(text,vid)` / `hideLoading(vid)`。
- 触发逻辑：`playEpisode` 先 `cachedFile`；有缓存直接起播不显示；无缓存立即 `showLoading("正在加载第N集…",vid)`；「正在加载剧集…」用于等详情。`resolveVariant`→v5→`Mp4CencDecryptor.prepare`→ExoPlayer prepare 期间保持；`onPlaybackStateChanged(READY)` 或 `onIsPlayingChanged(true)` 才隐藏；`onPlayerError`/异常 `showError` 同时隐藏。
- 实测：点第31集（未预加载）截到居中红色转圈卡片 `tv-0.1.31-loading-ep31.png`；随后日志 v5 1080p 未预加载 12.87MB 解密完成并出画（`tv-0.1.31-ep31-played.png`）。自动切预加载好的 ep32 不显示转圈。

### F. 应用 LOGO / 图标 / Banner
- 生成脚本 `tv\tools\generate_brand_assets.py`（Pillow+numpy，可重跑）：
  - `build/brand-master-1024.png`：珊瑚红(255,80,86)→深玫红(218,16,60) 渐变圆角方，左上柔光；白色播放三角带投影；右上两颗金色四角星；圆角/圆形透明蒙版。
  - `res/mipmap-{mdpi48,hdpi72,xhdpi96,xxhdpi144,xxxhdpi192}/ic_launcher.png` + `ic_launcher_round.png`。
  - `res/drawable-nodpi/brand_logo.png` 512、`tv_banner.png` 1280×720：深色渐变+左侧红色柔光，左边图标330px，右边「众神短剧」104px粗体+红色「TV」胶囊+副标「热门短剧 · 超清畅看」。
  - `res/drawable/app_icon.xml` 改为红色圆角方+白三角+金星矢量，供 PosterCard/Detail 占位。
- `AndroidManifest.xml` application 和 MainActivity：`android:icon="@mipmap/ic_launcher"`、`android:roundIcon="@mipmap/ic_launcher_round"`、`android:banner="@drawable/tv_banner"`。aapt2 badging：application-icon-120/160/…/640 均指向 mipmap ic_launcher.png。
- 电视实测：TCL 桌面对更新后的旧图标有缓存，首次进「我的应用」仍显示旧深色空块；`adb shell am force-stop com.tcl.cyberui` 再按 HOME 重启桌面后，新红色播放键 LOGO 正常显示。最终截图 `tv-0.1.31-tv-launcher-apps2.png`。**若用户看到旧图标，重启一次电视/桌面即可刷新。**

### G. 本轮版本轨迹（均为诊断递进）
| 版本 | code | 说明 |
|---|---|---|
|0.1.25|26|弹幕时钟/控制条/防屏保/图片缓存/下一集预入/中央转圈/新LOGO 首版；发现弹幕有spawn日志但不出字|
|0.1.26|27|加 spawn 日志与2.5s晚到宽容|
|0.1.27|28|弹幕层移到root高位，确认onDraw能跑但active=0|
|0.1.28|29|加 onDraw/willNotDraw 诊断日志|
|0.1.29|30|显式 setWillNotDraw(false)；仍active=0，继续查车道|
|0.1.30|31|加弹幕入队日志，确认lane<0|
|0.1.31|32|**最终**：reset 不清空 scrollLanes，弹幕成功入队并显示；自动切集缓存命中、loading、LOGO 均已验收|

最终证据：`tv-0.1.31-danmaku.png`（真实弹幕+控制条）、`tv-0.1.25-controls-visible.png`、`tv-0.1.31-loading-ep31.png`、`tv-0.1.31-ep31-played.png`、`tv-0.1.31-autonext-ep32-cache.png`、`tv-0.1.31-tv-launcher-apps2.png`、`logcat-0.1.31-danmaku.txt`、`logcat-0.1.31-loading-ep31.txt`；品牌预览 `brand-icon-preview.png`、`brand-banner-preview.png`。发布 pid 以文件为准。

---

## 历史（0.1.24 及以前，仍然有效）

## 二、本轮关键：为什么“只能播前几集” & 怎么打通全量 App v5

### 1. GitHub 最新协议核对
- API `repos/beilunyang/openhongguo`：`pushed_at 2026-12-23 13:43:40`，最新 tag/release **v0.4.2**（12-23）；无更新 tag。本地 14:21 下载的 main zip 已包含 v0.4.2（其 `internal/protocol/sign` 最新提交 `730b6c37 fix(sign): zero device risk flags…`）。
- v0.4.2 变更：内置签名把 x-medusa/x-gorgon 风险 flags 置零（此前 0.4.1 内置为 `04 05`，详情/播放接口回空）；播放请求保留 x-medusa。我们的 Kotlin `SignV5.kt` 已是新 medusa（真实设备布局、field21=369、flags 全零）；x-gorgon/x-argus 该 v5 路由不用。
- `node_modules/openhongguo` 现为 0.4.2（`package.json` `"openhongguo": "^0.4.2"`）。0.4.2 的 `resolvePlayback` 实测仍返回受保护流（`protected:true`、`encryption:"cenc-aes-ctr"`、`contentKey.key`），全量集只能走它，但 TV 需要自己解 CENC。

### 2. 上版 0.1.20 为什么只前几集
0.1.20 为避 CENC 改成优先 `https://hongguoduanju.com/api/video/protected/fallback-play-info` 的公开明文 MP4；此接口只对部分免费/预览集有货，所以“只能播前面几集，不是最新 App 路线”。0.1.21 已改回 v5 优先，但直接交给 Media3 ClearKey DRM 失败（见下），0.1.22 起改为自己解密。

### 3. 本轮失败过的方向（别再走）：Media3 ClearKey DRM 不适用于整样本加密
0.1.21 给 ExoPlayer 装了 `DefaultDrmSessionManager(CLEARKEY_UUID, FrameworkMediaDrm)` + 动态 license。TV 固件确实有 `/vendor/lib/mediadrm/libdrmclearkeyplugin.so`、`DrmUtils` 也列出 clearkey@1.0~1.3，但 Media3 `Mp4Extractor.readSample` 在读 HEVC NAL 长度前缀时就报 `ParserException: Invalid NAL length`（`Mp4Extractor.java:936`），**根本没有走到 DRM 回调**。原因：该流是整样本加密（senc flags=0、无 subsample），HEVC length 前缀也在密文里；ExoPlayer 设计假定 NAL 长度可见（通常 subsample 加密），所以整样本 CENC 不能直接喂 ExoPlayer DRM。ClearKey 代码已从 PlayerActivity 移除。

### 4. 当前实现：纯 Kotlin MP4 CENC 逐样本解密（`net\Mp4CencDecryptor.kt`）
参考 `openhongguo` Go 版 `internal/media/media.go`（其 Decrypt 也是把 content key 交给 ffmpeg 重写 MP4）；TV 没 ffmpeg，于是用 JCE AES/CTR 自实现同样效果。

流程（`PlayerActivity.playEpisode`）：
1. `resolveVariant(vid)` 走 `Playback.fetchBatch` → `SignV5.buildPlaybackV5` 得 App v5 变体；`Playback.pickVariant` auto 选最高1080p（1080×1920，字节码 bytevc1→HEVC，码率约774kbps）。
2. `Playback.parseModel` 从 `encrypt_info` 同时取 `spade_a`（Spade.deriveContentKey→16B CENC content key，hex）与 `kid`（16B）；`Variant` 新增 `keyId`。实测第1集 `key=fbe4e882…0d46 kid=6b194362…ebeb`，与 openhongguo 0.4.2 返回的 contentKey 一致。
3. `Mp4CencDecryptor.prepare(context, variant, vid, UA)`：下载原始加密 MP4（HttpURLConnection，浏览器桌面 UA，备用 backup_url 逐个试）到内存；已解密缓存 `cache/decrypted/v5-<vid>.mp4` 存在直接复用。
4. `decryptMp4(src,key)`：
   - 解析 moov/trak/mdia/minf/stbl；对每条轨找 `senc`（stbl 内）与 `tenc`（在 encv/enca→sinf→schi 内，直接字节搜索定位）。
   - `tenc` v0 payload：`[versionflags4][reserved1][reserved1][isProtected1=01][perSampleIVSize1=08][KID16]`（注意 isProtected 是 payload 偏移6即 type 位置+10，不是+5——之前误读会以为不是加密）；`senc`：`[versionflags4][sample_count4]` 后每样本 **8 字节 IV**（`flags & 2` 子样本格式不支持，当前流 flags=0）。共两轨：视频 3529 样本/音频 2536 样本（第1集）。
   - 从 `stsz` 取 sizes、`stsc`（first_chunk/samples_per_chunk 游程）与 `stco` 算每样本 mdat 文件偏移；校验样本数、边界。
   - 每样本用 `AES/CTR/NoPadding`，key=16B contentKey，IV=8B senc IV 后补8字节0，解 `len=sizes[i]` 字节写回副本。
   - 解密后改元数据：所有 `tenc` 的 isProtected=0、IVSize=0；把 stsd 样本入口 `encv`→`frma` 里的原始格式（本剧为 `hvc1`）、`enca`→`mp4a`。否则 ExoPlayer 仍会当加密轨/需 DRM。
   - 输出普通明文 MP4 写 `.part` 后原子改名。
5. `playEpisode` 对加密变体设置本地 `Uri.fromFile(file)`，MediaItem MIME `video/mp4`；`DefaultMediaSourceFactory(DefaultDataSource.Factory(this,httpFactory))`——**必须用 DefaultDataSource 包一层**，一开始只传 DefaultHttpDataSource.Factory 会把 `file://` 当 HTTP 失败（0.1.22 错误）。明文兜底变体 contentKey=null 仍用远程 URL。
6. 日志会打：`CENC 下载加密源 …B`、`CENC 轨解密完成 samples=… ivSize=8`、`CENC 还原 sample entry encv -> hvc1`、`开始播放 vid=… quality=1080p codec=hevc 1080x1920 source=App v5 CENC→本地明文…`。

算法验证（开发机）：
- Node 原型与 Kotlin `Mp4CencDecryptor.decryptMp4`（JVM 反射调用，`tv\build\TestKotlinCenc.java`）对 `tv\build\sample-encrypted.mp4`（openhongguo 0.4.2 返回的 360p 加密流）解密：ffprobe 识别 `hevc Main 360x640 nb_frames=3529` + `aac 2536`，时长117.63s，`ffmpeg -frames:v 5 -f null -` exit 0。密文/明文同长度 3,553,022B。
- 电视实测第30集：`v5 片源[…] 1080x1920 bitrate=774509 key=783a3d23…0194 kid=6b14d7af…ebeb` → `CENC 下载加密源 15353159B` → 两轨解密 → 开始播放1080p HEVC→ 无 ExoPlayer error，`OMX.MS.HEVC.Decoder` 执行输出 NativeWindow。缓存文件 `cache/decrypted/v5-7716029210988399640.mp4` 15,353,159B。
- 电视实测第1集：缓存 `v5-7716029213534325784.mp4` 11,437,521B，1080p HEVC，正常播放。

### 5. 画面比例（0.1.21 起，0.1.24 修正居中）
- `PlayerActivity.root` 下加 `AspectRatioFrameLayout`（media3-ui）：`resizeMode=RESIZE_MODE_FIT`、黑底，`surfaceView` 与 `danmakuView` 均放入该容器（弹幕只覆盖视频区域），状态文字仍在 root。
- `Player.Listener.onVideoSizeChanged(videoSize)`：`ratio = width * pixelWidthHeightRatio / height`，`aspectFrame.setAspectRatio(ratio)`；日志 `视频尺寸 1080x1920 pixelRatio=1.0 -> aspect=0.5625 (FIT 居中不拉伸)`。
- 0.1.23 截图发现视频贴左（AspectRatioFrameLayout 测出宽约607，root FrameLayout 默认把窄子放左上）；0.1.24 给 aspectFrame 的 `FrameLayout.LayoutParams(..., gravity=Gravity.CENTER)`，最终1080×1920居中，左右各约656px黑边；横屏/超宽会按宽适配上下留黑边。截图 `tv\build\tv-0.1.24-play-ep1-centered.png`、`tv-0.1.24-play-ep30.png`。
- 说明：这是竖屏短剧（1080×1920 9:16），16:9 电视上留左右黑边是正确的“适配”，不再拉成宽屏。

## 三、版本轨迹（本轮）

| 版本 | code | 结果 |
|---|---|---|
| 0.1.20 | 21 | 上轮最终：公开明文预览兜底可行但只能前几集；等比未修 |
| 0.1.21 | 22 | 核对 GitHub v0.4.2；改回 App v5 全量流并试 Media3 ClearKey DRM：TV 找得到 clearkey plugin，但 Mp4Extractor 报 Invalid NAL length（整样本加密），失败 |
| 0.1.22 | 23 | 写 Mp4CencDecryptor 下载+解密成功（日志两轨 samples 3529/2536，缓存明文 11.4MB），ExoPlayer 用 Http 工厂打不开 file:// 报错 |
| 0.1.23 | 24 | 改 DefaultDataSource 后本地明文正常播放：1080×1920 HEVC 硬件解码；但画面贴左未居中（截图看出） |
| 0.1.24 | 25 | aspectFrame gravity=CENTER，居中留双边黑边；最终版，第1集+第30集真实出画 |

dist 中保留各中间诊断包（0.1.4–0.1.24），是否清理另行确认。

## 四、发布服务

当前后台 pid 21728，`tv\build\publish.pid`；日志 `publish.out.log / publish.err.log`。`publish.ps1` 以 `app\build.gradle.kts` 为唯一版本源，启动时快照 APK+sha256 清单，重打后必须重启。

```powershell
cd E:\code\红果短剧\tv
$old = Get-Content .\build\publish.pid -ErrorAction SilentlyContinue
if ($old) { Stop-Process -Id $old -Force -ErrorAction SilentlyContinue }
& 'C:\Users\Administrator\.gradle\wrapper\dists\gradle-9.5.0-bin\bvnork1r7n8i6kp5cnkibsc9q\gradle-9.5.0\bin\gradle.bat' :app:assembleDebug
Copy-Item .\app\build\outputs\apk\debug\app-debug.apk ..\dist\hongguotv-<版本号>-debug.apk -Force
powershell -ExecutionPolicy Bypass -File tools\publish.ps1 -Notes "不含空格的说明"
```

自动化 Start-Process 注意：`-ArgumentList` 里的 `-Notes` 值带空格会被拆成位置参数，导致 `Port` 绑定报错；用不含空格的说明或自己加引号。停止旧服务等1秒。

## 五、验证材料（tv\build）

- `tv-0.1.24-play-ep1-centered.png` — 第1集1080p HEVC，竖屏居中左右黑边，清晰无拉伸。
- `tv-0.1.24-play-ep30.png` — **第30集**（非预览）真实画面，居中，视频尺寸1080×1920。
- `tv-0.1.24-ep1.txt` / `logcat-0.1.24-ep30.txt` — CENC 解密/开始播放/视频尺寸/解码器日志。
- `sample-encrypted.mp4`、`sample-kotlin-decrypted.mp4`、`sample-decrypted-clean.mp4`、`TestKotlinCenc.java`、`inspect-mp4-boxes.mjs`、`test-cenc-decrypt.mjs` — 算法验证。
- `tv-0.1.16-home-initial-focus.png`/`tv-0.1.20-final-focus` — 焦点高亮；`tv-0.1.20-home-final.png` 首页。
- `openhongguo-src\openhongguo-main\` — GitHub 最新 main 源码（v0.4.2）对照；`media3-extractor-src` — Media3 源码，用于定位 Invalid NAL。
- 电视缓存：`cache/decrypted/v5-7716029213534325784.mp4` 11437521B（ep1）、`v5-7716029210988399640.mp4` 15353159B（ep30）。

## 六、还能优化/注意事项

1. **解密耗时/内存**：1080p 第一集下载约1秒 + 解密约0.7秒（LAN）；`decryptMp4` 在内存里同时存加密/明文副本，最大约30MB，TCL 电视当前正常。极长/高码率集若 OOM 可降720p或改流式。
2. **缓存占用**：`cache/decrypted` 每集明文10–15MB，不自动清理；长期可选“仅保留最近N集”。缓存 key 仅 vid，若上游换密钥/换清晰度需手动清该 cache 目录。
3. **CENC 兼容性**：绝对路径只处理非分片（moov + senc/stco/stsc/stsz/stsz）且 flags=0、IV 8/16、单 key，不支持 co64/subsample（flags&2）。当前红果 v5 流实测符合。若以后上游改格式，先看 `CENC 下载/解密失败` 日志再用 ffprobe 查样本。
4. **公开源兜底**：仍保留 `SeriesApi.fetchFallbackPlayInfo`，只有 v5 两次取流都失败才用，可能仅预览。正常全量走 v5。v5 首身份若被风控会返回200空，自动 rotate 新身份重试（登录cookie不动）。
5. **Media3 ClearKey 不可用于此整样本流**，不要再把原始加密流直接交 ExoPlayer DRM。
6. 焦点/搜索/详情等上轮遗留见前文思路；本文件已覆盖关键现状。`CencDecryptDataSource.kt` 与 `Playback` 里部分调试日志仍保留但不再被播放使用（CencDecryptDataSource 可以日后删）。

## 七、关键代码位置

- `net\Mp4CencDecryptor.kt` — 本轮核心：下载加密MP4 → 解析 stbl/tenc/senc → JCE AES-CTR 逐样本解密 → 还原 hvc1/mp4a + tenc 清零 → cache/decrypted 明文。
- `ui\PlayerActivity.kt` — `buildPlayer` DefaultDataSource(HTTP)+DefaultMediaSourceFactory；`playEpisode` 对 encrypted variant 调解密并 `Uri.fromFile`；`AspectRatioFrameLayout FIT + gravity center`；`onVideoSizeChanged` 设比例；`resolveVariant` App v5 优先+身份轮换+公开兜底。
- `net\Playback.kt` — Variant 新增 `keyId`；parseModel 输出 contentKey hex + kid；`SignV5.buildPlaybackV5` 已换当前 endpoint/协议；v5响应/片源日志。
- `core\SignV5.kt` — openhongguo v0.4.2 同款 signer：零 flags 真机 medusa、field13 variant5/12、AES V5 三处修复、新 UA/x-ss-stub。
- `net\SeriesApi.kt` — fallback-play-info 仅最后兜底。
- root `package.json/package-lock.json` — openhongguo 升到 ^0.4.2（node_modules 0.4.2）。
- `tools\publish.ps1` — 发布服务。
