package com.shinsuke.sleipnir

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

enum class ViewerSite {
    NONE,
    X,
    PIXIV,
}

/**
 * Callback interface from injected Pixiv / X WebMessagePort into MainActivity / NativeImageViewerOverlay.
 */
interface ViewerBridgeCallbacks {
    fun onOpenViewer(
        pages: List<ViewerPage>,
        startIndex: Int,
        pageReferer: String?,
        artworkId: String?,
        site: ViewerSite,
    )
    fun onUpdateViewerPages(
        pages: List<ViewerPage>,
        artworkId: String?,
        selectedIndex: Int?,
    )
    fun onPrefetchUrls(urls: Array<String>)
    fun onEngageResult(message: String)
    fun onChromeVisibilityChanged(visible: Boolean)
}

/**
 * Parses and validates JSON messages arriving on a per-WebView main-frame `WebMessagePort`.
 */
object ViewerMessageHandler {
    private const val MAX_PAYLOAD_BYTES = 128 * 1024

    fun handleMessage(
        messageJson: String,
        isIncognito: Boolean,
        isActiveTab: Boolean,
        fallbackPageUrl: String?,
        callbacks: ViewerBridgeCallbacks,
    ) {
        if (isIncognito || !isActiveTab) return
        if (messageJson.isEmpty() || messageJson.length > MAX_PAYLOAD_BYTES) return
        try {
            val env = JSONObject(messageJson)
            when (env.optString("type")) {
                "openViewer" -> {
                    val pages = parseValidatedPages(env.optJSONArray("pages"))
                    if (pages.isEmpty()) return
                    val idx = env.optInt("index", 0).coerceIn(0, pages.size - 1)
                    val artworkId = env.optString("artworkId", "").takeIf { it.isNotBlank() && it.length <= 32 }
                    val ref = safeSiteReferer(fallbackPageUrl)
                    val site = resolveViewerSite(env.optString("site", ""), fallbackPageUrl)
                    callbacks.onOpenViewer(pages, idx, ref, artworkId, site)
                }
                "updatePages" -> {
                    val pages = parseValidatedPages(env.optJSONArray("pages"))
                    if (pages.isEmpty()) return
                    val artworkId = env.optString("artworkId", "").takeIf { it.isNotBlank() && it.length <= 32 }
                    val selectedIndex = if (env.has("index") && !env.isNull("index")) {
                        env.optInt("index", 0).coerceIn(0, pages.size - 1)
                    } else {
                        null
                    }
                    callbacks.onUpdateViewerPages(pages, artworkId, selectedIndex)
                }
                "prefetchUrls" -> {
                    val arr = env.optJSONArray("urls") ?: return
                    val limit = arr.length().coerceAtMost(24)
                    val list = ArrayList<String>(limit)
                    for (i in 0 until limit) {
                        val u = arr.optString(i, "")
                        if (ImageProxyClient.isSupportedImageHostFast(u)) {
                            list.add(u)
                        }
                    }
                    if (list.isNotEmpty()) {
                        callbacks.onPrefetchUrls(list.toTypedArray())
                    }
                }
                "engageResult" -> {
                    val msg = env.optString("message", "").trim()
                    if (msg.isNotEmpty() && msg.length <= 120) {
                        callbacks.onEngageResult(msg)
                    }
                }
                "chromeVisibility" -> {
                    if (resolveViewerSite("", fallbackPageUrl) == ViewerSite.X) {
                        val visible = env.optBoolean("visible", true)
                        callbacks.onChromeVisibilityChanged(visible)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun resolveViewerSite(siteHint: String, pageUrl: String?): ViewerSite {
        when (siteHint.lowercase()) {
            "x" -> return ViewerSite.X
            "pixiv" -> return ViewerSite.PIXIV
        }
        val host = UrlSecurity.extractHostSafe(pageUrl).trimEnd('.')
        return when {
            host == "pixiv.net" || host.endsWith(".pixiv.net") -> ViewerSite.PIXIV
            host == "x.com" || host.endsWith(".x.com") || host == "twitter.com" || host.endsWith(".twitter.com") -> ViewerSite.X
            else -> ViewerSite.NONE
        }
    }

    private fun safeSiteReferer(pageUrl: String?): String? {
        val host = UrlSecurity.extractHostSafe(pageUrl).trimEnd('.')
        return when {
            host == "pixiv.net" || host.endsWith(".pixiv.net") -> "https://www.pixiv.net/"
            host == "x.com" || host.endsWith(".x.com") -> "https://x.com/"
            host == "twitter.com" || host.endsWith(".twitter.com") -> "https://twitter.com/"
            else -> null
        }
    }

    private fun parseValidatedPages(arr: JSONArray?): List<ViewerPage> {
        if (arr == null) return emptyList()
        val limit = arr.length().coerceAtMost(200)
        val result = ArrayList<ViewerPage>(limit)
        for (i in 0 until limit) {
            val p = arr.optJSONObject(i) ?: continue
            val preview = p.optString("previewUrl", "")
            val high = p.optString("highResUrl", preview)
            val orig = p.optString("origUrl", high)
            if (!ImageProxyClient.isSupportedImageHostFast(preview)) continue
            val validHigh = if (ImageProxyClient.isSupportedImageHostFast(high)) high else preview
            val validOrig = if (ImageProxyClient.isSupportedImageHostFast(orig)) orig else validHigh
            result.add(ViewerPage(previewUrl = preview, highResUrl = validHigh, origUrl = validOrig))
        }
        return result
    }
}
