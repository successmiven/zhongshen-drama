package com.zhongshen.hongguotv.ui

import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.zhongshen.hongguotv.AppState
import com.zhongshen.hongguotv.R
import com.zhongshen.hongguotv.hgColor
import com.zhongshen.hongguotv.net.QrLogin
import com.zhongshen.hongguotv.net.QrPollResult
import com.zhongshen.hongguotv.net.QrStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 登录页：展示红果扫码登录二维码，轮询扫码状态，登录后保存 Cookie 并拉取云端观看记录。
 * 移植自 PC 版 src/main/account.js 的扫码流程。
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var qrImage: ImageView
    private lateinit var statusText: TextView
    private var pollJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        qrImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(hgColor(android.R.color.white))
        }
        statusText = TextView(this).apply {
            setTextColor(hgColor(R.color.hg_text))
            textSize = 18f
            gravity = Gravity.CENTER
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            addView(qrImage, LinearLayout.LayoutParams(dp(260), dp(260)))
            addView(statusText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(24)
            })
        }
        setContentView(content)

        startQrLogin()
    }

    /**
     * 取码 + 本地解码校验，最多重试 3 次。
     * 之前是「取到 JSON 就当成功」：一旦上游偶发返回的二维码图片损坏/非图片，BitmapFactory 返回 null，
     * 界面就只剩一个白块却显示“请扫码”。现在必须解出非空 Bitmap 才展示成功，否则自动重取。
     */
    private fun startQrLogin() {
        statusText.text = "正在获取二维码…"
        pollJob?.cancel()
        qrImage.setImageDrawable(null)
        lifecycleScope.launch {
            var lastError: Exception? = null
            for (attempt in 1..3) {
                try {
                    val session = QrLogin.startQrLogin()
                    android.util.Log.i("HgTV", "二维码获取成功（第${attempt}次） loginId=${session.loginId} 有效期=${session.expiresInSec}s imageLen=${session.image.length}")
                    val bitmap = decodeQrImage(session.image)
                        ?: throw IllegalStateException("二维码图片解码失败")
                    qrImage.setImageBitmap(bitmap)
                    statusText.text = "请用抖音/红果 App 扫码登录"
                    android.util.Log.i("HgTV", "二维码已展示 ${bitmap.width}x${bitmap.height}")
                    pollJob = launch { pollLoop(session.loginId) }
                    return@launch
                } catch (e: Exception) {
                    lastError = e
                    android.util.Log.w("HgTV", "获取/解码二维码失败（第${attempt}次）：${e.message ?: e.javaClass.simpleName}")
                    if (attempt < 3) {
                        statusText.text = "二维码获取重试中（$attempt/3）…"
                        delay(500)
                    }
                }
            }
            qrImage.setImageDrawable(null)
            statusText.text = "获取二维码失败：${lastError?.message ?: lastError?.javaClass?.simpleName ?: "未知错误"}，按确认键重试"
        }
    }

    private fun decodeQrImage(image: String): android.graphics.Bitmap? {
        val payload = image.substringAfterLast("base64,")
        val bytes = try {
            android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
        } catch (e: Exception) {
            throw IllegalStateException("二维码 base64 解码失败：${e.message}", e)
        }
        val head = bytes.take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        android.util.Log.i("HgTV", "二维码解码：base64Len=${payload.length} bytes=${bytes.size} headHex=$head bitmap=${bitmap?.width}x${bitmap?.height}")
        return bitmap
    }

    private suspend fun pollLoop(loginId: String) {
        while (true) {
            delay(2000)
            val result = try {
                QrLogin.pollQrLogin(loginId)
            } catch (e: Exception) {
                android.util.Log.w("HgTV", "扫码轮询异常：${e.message}")
                continue
            }
            when (result.status) {
                QrStatus.PENDING -> continue
                QrStatus.EXPIRED -> {
                    statusText.text = "二维码已过期，按确认键重新获取"
                    return
                }
                QrStatus.CANCELLED -> {
                    statusText.text = "已取消"
                    return
                }
                QrStatus.SIGNED_IN -> {
                    statusText.text = "登录成功，正在同步观看记录…"
                    AppState.onSignedIn(result.cookie)
                    finish()
                    return
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        // 按返回/确认键在过期状态下重新获取二维码
        val text = statusText.text.toString()
        if ((keyCode == android.view.KeyEvent.KEYCODE_BACK || keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                    keyCode == android.view.KeyEvent.KEYCODE_ENTER) && (text.contains("过期") || text.contains("失败"))) {
            startQrLogin()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        pollJob?.cancel()
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).toInt()
}