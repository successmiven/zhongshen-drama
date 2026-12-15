# 构建约定（务必遵守）

## 产物统一输出到 `dist`，不要再新建 `dist-版本号` 目录

用户要求：**所有更新都放在 `E:\code\红果短剧\dist` 里，不要再用 `dist-0.2.XX` 这种按版本新建目录的方式。**

标准流程：

```powershell
# 1) 改好 package.json 的 version
# 2) 直接输出到 dist（electron-builder 会用版本号命名文件，天然区分新旧）
npx electron-builder --win --x64 --config.directories.output=dist
```

注意：

- 打包前先结束正在运行的 Electron 进程，否则 `dist\win-unpacked\*` 会被占用导致失败。
- 打包后确认 `dist` 里有 `众神短剧OB Setup <版本>.exe` 与 `众神短剧OB <版本>.exe`。
- 老的 `dist-0.2.XX` 目录属于历史遗留，不再新增；是否清理另行确认。

## 出包前

- `npm run build` 必须通过（renderer + main 两段）。
- `package.json` 的 `version` 与安装包文件名一致。
- 打包偶尔会因网络抖动失败（拉 builder 资源），直接重试一次。
- 启动 Electron 做 CDP 测试前要 `Remove-Item Env:ELECTRON_RUN_AS_NODE`，否则会报 bad option。
