package com.zhongshen.hongguotv.net

import android.util.Log
import com.zhongshen.hongguotv.core.Bytes
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

const val LOG_TAG = "HgTV"

/** 一次 HTTP 请求的描述与结果。 */
data class HttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val cookie: String = "",
)

data class HttpResponse(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    fun header(name: String): String =
        headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull() ?: ""

    fun text(): String = String(Bytes.gunzipOrRaw(body), Charsets.UTF_8)

    fun json(): JSONObject = JSONObject(text())
}

object HttpClient {
    fun execute(request: HttpRequest, timeoutMs: Int = 20000): HttpResponse {
        Log.i(LOG_TAG, "HTTP ${request.method} ${shortUrl(request.url)} body=${request.body?.size ?: 0}B cookie=${if (request.cookie.isEmpty()) "-" else "yes"}")
        val conn = URL(request.url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = request.method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            for ((name, value) in request.headers) conn.setRequestProperty(name, value)
            if (request.cookie.isNotEmpty()) conn.setRequestProperty("Cookie", request.cookie)
            if (request.body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(request.body) }
            }
            val status = conn.responseCode
            val stream = if (status in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.readBytes() ?: ByteArray(0)
            @Suppress("UNCHECKED_CAST")
            val headers = (conn.headerFields ?: emptyMap<String, List<String>>())
                .filterKeys { it != null } as Map<String, List<String>>
            Log.i(
                LOG_TAG,
                "HTTP -> $status body=${body.size}B encoding=${conn.contentEncoding ?: "-"} type=${conn.contentType ?: "-"} " +
                    "server=${conn.getHeaderField("Server") ?: "-"} logid=${conn.getHeaderField("x-tt-logid") ?: "-"} ${shortUrl(request.url)}",
            )
            return HttpResponse(status, headers, body)
        } catch (e: Exception) {
            Log.e(LOG_TAG, "HTTP 异常 ${request.method} ${shortUrl(request.url)}: ${e.javaClass.simpleName}: ${e.message}", e)
            throw e
        } finally {
            conn.disconnect()
        }
    }

    /** 日志用短地址：去掉 query，只留 host+path。 */
    private fun shortUrl(url: String): String {
        val q = url.indexOf('?')
        return if (q > 0) url.substring(0, q) else url
    }
}