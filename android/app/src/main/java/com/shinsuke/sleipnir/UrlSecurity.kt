package com.shinsuke.sleipnir

import android.net.Uri

object UrlSecurity {
    fun hasControlChars(value: String): Boolean {
        for (i in value.indices) {
            val c = value[i]
            if (c < ' ' || c.code == 0x7F) return true
        }
        return false
    }

    fun sanitizeHeaderValue(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        if (trimmed.isEmpty() || hasControlChars(trimmed)) return null
        return trimmed
    }

    fun isSafeWebUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        if (hasControlChars(trimmed)) return false
        val lower = trimmed.lowercase()
        return lower == "about:blank" || lower.startsWith("http://") || lower.startsWith("https://")
    }

    fun isHttpOrHttps(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        if (hasControlChars(trimmed)) return false
        val lower = trimmed.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    fun extractHostSafe(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return try {
            Uri.parse(url).host?.lowercase().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Applies strict-origin-when-cross-origin semantics and prevents HTTPS->HTTP downgrade or
     * userinfo/fragment/query leakage when sending Referer headers.
     */
    fun sanitizeReferer(referer: String?, targetUrl: String, incognito: Boolean): String? {
        val rawRef = sanitizeHeaderValue(referer) ?: return null
        if (!isHttpOrHttps(rawRef) || !isHttpOrHttps(targetUrl)) return null
        return try {
            val refUri = Uri.parse(rawRef)
            val targetUri = Uri.parse(targetUrl)
            val refScheme = refUri.scheme?.lowercase() ?: return null
            val targetScheme = targetUri.scheme?.lowercase() ?: return null
            if (refScheme != "http" && refScheme != "https") return null
            if (refScheme == "https" && targetScheme == "http") return null
            val refHost = refUri.host?.lowercase() ?: return null
            val targetHost = targetUri.host?.lowercase() ?: return null
            val refPort = effectivePort(refScheme, refUri.port)
            val targetPort = effectivePort(targetScheme, targetUri.port)
            val sameOrigin = refScheme == targetScheme && refHost == targetHost && refPort == targetPort
            val portPart = if ((refScheme == "http" && refPort != 80) || (refScheme == "https" && refPort != 443)) {
                ":$refPort"
            } else {
                ""
            }
            val hostFormatted = if (refHost.contains(':')) "[$refHost]" else refHost
            val originOnly = "$refScheme://$hostFormatted$portPart/"
            if (!sameOrigin || incognito) {
                originOnly
            } else {
                val path = refUri.encodedPath.orEmpty().ifEmpty { "/" }
                val query = refUri.encodedQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
                "$refScheme://$hostFormatted$portPart$path$query"
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun effectivePort(scheme: String, port: Int): Int {
        if (port != -1) return port
        return if (scheme == "https") 443 else 80
    }
}
