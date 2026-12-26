package com.shinsuke.sleipnir

import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebSettings
import android.widget.Toast

/**
 * Shared download helper for WebView downloads, image long-press, and NativeImageViewerOverlay.
 */
object WebDownloadHelper {
    private val FILE_SANITIZE_REGEX = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]")
    private val KNOWN_IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "avif", "bmp", "svg")
    private const val IMAGE_ACCEPT_HEADER =
        "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"

    @Volatile
    private var cachedDefaultUa: String? = null

    fun extractImageExtension(url: String): String? {
        return try {
            val uri = Uri.parse(url)
            val path = uri.path
            if (!path.isNullOrEmpty()) {
                val dot = path.lastIndexOf('.')
                if (dot >= 0 && dot < path.length - 1) {
                    val ext = path.substring(dot + 1).lowercase()
                    if (ext in KNOWN_IMAGE_EXTS) return ext
                }
            }
            for (param in arrayOf("format", "ext", "fm")) {
                val q = uri.getQueryParameter(param)?.lowercase() ?: continue
                if (q in KNOWN_IMAGE_EXTS) return q
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun sanitizeDownloadFilename(
        url: String,
        contentDisposition: String?,
        mimetype: String?,
    ): Pair<String, String?> {
        val urlExt = extractImageExtension(url)
        val effectiveMime = when {
            !mimetype.isNullOrBlank() && !mimetype.endsWith("/*") -> mimetype
            urlExt != null -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(urlExt) ?: mimetype
            else -> mimetype
        }
        var filename = URLUtil.guessFileName(url, contentDisposition, effectiveMime)
            .replace(FILE_SANITIZE_REGEX, "_")
            .replace("..", "_")
            .trim()
            .trim('.')
        if (filename.endsWith(".bin", ignoreCase = true) && urlExt != null) {
            filename = filename.substring(0, filename.length - 4) + ".$urlExt"
        }
        if (filename.isEmpty()) {
            filename = if (urlExt != null) "download.$urlExt" else "download.bin"
        }
        if (filename.length > 120) {
            val dot = filename.lastIndexOf('.')
            val ext = if (dot > 0 && filename.length - dot <= 8) filename.substring(dot) else ""
            var baseLen = (120 - ext.length).coerceAtLeast(16)
            if (baseLen < filename.length && Character.isHighSurrogate(filename[baseLen - 1])) {
                baseLen -= 1
            }
            filename = filename.substring(0, baseLen) + ext
        }
        val concreteMime = effectiveMime?.takeIf { it.isNotBlank() && !it.endsWith("/*") }
        return filename to concreteMime
    }

    fun enqueueDownload(
        context: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        incognito: Boolean,
        referer: String?,
        onRequestStoragePermission: ((Boolean) -> Unit) -> Unit,
    ) {
        if (!UrlSecurity.isHttpOrHttps(url)) {
            Toast.makeText(context, "このURL形式はダウンロードできません", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            onRequestStoragePermission { granted ->
                if (granted) {
                    enqueueDownload(
                        context,
                        url,
                        userAgent,
                        contentDisposition,
                        mimetype,
                        incognito,
                        referer,
                        onRequestStoragePermission,
                    )
                } else {
                    Toast.makeText(context, "ストレージ権限がないためダウンロードできません", Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        try {
            val uri = Uri.parse(url)
            val (filename, concreteMime) = sanitizeDownloadFilename(url, contentDisposition, mimetype)
            val req = DownloadManager.Request(uri).apply {
                setTitle(filename)
                setDescription("ダウンロード中...")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                if (!concreteMime.isNullOrBlank()) {
                    setMimeType(concreteMime)
                }
                val rawUa = userAgent?.takeIf { it.isNotBlank() }
                    ?: cachedDefaultUa
                    ?: WebSettings.getDefaultUserAgent(context).also { cachedDefaultUa = it }
                UrlSecurity.sanitizeHeaderValue(rawUa)?.let { ua ->
                    addRequestHeader("User-Agent", ua)
                }
                UrlSecurity.sanitizeReferer(referer, url, incognito)?.let { ref ->
                    addRequestHeader("Referer", ref)
                }
                if (mimetype?.startsWith("image/", ignoreCase = true) == true ||
                    concreteMime?.startsWith("image/", ignoreCase = true) == true
                ) {
                    addRequestHeader("Accept", IMAGE_ACCEPT_HEADER)
                }
                if (!incognito) {
                    UrlSecurity.sanitizeHeaderValue(CookieManager.getInstance().getCookie(url))?.let { cookie ->
                        addRequestHeader("Cookie", cookie)
                    }
                }
            }
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            val note = if (incognito) "（端末のDownloadsフォルダに保存されます）" else ""
            Toast.makeText(context, "ダウンロード開始: $filename$note", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(context, "ダウンロード失敗: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
}
