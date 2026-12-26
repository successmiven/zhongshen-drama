package com.zhongshen.hongguotv.net

import android.content.Context
import android.os.Build
import android.util.Log
import com.zhongshen.hongguotv.R
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android 4.4.2（API19）默认不一定对客户端启用 TLSv1.2。现代红果接口/CDN/头像要求 TLS1.2，
 * 因此老系统启动时安装只启用 TLS1.2/1.1/1.0（优先1.2）的默认 SSLSocketFactory，并补充 GCM 套件。
 * Android 5.0+ 不安装，保持系统默认。
 */
object TlsCompat {
    @Volatile var installed = false
        private set

    fun installGlobalForLegacy(context: Context) {
        if (Build.VERSION.SDK_INT >= 20 || installed) return
        try {
            val system = systemTrustManager()
            // 2013 年的老 ROM 没有 DigiCert Global Root G2（红果 *.fqnovel.com/*.hongguoduanju.com 的根）。
            // 仅补入这一个公开根证书，仍由系统 TrustManager + 系统 HostnameVerifier 做链和域名校验，不是 trust-all。
            val extra = bundledTrustManager(context, R.raw.digicert_global_root_g2)
            val manager: X509TrustManager = if (extra != null && system != null) {
                SystemPlusBundledTrust(system, extra)
            } else system ?: extra ?: throw IllegalStateException("无可用信任管理器")
            val sslContext = SSLContext.getInstance("TLSv1.2")
            sslContext.init(null, arrayOf(manager), SecureRandom())
            HttpsURLConnection.setDefaultSSLSocketFactory(LegacyTlsSocketFactory(sslContext.socketFactory))
            installed = true
            Log.i("HgTV", "API19 TLS兼容层已启用 TLSv1.2优先 + DigiCert Global Root G2")
        } catch (t: Throwable) {
            Log.e("HgTV", "API19 TLS兼容层安装失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun systemTrustManager(): X509TrustManager? {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
    }

    private fun bundledTrustManager(context: Context, rawId: Int): X509TrustManager? {
        val der = context.resources.openRawResource(rawId).use { it.readBytes() }
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
        keyStore.load(null, null)
        keyStore.setCertificateEntry("legacy-public-root", cert)
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(keyStore)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
    }

    /** 系统已信任的直接通过；旧 ROM 不认识的公开根再用随包根证书验证。任何校验失败都会抛出 CertificateException。 */
    private class SystemPlusBundledTrust(
        private val system: X509TrustManager,
        private val bundled: X509TrustManager,
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            system.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            try {
                system.checkServerTrusted(chain, authType)
            } catch (_: CertificateException) {
                bundled.checkServerTrusted(chain, authType)
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + bundled.acceptedIssuers
    }

    private class LegacyTlsSocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private val modernCiphers = listOf(
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_DHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384",
        )

        private fun harden(socket: Socket): Socket {
            if (socket is SSLSocket) {
                try {
                    val supported = socket.supportedProtocols.toSet()
                    val wanted = listOf("TLSv1.2", "TLSv1.1", "TLSv1").filter { it in supported }
                    if (wanted.isNotEmpty()) socket.enabledProtocols = wanted.toTypedArray()
                    val supportedCiphers = socket.supportedCipherSuites.toSet()
                    val enabled = socket.enabledCipherSuites.toMutableSet()
                    enabled.addAll(modernCiphers.filter { it in supportedCiphers })
                    socket.enabledCipherSuites = enabled.toTypedArray()
                } catch (t: Throwable) {
                    Log.w("HgTV", "TLS套件设置失败，保留系统默认：${t.javaClass.simpleName}")
                }
            }
            return socket
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(): Socket = harden(delegate.createSocket())
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            harden(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int): Socket = harden(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            harden(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = harden(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            harden(delegate.createSocket(address, port, localAddress, localPort))
    }
}
