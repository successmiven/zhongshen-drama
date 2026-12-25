package com.zhongshen.hongguotv.net

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.zhongshen.hongguotv.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内自更新（借鉴 D:\code\安卓\安卓tv 的 UpdateChecker）。
 *
 * 背景：电视 ROM 常常拒绝 adb install，U 盘拷 APK 又麻烦。这里让应用自己
 * GET 开发机上的 version.json，发现更新就下载 APK 交给系统安装器，
 * 用户在遥控器上按确认即可。
 *
 * 开发机侧配套 tools/publish.ps1：起一个局域网 HTTP 服务发布最新 APK。
 * 升级判定只看 versionCode；versionName 只用于展示，两者都以 build.gradle.kts 为准。
 */
object UpdateChecker {

    /** 开发机发布地址（局域网 IP；换开发机时可用 `settings put global hg_update_base http://IP:端口` 覆盖）。 */
    const val DEFAULT_BASE = "http://192.168.1.2:8111"

    private const val MIME = "application/vnd.android.package-archive"
    private const val SETTING_BASE = "hg_update_base"

    /** 部分 ROM 删掉了 apk 的隐式 intent-filter，必须显式指名安装器组件；失败时回退隐式。 */
    private val INSTALLER_CANDIDATES = listOf(
        ComponentName("com.android.packageinstaller", "com.android.packageinstaller.InstallStart"),
        ComponentName("com.android.packageinstaller", "com.android.packageinstaller.ui.InstallActivity"),
    )

    data class Release(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val notes: String,
        val size: Long,
        /** 发布清单里的 APK SHA-256；旧版 publish.ps1 不带该字段时为空，仅校验大小。 */
        val sha256: String = "",
    )

    private data class CheckResult(val release: Release?, val error: String?)

    fun currentVersionCode(context: Context): Int = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionCode
    } catch (_: Throwable) {
        0
    }

    fun currentVersionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    } catch (_: Throwable) {
        ""
    }

    /** 发布服务地址：系统设置 `hg_update_base` 优先，否则用默认局域网地址。 */
    fun baseFor(context: Context): String {
        val override = try {
            Settings.Global.getString(context.contentResolver, SETTING_BASE)
        } catch (_: Throwable) {
            null
        }
        return override?.trim()?.trimEnd('/')?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: DEFAULT_BASE
    }

    /** 拉取版本清单；不可达或内容无效时返回 null。 */
    fun check(base: String = DEFAULT_BASE): Release? = fetch(base).release

    private fun fetch(base: String): CheckResult {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${base.trimEnd('/')}/version.json")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "GET"
                useCaches = false
            }
            val status = conn.responseCode
            if (status !in 200..299) {
                CheckResult(null, "HTTP $status")
            } else {
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val o = JSONObject(text)
                val code = o.optInt("versionCode")
                if (code <= 0) {
                    CheckResult(null, "版本清单缺少有效的 versionCode")
                } else {
                    CheckResult(
                        Release(
                            versionCode = code,
                            versionName = o.optString("versionName"),
                            url = o.optString("url"),
                            notes = o.optString("notes"),
                            size = o.optLong("size"),
                            sha256 = o.optString("sha256").trim().lowercase(),
                        ),
                        null,
                    )
                }
            }
        } catch (e: Throwable) {
            CheckResult(null, describe(e))
        } finally {
            conn?.disconnect()
        }
    }

    private fun describe(e: Throwable): String {
        val detail = e.message?.takeIf { it.isNotBlank() }
        return if (detail != null) "${e.javaClass.simpleName}: $detail" else e.javaClass.simpleName
    }

    /**
     * 下载 APK 到 cache/updates；本地已有文件且大小（以及清单带 sha256 时的哈希）都一致才复用。
     * 校验不通过的文件会被删掉并重新下载，避免旧版同名缓存把新包顶掉。
     */
    fun download(context: Context, release: Release, base: String = DEFAULT_BASE): File? = try {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "hongguotv-${release.versionCode}.apk")
        if (matches(out, release)) {
            out
        } else {
            if (out.exists()) out.delete()
            val tmp = File(dir, out.name + ".part")
            if (tmp.exists()) tmp.delete()
            val conn = (URL(release.url.ifEmpty { "${base.trimEnd('/')}/hongguotv.apk" }).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 60000
                useCaches = false
            }
            try {
                val status = conn.responseCode
                if (status !in 200..299) throw IOException("下载 APK 返回 HTTP $status")
                conn.inputStream.use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
                }
            } finally {
                conn.disconnect()
            }
            if (!matches(tmp, release)) {
                android.util.Log.w(
                    LOG_TAG,
                    "更新包校验失败 expectSize=${release.size} actualSize=${tmp.length()} " +
                        "expectSha=${release.sha256.take(12)} actualSha=${sha256(tmp).take(12)}",
                )
                tmp.delete()
                null
            } else {
                if (out.exists()) out.delete()
                if (!tmp.renameTo(out)) {
                    tmp.copyTo(out, overwrite = true)
                    tmp.delete()
                }
                android.util.Log.i(LOG_TAG, "更新包下载并校验通过 ${out.name} size=${out.length()} sha=${sha256(out).take(12)}")
                out
            }
        }
    } catch (e: Throwable) {
        android.util.Log.w(LOG_TAG, "下载更新失败：${describe(e)}")
        null
    }

    private fun matches(file: File, release: Release): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        if (release.size > 0L && file.length() != release.size) return false
        if (release.sha256.isNotEmpty() && sha256(file) != release.sha256) return false
        return true
    }

    private fun sha256(file: File): String = try {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    } catch (_: Throwable) {
        ""
    }

    /** 把 APK 交给系统安装器。全部组件都拉不起来时返回 false。 */
    fun launchInstaller(context: Context, apk: File): Boolean {
        val uri: Uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.update", apk)
        } catch (e: Throwable) {
            android.util.Log.w(LOG_TAG, "FileProvider 取 URI 失败：${describe(e)}")
            return false
        }
        // 先试显式组件（部分 ROM 删了隐式 filter），再回退隐式 ACTION_VIEW
        for (component in INSTALLER_CANDIDATES) {
            if (startInstall(context, uri, component)) {
                android.util.Log.i(LOG_TAG, "已调起安装器（显式 ${component.flattenToShortString()}）")
                return true
            }
        }
        val ok = startInstall(context, uri, null)
        android.util.Log.i(LOG_TAG, "已调起安装器（隐式 ACTION_VIEW）ok=$ok")
        return ok
    }

    private fun startInstall(context: Context, uri: Uri, component: ComponentName?): Boolean = try {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME)
            if (component != null) setComponent(component)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // 关键：让安装器显示"更新/覆盖安装"流程，而不是把 apk 当成新应用
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        context.startActivity(intent)
        true
    } catch (e: Throwable) {
        android.util.Log.d(LOG_TAG, "安装器通道不可用 ${component?.flattenToShortString() ?: "implicit"}：${describe(e)}")
        false
    }

    /**
     * 异步检查更新：本地 versionCode 低于远端就下载（校验大小 + SHA-256）并弹系统安装器。
     *
     * @param interactive 用户手动点了「检查更新」时为 true：连不上/已是最新也会回一条状态；
     *                    启动时的静默检查为 false：只回报「发现新版本 / 下载结果」，失败只写日志不打扰。
     * 结果都通过 [onMessage] 回调（可在后台线程回调，Activity 里自行切回主线程）。
     */
    fun checkForUpdate(context: Context, interactive: Boolean = false, onMessage: (String) -> Unit = {}) {
        val appContext = context.applicationContext
        App.scope.launch(Dispatchers.IO) {
            val mine = currentVersionCode(appContext)
            val mineName = currentVersionName(appContext)
            val base = baseFor(appContext)
            val result = fetch(base)
            val release = result.release
            if (release == null) {
                android.util.Log.w(LOG_TAG, "检查更新失败 base=$base error=${result.error}")
                if (interactive) {
                    post(context, onMessage, "检查更新失败：连不上发布服务 $base（${result.error}）")
                }
                return@launch
            }
            if (release.versionCode <= mine) {
                android.util.Log.i(
                    LOG_TAG,
                    "检查更新：已是最新 本地=$mineName($mine) 远端=${release.versionName}(${release.versionCode})",
                )
                if (interactive) {
                    post(context, onMessage, "已是最新版本 v$mineName（versionCode $mine）")
                }
                return@launch
            }
            android.util.Log.i(
                LOG_TAG,
                "检查更新：发现新版本 本地=$mineName($mine) 远端=${release.versionName}(${release.versionCode}) size=${release.size}",
            )
            post(context, onMessage, "发现新版本 v${release.versionName}（versionCode ${release.versionCode}），下载中…")
            val apk = download(appContext, release, base)
            if (apk == null) {
                post(context, onMessage, "更新下载或校验失败，请确认发布服务仍在运行后重试")
                return@launch
            }
            val ok = withContext(Dispatchers.Main) { launchInstaller(context, apk) }
            post(
                context,
                onMessage,
                if (ok) "安装包已就绪（v${release.versionName}），请在电视上按确认安装" else "无法调起安装器，请用 U 盘手动安装",
            )
        }
    }

    private fun post(context: Context, onMessage: (String) -> Unit, message: String) {
        if (context is android.app.Activity) context.runOnUiThread { onMessage(message) }
        else onMessage(message)
    }
}
