# 红果短剧 TV 版交接文档（2026-12-25 14:50 更新 · 焦点高亮 + 播放打通）

> 工程：`E:\code\红果短剧\tv`（原生 Kotlin + ExoPlayer，移植自 Electron PC 版 `E:\code\红果短剧`）
> 电视：TCL tcl_mt5879_cn（Android 11 / API 30），adb `192.168.1.79:5555`
> 开发机：`192.168.1.2`；发布服务 `http://192.168.1.2:8111`

## 一、当前状态

| 项目 | 状态 |
|---|---|
| 电视已装版本 | **versionCode 21 / versionName 0.1.20**，lastUpdateTime `2026-12-25 14:44:13`，已登录（cookie 保留），停在首页 |
| 发布服务 | **运行中** pid `2504`（`tv\build\publish.pid`）；清单 versionCode 21 / 0.1.20，size `9072866`，sha256 `5b17a1d0db8229b9ff792726bb71e178e89686b09be5806b00b71d8e357f03d3` |
| dist 最新包 | `E:\code\红果短剧\dist\hongguotv-0.1.20-debug.apk`（与构建产物一致）；0.1.4–0.1.20 均为真 versionCode 的包 |
| 自更新 | ✅ 0.1.14→…→0.1.20 全部通过应用内下载 + 系统安装器升级成功；检查更新提示不再被推荐流隐藏 |
| 扫码登录 | ✅ 二维码 512×512 正常显示，用户已扫码确认；登录态保留（之后风控换身份只换 device_id/iid/cdid/ttreq，不动 account_cookie） |
| 推荐流 | ✅ 「为你推荐」封面/剧名/集数 + 「继续观看」正常 |
| 搜索 | ✅ 输入「闪婚」得到真实短剧卡片；只保留 show_type=369 且有 raw_book_name 的剧卡，过滤小说/推广/UGC 文案卡 |
| 详情 | ✅ 标题/封面/简介/全 84 集 + 1–84 选集网格正常 |
| 遥控器焦点 | ✅ 首页卡片、顶部按钮、搜索按钮/结果卡、详情「播放」/选集均可聚焦；获焦卡放大 1.08、抬高、红色 4dp 描边、标题变红；方向键左右/上下移动正常（0.1.14 起功能，0.1.16 修好首卡初始焦点） |
| 播放 | ✅ **已实际出画面**：0.1.20 点播放 → 公开明文 H.264 MP4 → 电视硬件 `OMX.MS.AVC.Decoder` + `OMX.google.aac.decoder` 进入 Executing、输出到 NativeWindow；截图见 `tv\build\tv-0.1.20-playing.png`（剧集画面+字幕） |
| 播放的限制 | 当前优先播**官网公开明文源**；App v5 的 bytevc1 CENC 加密流已能正确取流解析，但现有 `CencDecryptDataSource` 是「整段 CTR」错误方案，不能播加密流。若某集拿不到公开源，仍会回 v5 加密源而解析失败（下一步见「六」） |

## 二、本轮修复详情

### A. 遥控器焦点完全看不见（0.1.14 修，0.1.16 完善初始焦点）
原因：`PosterCard` 是 FrameLayout，只设置了 `setOnClickListener`（clickable），没有 `isFocusable`，D-pad 根本停不到卡片；顶部按钮/选集同样不可聚焦；`card_bg` 只有默认态无 focused 态；原注释说「外层 RowPresenter 提供放大描边」但 TV 版没有 RowPresenter。
修改：
- `res/drawable/card_bg.xml` 改为 selector：`state_focused=true` → 提亮底 `hg_card_focus #2A3140` + `4dp hg_accent #FF2E4D` 圆角 12dp；pressed 也有红边；默认不变。新增颜色 `hg_card_focus`。
- 新增 `res/drawable/card_focus_ring.xml`：PosterCard 的 `foreground` 前景红色 4dp 焦点环（背景会被封面 ImageView 盖住，所以必须在最上层画）。`PosterCard` 设 `isFocusable=true`、`isFocusableInTouchMode=false`，获焦时 `animate().scaleX/Y(1.08).translationZ(14dp)` 140ms、标题变 accent 红，失焦还原 100ms；`clipChildren=false`；所有使用处的行容器也设 `clipChildren=false` 防放大被裁。
- `MainActivity` 顶部「已登录/搜索/检查更新」三个 TextView 加 `isFocusable=true`；`DetailActivity` 的「播放」按钮和每个选集格加 `isFocusable=true`；`SearchActivity` 搜索按钮原来已可聚焦，结果卡由 PosterCard 自动可聚焦。详情打开默认焦点给「播放」，搜索结果出来后默认焦点到第一张卡。
- 首页初始焦点：外层 ScrollView `isFocusable=false`，`addFeedRow` 里先对第一张「为你推荐」卡 `post { requestFocus() }` 并置 `initialFocusDone=true`，然后再 `addHistoryRowIfNeeded()`（顺序反了会被「继续观看」首卡抢焦）。0.1.15 就是历史行先抢到焦点，0.1.16 已改对。
验证（adb 方向键 + uiautomator `focused=true` 的 bounds）：
- 初始 focus `[19,219][377,531]` = 推荐第一张（被放大后的 bounds）；RIGHT → `[372,219][636,531]` 第二张；RIGHT → `[632,219][966,531]` 第三张；LEFT 回第二张；DOWN → `[372,598][588,910]` 继续观看行同列；UP 回推荐第二张。
- 截图：`tv\build\tv-0.1.16-home-initial-focus.png`（首卡红框放大）、`tv-0.1.14-focus-after-right.png`、`tv-0.1.20-home-final-focus.png`。

### B. 播放「第1集片源获取失败」根因链（0.1.15–0.1.20，逐层打穿）
1. **取流签名是旧协议**。`SignV5.buildPlaybackV5` 还是 PC 版旧的 `reading.snssdk.com/.../preload/v1` + emulator 布局 medusa（x-medusa 仅 916 字符）；上游现在一律回 HTTP 200 空 body。Android 日志 0.1.14：`v5取流响应 status=200 bodyLen=0`。
   - 从 npm `openhongguo@0.4.1` 的 WASM 抓包确认它用 Go SDK 的 `POST api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/player/v1`；成功响应 24KB JSON、5 个清晰度。
   - 下载源码 zip 到 `tv\build\openhongguo-src\openhongguo-main`（GitHub codeload，仓库 main 2026-12-25 更新），逐文件对照 `internal/protocol/sign`。
   - 先修了明显错误：`AesV3V5` 密钥扩展 `box[b].toInt()` 未 `and 0xFF`（ArrayIndexOutOfBounds Index -59）；`initial` 右移应是 `shr` 有符号；`getIvV5` 字节未按无符号 `and 0xFF`；AES 加密/解密的移位与 JS vs Go 均核对。与旧 PC JS 对照 AES 4 个 khronos 余数 SHA 全一致，但发现当前上游要的是 **Go SDK v04.10.03 的新版 medusa**（旧 emulator 布局 flags=4480 等已失效）：
     - 新 `field13`：variant 由 `ivOf(...) & 15` 选择，只支持 **5（改版 MD5 压缩）与 12（原 hashF13V5 的 16 字节头 + 新 4 字节 APHash 尾）**，否则 `_rticket` 毫秒抖动重试；旧代码只接受 12，并且尾巴用旧 sumMd5。
     - 新 medusa：**真实设备布局**（device block 到 field40；env fields 18/19/20；message field7 也带版本），flags=全零 8 字节，field21 `status=369`（377 会空响应），进程 PID/PPID/Launch/递增 counter；设备存储/内存由 `sha256("medusa-device\0"+deviceId)` 派生；JSON field24 新格式含 `sts/lp/fl/do:0`。
     - 新 `x-helios` 仍 md5(le32(random)||"8662") 的 34 轮 ARX；`x-gorgon/ladon/argus` 这一路不用。
   - Kotlin 在 `core/SignV5.kt` 内实现：`F13V5_*` 常量、`f13V5Tail`、`f13V5HeadMd5`、`f13V5Digest`、`medusaDeviceOf/DeviceBlock`、`currentMedusaV5`、并重写 `buildPlaybackV5` 为上述新 endpoint/参数顺序/UA/x-ss-stub/真实 x-helios/x-medusa。对照 Go 源码 golden 向量：variant5 测试向量 Kotlin 输出 `0f9a18cf…5030` 与 Go `f13V5` 完全一致；新 Kotlin medusa 长度 1104（与 SDK 工作包一致），把 Kotlin 重算的 medusa 放进新鲜 SDK 请求（同 URL/body/ts）实测返回 24,720B 成功；整套 Kotlin 请求用 SDK 身份发 Node fetch 返回 24,753B JSON。
2. **旧设备身份会被风控**。TV 当时身份 `67494878912282` 用新签名+新协议仍回 200 空；用 openhongguo SDK 注入该身份也空；而 SDK 新注册的 Redmi 身份成功，**把身份换成 app 里 DeviceRegister 新注册的身份后新签名请求也成功（带不带登录 Cookie 都返回 24,753B）**。→ `PlayerActivity.resolveVariant` 在 v5 无结果时 `AppState.rotateIdentity()` 换新身份重试一次；仍失败才作罢。`Playback.fetchBatch` 的 catch 不再静默，打印 `v5取流批次失败…`。`Playback.requestSlice` 同时带上 `App.store.accountCookie`（登录 Cookie 与匿名身份独立，换身份不会掉登录）。当前电视身份已换成新注册的并被上游接受。
3. **解析器把可用片源全丢了**。取流成功后日志 `v5 片源[…] codec=bytevc1 360x640 … spadeLen=52 key=true rawUrls=2 resolvedUrls=0 keySeed=false`，随后 `App 取流没有可播放片源`。原因：`Playback.resolveMediaUrl` 用 Kotlin `Regex("^https?://").matches(plain)`，**Kotlin 的 matches 是整串匹配**，带路径的 URL 永远 false（JS `test` 是前缀搜索）→ 全部 URL 被丢。改成 `containsMatchIn` 后 5 个档位 `resolvedUrls=2`，`parseModel` 产出 360p/480p/540p/720p/1080p bytevc1 变体。
4. **数据源在加载线程访问 ExoPlayer**。0.1.18 拿到片源但播放器报 `ERROR_CODE_IO_UNSPECIFIED`；全量 logcat：`ExoPlayerImpl.getCurrentTimeline ← PlayerActivity.getCurrentContentKey(PlayerActivity.kt:155) ← createDataSource.open`，异常 `Player is accessed on the wrong thread. Current thread ExoPlayer:Loader... Expected main`。`currentContentKey` 原用 `player?.currentMediaItem?.mediaId`。→ 新增 `@Volatile activeVid` 与 `@Volatile activeContentKey`，在 `playEpisode` 主线程确定 Variant 时写入快照；`currentContentKey` 只读 activeContentKey，不再访问 player，也不从 prefetch 猜（prefetch 可能是另一路加密变体）。
5. **CENC 加密流不能靠整段 CTR 解**。0.1.19 不再 wrong-thread，但 ExoPlayer `UnrecognizedInputFormatException`。抓媒体文件分析：原始 MP4 头是明文 `ftypisom…`，moov 中有 `encv/hvc1/tenc/senc/saiz/saio`，是标准 **CENC 样本级加密**（bytevc1），而 `CencDecryptDataSource` 从文件偏移0整段 AES-CTR 解密会把 ftyp/moov 头也解坏（试算 CTR 后头部乱码）。PC 用 ffmpeg/mpv 能解；TV 没实现样本级解密。
   - 当前方案（0.1.20）：`resolveVariant` **优先调官网公开明文源** `POST https://hongguoduanju.com/api/video/protected/fallback-play-info {"item_id": vid}` → `main_url` 是明文 H.264 `avc1` MP4（约 9MB，无 tenc/senc，浏览器 UA 200），直接交给 ExoPlayer，`contentKey=null`。公开源拿不到时才走 v5 加密（现阶段会失败）。
   - 为避免 active prefetch 选了 v5 加密片源、当前播放却是公开源导致误解密，`activeContentKey` 只来自最终选中的 Variant（公开源为 null）。
   - 验证：0.1.20 实际点播放，`logcat-0.1.20-playing.txt` 中 `取流命中公开明文源`、`OMX.MS.AVC.Decoder` 初始化 360x640 video/avc、`OMX.google.aac.decoder` 进入 Executing、`To NativeWindow 1`，并截到真实播放画面 `tv\build\tv-0.1.20-playing.png`。

### C. 前一阶段已修并保持的（详见 git 历史/旧版本文档）
- 自更新发布链路：`tools\publish.ps1` 以 build.gradle.kts 为唯一版本源，校验 output-metadata，sha256 清单，UTF-8 BOM；隐藏后台启动。
- PureSign x-medusa v3：AES 轮次 `1..2`、`shl 5`、messageRand 无符号；feed/search/detail 全部恢复。
- 主线程 UI：Main/Search/Detail/Player 协程主线程启动、阻塞取流 withContext(IO)；推荐/搜索/详情正常渲染。
- 扫码：QrLogin 取码后 Base64/PNG 解码校验，失败重试3次；过期/失败确认键重取。
- 搜索：GET sinfonlinea `search/tab/v` 六头签名，解析 search_tabs→tab11→video_data，show_type=369 & raw_book_name 过滤，封面 HEIC→webp。
- 详情：`_ROUTER_DATA` 从捕获组 `{` 开始；分集 POST `novel/player/video_detail/v1` 取全 84 集。
- 检查更新提示：推荐成功后 `statusText.visibility=GONE` 会隐藏提示，回调里重新 `VISIBLE`。

## 三、版本轨迹（0.1.14 以后）

| versionName | code | 内容/结果 |
|---|---|---|
| 0.1.13 | 14 | 上轮最终版（feed/search/详情/二维码已好；焦点/播放未修） |
| 0.1.14 | 15 | 焦点高亮+缩放、按钮/选集可聚焦；SignV5 明显错误修掉；播放仍空响应 |
| 0.1.15 | 16 | 移植当前 Go SDK 新版 medusa/field13/endpoint + 风控自动换身份；取流返回 24KB，但解析 resolvedUrls=0 → 无片源 |
| 0.1.16 | 17 | URL scheme 正则修好，5 档片源解析成功；但数据源 wrong-thread → IO_UNSPECIFIED；同时修正首页首卡初始焦点 |
| 0.1.17 | 18 | 单条片源日志诊断（codec/分辨率/url数） |
| 0.1.18 | 19 | 修 Regex.matches→containsMatchIn，resolvedUrls=2；ExoPlayer 报 UnrecognizedInputFormat（CENC整段误解密） |
| 0.1.19 | 20 | activeVid/contentKey 快照修 wrong-thread；仍 UnrecognizedInputFormat → 判定 CENC 问题 |
| 0.1.20 | 21 | 优先公开明文 H.264 源，实际播放成功（硬件解码+画面）；最终当前版 |

dist 中保留诊断中间包，属本轮产物，是否清理另行确认。

## 四、发布服务

当前后台 pid 2504，`tv\build\publish.pid`；日志 `tv\build\publish.out.log / publish.err.log`。脚本启动时快照 APK+清单，**重打后必须重启服务**。

```powershell
cd E:\code\红果短剧\tv
$old = Get-Content .\build\publish.pid -ErrorAction SilentlyContinue
if ($old) { Stop-Process -Id $old -Force -ErrorAction SilentlyContinue }
& 'C:\Users\Administrator\.gradle\wrapper\dists\gradle-9.5.0-bin\bvnork1r7n8i6kp5cnkibsc9q\gradle-9.5.0\bin\gradle.bat' :app:assembleDebug
Copy-Item .\app\build\outputs\apk\debug\app-debug.apk ..\dist\hongguotv-<版本>-debug.apk -Force
powershell -ExecutionPolicy Bypass -File tools\publish.ps1 -Notes "更新说明"
```

注意：从 pwsh 用 `Start-Process -ArgumentList` 传带空格的 `-Notes` 会被拆成位置参数报 `Port` 绑定错误，自动化请用不含空格的说明；交互终端直接 `-Notes "带 空格"` 没问题。每次发版必须同时递增 versionCode + versionName 并重打。停止发布服务后等约1秒再启动。

## 五、验证材料

- 焦点：`tv\build\tv-0.1.16-home-initial-focus.png`（0.1.20 同一焦点代码，`tv-0.1.20-home-final-focus.png` 按下右键后首卡红框放大）；uiautomator focused bounds 移动记录见对话，`tv-0.1.14-focus-after-right.png`。
- 播放成功：`tv\build\tv-0.1.20-playing.png`（实际剧集画面+字幕）；`tv\build\logcat-0.1.20-playing.txt`（`取流命中公开明文源`、`OMX.MS.AVC.Decoder ... Executing`、`To NativeWindow 1`）。
- 0.1.20 最终首页：`tv\build\tv-0.1.20-home-final.png`。
- 取流新协议调试：`tv\build\sdk-playback-wire.json`（openhongguo 成功请求）、`playback-response-kotlin-anon-install.json`（Kotlin 新签名成功响应）、`sample-encrypted.mp4`（抓到的 CENC 样本）、`node-v5-components.json / kotlin-components.txt` 等。
- 源码参考：`tv\build\openhongguo-src\openhongguo-main\internal\protocol\sign\`（Go 现行 v5 签名器/测试向量）；这些都是 build 下临时物，已忽略。

## 六、剩余问题 / 下一步

1. **保护集（公开明文源不可用）的 CENC 解密**：目前 `CencDecryptDataSource` 不可用。两条路：① 用 Media3 `DefaultDrmSessionManager` + ClearKey `MediaDrm`（CLEARKEY UUID）让 ExoPlayer 原生做 CENC 样本级解密（需要 kid/key 或 license callback）；② 手动按 MP4 `tenc/senc/saiz/saio` 样本表对 mdat 样本做 AES-CTR 解密（工作量较大）。至少 0.1.20 对能取到公开 CDN 的集可播放；自动连播下一集如拿不到公开源会回 v5 加密失败。
2. **当前身份可能再次被风控**：`resolveVariant` 只会因 v5 空响应换新身份一次，但 0.1.20 公开源优先后 v5 结果不再决定播放；若某天公开源也空/失效需回归 v5 时该机制仍有效。若遇播放失败，先 `logcat -s HgTV:V` 看 `取流命中公开明文源` 是否出现。
3. `Playback.fetchBatch`/`prefetchNeighborhood` 仍会在后台发 v5（得到加密变体）但播放不采用；可精简以减流量，不影响功能。
4. 其他：云同步上报/弹幕完整回放未系统验证；纯遥控器在搜索输入法/登录页的焦点体验仍可打磨；旧 dist 诊断包可择机清理；Gradle `:app:testDebugUnitTest` 的 ClassNotFound 环境问题未修（JVM 手动自检和 Go 向量对照均通过）。
5. 本次调试中曾临时清空电视的 `identity` 让 app 重新注册（备份 `tv\build\prefs-before-rotate.xml`），`account_cookie` 全程保留、未卸载应用。最终电视显示「已登录」。

## 七、常用命令

```powershell
$adb = 'C:\Users\Administrator\AppData\Local\Android\Sdk\platform-tools\adb.exe'; $d='192.168.1.79:5555'
& $adb -s $d shell "dumpsys package com.zhongshen.hongguotv | grep -E 'versionCode|versionName|lastUpdateTime'"
& $adb -s $d shell "am start -W -S --activity-clear-task -n com.zhongshen.hongguotv/.MainActivity"     # 冷启首页
& $adb -s $d shell "am start -W -S --activity-clear-task -n com.zhongshen.hongguotv/.MainActivity --es query '闪婚'"  # 深链搜索
& $adb -s $d shell input keyevent 22   # RIGHT；21 LEFT；20 DOWN；19 UP；23 OK
& $adb -s $d shell input touchscreen tap 150 350   # 搜索结果第一张
& $adb -s $d shell input touchscreen tap 505 304   # 详情播放按钮
& $adb -s $d logcat -c; & $adb -s $d logcat -d -v time -s HgTV:V
& $adb -s $d logcat -d -v time | Select-String 'ExoPlayer|OMX\.|Playback error'
& $adb -s $d exec-out screencap -p > shot.png
```

## 八、关键代码位置

- `ui\PosterCard.kt` + `res\drawable\card_bg.xml` + `card_focus_ring.xml` + `colors.xml` — 焦点样式/放大。
- `MainActivity.kt` — 按钮可聚焦；首卡初始焦点（`initialFocusDone`，先于历史行）；更新提示可见性。
- `DetailActivity.kt` / `SearchActivity.kt` — 播放按钮/选集/搜索按钮可聚焦，结果卡默认焦点。
- `core\SignV5.kt` — 当前 Go SDK 版 v5 签名（新 medusa/field13/AES 修复/新 endpoint/UA/x-ss-stub）。
- `net\Playback.kt` — v5 请求带 Cookie；解析日志；`Regex.containsMatchIn` URL 判断；换身份由 Player 调。
- `ui\PlayerActivity.kt` — 主线程 UI；`resolveVariant` 公开明文源优先→预取→v5+换身份重试；`activeVid/activeContentKey` @Volatile 快照；data source 不再访问 player。
- `ui\player\CencDecryptDataSource.kt` — 旧整段 CTR 实现，**当前保护集不可用**，待替换。
- `net\SeriesApi.kt` — 搜索/详情/全量分集/公开 fallback API。
- `core\PureSign.kt` — v3 六头签名（feed/search）。
