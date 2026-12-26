package com.infohub.app.net

import com.infohub.app.core.BoundedInputStream
import com.infohub.app.core.DnsResolver
import com.infohub.app.core.SSRFBlockedException
import com.infohub.app.core.SSRFGuard
import com.infohub.app.core.SystemDnsResolver
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

data class HttpResponse(
    val statusCode: Int,
    val finalUrl: String,
    val body: ByteArray,
    val contentType: String?,
    val etag: String?,
    val lastModified: String?,
    val latencyMs: Long
) {
    val isNotModified: Boolean get() = statusCode == HttpURLConnection.HTTP_NOT_MODIFIED
    val isSuccess: Boolean get() = statusCode in 200..299
}

class CancellationToken {
    private val cancelled = AtomicBoolean(false)
    private val activeConn = AtomicReference<HttpURLConnection?>(null)

    val isCancelled: Boolean get() = cancelled.get()

    internal fun attach(conn: HttpURLConnection?) {
        activeConn.set(conn)
        if (cancelled.get()) {
            conn?.disconnect()
        }
    }

    fun cancel() {
        cancelled.set(true)
        activeConn.getAndSet(null)?.disconnect()
    }
}

class SafeHttpClient(
    private val dnsResolver: DnsResolver = SystemDnsResolver
) {

    fun get(
        url: String,
        maxBytes: Long = BoundedInputStream.LIMIT_FEED_BYTES,
        etag: String? = null,
        lastModified: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        cancellationToken: CancellationToken? = null,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        allowPrivateLan: Boolean = false
    ): HttpResponse {
        val headers = LinkedHashMap<String, String>(extraHeaders)
        if (!etag.isNullOrBlank()) {
            headers["If-None-Match"] = etag
        }
        if (!lastModified.isNullOrBlank()) {
            headers["If-Modified-Since"] = lastModified
        }
        return execute(
            initialUrl = url,
            initialMethod = "GET",
            initialBody = null,
            maxBytes = maxBytes,
            initialHeaders = headers,
            cancellationToken = cancellationToken,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            allowPrivateLan = allowPrivateLan
        )
    }

    fun postJson(
        url: String,
        jsonBody: String,
        maxBytes: Long = 512L * 1024L,
        extraHeaders: Map<String, String> = emptyMap(),
        cancellationToken: CancellationToken? = null,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        allowPrivateLan: Boolean = false
    ): HttpResponse {
        val headers = LinkedHashMap<String, String>(extraHeaders)
        headers["Content-Type"] = "application/json; charset=UTF-8"
        return execute(
            initialUrl = url,
            initialMethod = "POST",
            initialBody = jsonBody.toByteArray(StandardCharsets.UTF_8),
            maxBytes = maxBytes,
            initialHeaders = headers,
            cancellationToken = cancellationToken,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            allowPrivateLan = allowPrivateLan
        )
    }

    private fun execute(
        initialUrl: String,
        initialMethod: String,
        initialBody: ByteArray?,
        maxBytes: Long,
        initialHeaders: Map<String, String>,
        cancellationToken: CancellationToken?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        allowPrivateLan: Boolean
    ): HttpResponse {
        val startNs = System.nanoTime()
        var currentUrl = initialUrl
        var method = initialMethod
        var requestBody = initialBody
        val headers = LinkedHashMap<String, String>(initialHeaders)

        for (hop in 0..MAX_REDIRECTS) {
            if (cancellationToken?.isCancelled == true) {
                throw IOException("请求已取消")
            }

            val target = SSRFGuard.resolveAndValidate(currentUrl, dnsResolver, allowPrivateLan)
            val conn = target.uri.toURL().openConnection() as HttpURLConnection

            cancellationToken?.attach(conn)
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.requestMethod = method
                conn.useCaches = false

                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.setRequestProperty("Accept-Encoding", "gzip")
                conn.setRequestProperty("Accept", "*/*")

                for ((k, v) in headers) {
                    conn.setRequestProperty(k, v)
                }

                if (requestBody != null && (method == "POST" || method == "PUT" || method == "PATCH")) {
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(requestBody.size)
                    conn.outputStream.use { os ->
                        os.write(requestBody)
                        os.flush()
                    }
                }

                val code = conn.responseCode
                if (code in REDIRECT_CODES) {
                    if (hop >= MAX_REDIRECTS) {
                        throw IOException("重定向次数超过上限 ($MAX_REDIRECTS)")
                    }
                    val location = conn.getHeaderField("Location")?.trim()
                        ?: throw IOException("重定向缺少 Location 头 ($code)")
                    val nextUrl = try {
                        target.uri.resolve(SSRFGuard.normalizeRawUrl(location)).toString()
                    } catch (_: Exception) {
                        throw SSRFBlockedException("无效的重定向目标: $location")
                    }
                    val nextHost = try {
                        URI(nextUrl).host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)
                    } catch (_: Exception) {
                        null
                    }
                    if (nextHost != null && nextHost != target.host) {
                        stripSensitiveHeaders(headers)
                    }
                    if (code == HttpURLConnection.HTTP_SEE_OTHER) {
                        method = "GET"
                        requestBody = null
                    }
                    currentUrl = nextUrl
                    continue
                }

                val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
                val contentType = conn.getHeaderField("Content-Type")
                val respEtag = conn.getHeaderField("ETag")
                val respLastMod = conn.getHeaderField("Last-Modified")

                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    return HttpResponse(
                        statusCode = code,
                        finalUrl = currentUrl,
                        body = ByteArray(0),
                        contentType = contentType,
                        etag = respEtag,
                        lastModified = respLastMod,
                        latencyMs = latencyMs
                    )
                }

                val rawStream: InputStream? = if (code in 200..399) {
                    conn.inputStream
                } else {
                    conn.errorStream
                }

                val bodyBytes = if (rawStream != null) {
                    val encoding = conn.getHeaderField("Content-Encoding").orEmpty().lowercase(Locale.ROOT)
                    val decodedStream: InputStream = if (encoding.contains("gzip")) {
                        GZIPInputStream(BoundedInputStream(rawStream, maxBytes))
                    } else {
                        rawStream
                    }
                    BoundedInputStream.readAllBytesBounded(decodedStream, maxBytes)
                } else {
                    ByteArray(0)
                }

                return HttpResponse(
                    statusCode = code,
                    finalUrl = currentUrl,
                    body = bodyBytes,
                    contentType = contentType,
                    etag = respEtag,
                    lastModified = respLastMod,
                    latencyMs = latencyMs
                )
            } finally {
                cancellationToken?.attach(null)
                conn.disconnect()
            }
        }
        throw IOException("重定向异常终止")
    }

    private fun stripSensitiveHeaders(headers: MutableMap<String, String>) {
        val iterator = headers.entries.iterator()
        while (iterator.hasNext()) {
            val keyLower = iterator.next().key.lowercase(Locale.ROOT)
            if (keyLower in SENSITIVE_HEADERS) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS: Int = 8_000
        const val READ_TIMEOUT_MS: Int = 12_000
        const val MAX_REDIRECTS: Int = 5
        const val USER_AGENT: String = "InfoHub/2.0.4 (Android; Native-Kotlin)"

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val SENSITIVE_HEADERS = setOf(
            "authorization",
            "proxy-authorization",
            "cookie",
            "if-none-match",
            "if-modified-since"
        )
    }
}
