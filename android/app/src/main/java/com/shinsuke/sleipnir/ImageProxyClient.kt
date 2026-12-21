package com.shinsuke.sleipnir

import android.net.Uri
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Shared image request proxy for WebViewClient and ServiceWorkerClient.
 * Routes only cookie-free static image CDNs (i.pximg.net / pbs.twimg.com) through the Rust
 * 2-tier RAM/Disk cache and Keep-Alive HTTP pool.
 */
object ImageProxyClient {
    private val EMPTY_BYTES = ByteArray(0)
    private val RESPONSE_HEADERS = mapOf(
        "Cache-Control" to "public, max-age=86400",
    )

    @Volatile
    private var swInstalled = false

    /**
     * Zero-JNI fast host check matching Rust `site_rules::is_supported_image_host`.
     * Strictly enforces HTTPS, no userinfo (`@`), no backslash, and default port (or 443).
     */
    fun isSupportedImageHostFast(url: String): Boolean {
        val t = url.trim()
        if (t.length < 9 || !t.regionMatches(0, "https://", 0, 8, ignoreCase = true)) {
            return false
        }
        val start = 8
        val len = t.length
        var end = len
        for (i in start until len) {
            val c = t[i]
            if (c == '/' || c == '?' || c == '#') {
                end = i
                break
            }
        }
        if (start >= end) return false
        var colonIdx = -1
        for (i in start until end) {
            val c = t[i]
            if (c == '@' || c == '\\') return false
            if (c == ':') {
                if (colonIdx >= 0) return false
                colonIdx = i
            }
        }
        var hostEnd = end
        if (colonIdx >= 0) {
            if (!t.regionMatches(colonIdx + 1, "443", 0, 3) || end - (colonIdx + 1) != 3) {
                return false
            }
            hostEnd = colonIdx
        }
        while (hostEnd > start && t[hostEnd - 1] == '.') {
            hostEnd--
        }
        val hostLen = hostEnd - start
        if (hostLen == 11 && t.regionMatches(start, "i.pximg.net", 0, 11, ignoreCase = true)) {
            return true
        }
        if (hostLen == 13 && t.regionMatches(start, "pbs.twimg.com", 0, 13, ignoreCase = true)) {
            return true
        }
        return false
    }

    /**
     * Infers MIME type from image magic bytes first, then URL query/extension.
     */
    fun inferMimeType(url: String, bytes: ByteArray): String {
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte()
        ) {
            return "image/gif"
        }
        if (bytes.size >= 12 &&
            bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte() &&
            bytes[8] == 'a'.code.toByte() && bytes[9] == 'v'.code.toByte() &&
            bytes[10] == 'i'.code.toByte() &&
            (bytes[11] == 'f'.code.toByte() || bytes[11] == 's'.code.toByte())
        ) {
            return "image/avif"
        }
        val lower = url.lowercase()
        return when {
            lower.contains("format=webp") || lower.endsWith(".webp") -> "image/webp"
            lower.contains("format=png") || lower.endsWith(".png") -> "image/png"
            lower.contains("format=gif") || lower.endsWith(".gif") -> "image/gif"
            lower.contains("format=avif") || lower.endsWith(".avif") -> "image/avif"
            else -> "image/jpeg"
        }
    }

    /**
     * Fetches supported static CDN images via Rust 2-tier cache.
     * Skips caching in incognito tabs and delegates non-GET / Range / Authorization requests
     * back to WebView so HTTP semantics remain intact.
     */
    fun interceptImageRequest(
        request: WebResourceRequest,
        isIncognito: Boolean,
    ): WebResourceResponse? {
        if (isIncognito) return null
        if (request.isForMainFrame) return null
        if (!request.method.equals("GET", ignoreCase = true)) return null
        val headers = request.requestHeaders
        if (headers != null && headers.keys.any {
                it.equals("Range", ignoreCase = true) ||
                    it.equals("Authorization", ignoreCase = true)
            }
        ) {
            return null
        }
        val reqUrl = request.url?.toString() ?: return null
        if (!isSupportedImageHostFast(reqUrl)) return null

        val effectiveUrl = RustBridge.rewriteImageUrl(reqUrl) ?: reqUrl
        val bytes = RustBridge.fetchImageBytes(effectiveUrl) ?: return null
        if (bytes.isEmpty()) return null

        val mime = inferMimeType(effectiveUrl, bytes)
        return WebResourceResponse(
            mime,
            null,
            200,
            "OK",
            RESPONSE_HEADERS,
            ByteArrayInputStream(bytes),
        )
    }

    /**
     * Installs ServiceWorkerClient hook for adblocking on X PWA Service Workers.
     * Because Android's ServiceWorkerController is process-wide and cannot guarantee whether
     * a request originates from an incognito tab, image requests are NOT written to the shared
     * Rust cache here.
     */
    fun installServiceWorkerHook() {
        if (swInstalled) return
        try {
            val controller = ServiceWorkerController.getInstance()
            controller.setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
                    val req = request ?: return null
                    val reqUrl = req.url?.toString() ?: return null
                    if (!UrlSecurity.isHttpOrHttps(reqUrl)) return null
                    if (req.isForMainFrame) return null

                    val referer = req.requestHeaders?.entries
                        ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                        ?.value
                    val pageHost = if (!referer.isNullOrEmpty()) {
                        try {
                            Uri.parse(referer).host?.lowercase().orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                    } else {
                        ""
                    }

                    if (RustBridge.shouldBlockUrlFast(reqUrl, pageHost)) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            ByteArrayInputStream(EMPTY_BYTES),
                        )
                    }

                    // Delegate image fetches to WebView inside ServiceWorker to prevent incognito leakage.
                    return null
                }
            })
            swInstalled = true
        } catch (_: Throwable) {
            // Some OEM WebViews may lack ServiceWorkerController support; fail gracefully
        }
    }
}
