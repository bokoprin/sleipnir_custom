package com.shinsuke.sleipnir

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

data class ViewerPage(
    val previewUrl: String,
    val highResUrl: String,
    val origUrl: String,
)

/**
 * Immutable snapshot of a decoded viewport tile so `onDraw` reads bitmap, rect, and dims atomically.
 */
data class TileFrame(
    val bitmap: Bitmap,
    val srcRect: Rect,
    val originalWidth: Int,
    val originalHeight: Int,
    val url: String,
)

/**
 * Zero-dependency 3-slot ring-buffer decoder for NativeImageViewerOverlay.
 * - Stage 1: Instant preview decode (ImageDecoder + ALLOCATOR_HARDWARE on API 28+).
 * - Stage 2: High-res / original decode seamlessly replacing preview without resetting matrix.
 * - Stage 3: Viewport-only BitmapRegionDecoder tile decoding serialized on a dedicated worker thread.
 */
class TileBitmapDecoder(
    private val screenW: Int,
    private val screenH: Int,
    private val onSlotUpdated: (index: Int) -> Unit,
    private val onTileUpdated: (index: Int) -> Unit,
) {
    class SlotEntry(
        val index: Int,
        var page: ViewerPage,
        @Volatile var previewBitmap: Bitmap? = null,
        @Volatile var highResBitmap: Bitmap? = null,
        @Volatile var fallbackBitmap: Bitmap? = null,
        @Volatile var tileFrame: TileFrame? = null,
        var regionDecoder: BitmapRegionDecoder? = null,
        var regionDecoderUrl: String? = null,
    ) {
        fun bestBitmap(): Bitmap? = highResBitmap ?: previewBitmap ?: fallbackBitmap

        fun clearBitmapsOnly() {
            previewBitmap = null
            highResBitmap = null
            fallbackBitmap = null
            tileFrame = null
        }
    }

    private val lock = Any()
    private val slots = HashMap<Int, SlotEntry>(4)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(1L)
    private val tileGeneration = AtomicLong(1L)

    // Display decode workers
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "sleipnir-decode").apply { isDaemon = true }
    }

    // Single-threaded serialized executor owning ALL BitmapRegionDecoder create/decode/recycle calls
    private val regionExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sleipnir-region").apply { isDaemon = true }
    }

    @Volatile
    private var pages: List<ViewerPage> = emptyList()

    @Volatile
    private var preferOriginal: Boolean = false

    @Volatile
    private var destroyed: Boolean = false

    fun setPages(newPages: List<ViewerPage>, currentIndex: Int, preferOrig: Boolean) {
        val toRecycle = ArrayList<BitmapRegionDecoder>()
        synchronized(lock) {
            generation.incrementAndGet()
            tileGeneration.incrementAndGet()
            pages = newPages
            preferOriginal = preferOrig

            var carriedFallback: Bitmap? = null
            val iter = slots.entries.iterator()
            while (iter.hasNext()) {
                val (idx, entry) = iter.next()
                val newPage = newPages.getOrNull(idx)
                if (newPage == null || entry.page.previewUrl != newPage.previewUrl) {
                    if (idx == currentIndex && newPage != null) {
                        val prevBmp = entry.bestBitmap()
                        if (prevBmp != null && !prevBmp.isRecycled) {
                            carriedFallback = prevBmp
                        }
                    }
                    detachRegionDecoderLocked(entry)?.let { toRecycle.add(it) }
                    entry.clearBitmapsOnly()
                    iter.remove()
                } else {
                    val urlChanged = entry.page.highResUrl != newPage.highResUrl || entry.page.origUrl != newPage.origUrl
                    entry.page = newPage
                    if (urlChanged) {
                        entry.highResBitmap = null
                        entry.tileFrame = null
                        detachRegionDecoderLocked(entry)?.let { toRecycle.add(it) }
                    }
                }
            }

            if (carriedFallback != null && currentIndex in newPages.indices && !slots.containsKey(currentIndex)) {
                slots[currentIndex] = SlotEntry(
                    index = currentIndex,
                    page = newPages[currentIndex],
                    fallbackBitmap = carriedFallback,
                )
            }
        }
        recycleDecodersAsync(toRecycle)
        focusIndex(currentIndex)
    }

    fun setPreferOriginal(preferOrig: Boolean, currentIndex: Int) {
        if (preferOriginal == preferOrig) return
        val toRecycle = ArrayList<BitmapRegionDecoder>()
        synchronized(lock) {
            preferOriginal = preferOrig
            for (entry in slots.values) {
                entry.highResBitmap = null
                entry.tileFrame = null
                detachRegionDecoderLocked(entry)?.let { toRecycle.add(it) }
            }
        }
        recycleDecodersAsync(toRecycle)
        focusIndex(currentIndex)
    }

    fun getSlot(index: Int): SlotEntry? = synchronized(lock) { slots[index] }

    /**
     * Strict 3-slot ring buffer: keeps only [index - 1, index, index + 1].
     * Neighbors retain preview bitmaps only; high-res & region decoders are kept for current index only.
     */
    fun focusIndex(index: Int) {
        val currentPages: List<ViewerPage>
        val safeIdx: Int
        val gen: Long
        val toRecycle = ArrayList<BitmapRegionDecoder>()
        synchronized(lock) {
            if (destroyed || pages.isEmpty()) return
            currentPages = pages
            safeIdx = index.coerceIn(0, currentPages.lastIndex)
            gen = generation.incrementAndGet()
            tileGeneration.incrementAndGet()

            val keepRange = (safeIdx - 1)..(safeIdx + 1)
            val iter = slots.entries.iterator()
            while (iter.hasNext()) {
                val (k, v) = iter.next()
                if (k !in keepRange) {
                    detachRegionDecoderLocked(v)?.let { toRecycle.add(it) }
                    v.clearBitmapsOnly()
                    iter.remove()
                } else if (k != safeIdx) {
                    v.highResBitmap = null
                    v.tileFrame = null
                    detachRegionDecoderLocked(v)?.let { toRecycle.add(it) }
                }
            }
        }
        recycleDecodersAsync(toRecycle)

        // Prefetch raw bytes into Rust L1/L2 cache for upcoming pages
        val prefetchList = ArrayList<String>(4)
        for (i in (safeIdx + 1)..(safeIdx + 3)) {
            val p = currentPages.getOrNull(i) ?: continue
            prefetchList.add(p.previewUrl)
            val target = if (preferOriginal) p.origUrl else p.highResUrl
            if (target != p.previewUrl) {
                prefetchList.add(target)
            }
        }
        if (prefetchList.isNotEmpty()) {
            val rustGen = RustBridge.advancePrefetchGen()
            RustBridge.prefetchImagesAsync(prefetchList.toTypedArray(), rustGen, highPriority = false)
        }

        // Decode current page immediately (preview -> highRes), then neighbors (preview only)
        scheduleSlotDecode(safeIdx, gen, highPriority = true)
        if (safeIdx + 1 in currentPages.indices) {
            scheduleSlotDecode(safeIdx + 1, gen, highPriority = false)
        }
        if (safeIdx - 1 in currentPages.indices) {
            scheduleSlotDecode(safeIdx - 1, gen, highPriority = false)
        }
    }

    private fun scheduleSlotDecode(index: Int, gen: Long, highPriority: Boolean) {
        val (page, slot, needPreview, needHighRes, targetHighUrl) = synchronized(lock) {
            val p = pages.getOrNull(index) ?: return
            val s = slots.getOrPut(index) { SlotEntry(index, p) }.also { it.page = p }
            val highUrl = if (preferOriginal) p.origUrl else p.highResUrl
            SlotSchedule(p, s, s.previewBitmap == null, highPriority && s.highResBitmap == null && highUrl != p.previewUrl, highUrl)
        }

        if (needPreview) {
            executor.execute {
                if (destroyed || generation.get() != gen) return@execute
                val bmp = decodeForDisplay(page.previewUrl, screenW, screenH, hardware = true)
                if (bmp != null) {
                    val updated = synchronized(lock) {
                        if (destroyed || generation.get() != gen) return@synchronized false
                        val cur = slots[index] ?: return@synchronized false
                        if (cur !== slot || cur.page != page) return@synchronized false
                        cur.previewBitmap = bmp
                        cur.fallbackBitmap = null
                        true
                    }
                    if (updated) {
                        mainHandler.post { if (!destroyed) onSlotUpdated(index) }
                    }
                }
                if (highPriority && !destroyed && generation.get() == gen && targetHighUrl != page.previewUrl) {
                    decodeHighRes(index, slot, page, targetHighUrl, gen)
                }
            }
        } else if (needHighRes) {
            executor.execute {
                if (destroyed || generation.get() != gen) return@execute
                decodeHighRes(index, slot, page, targetHighUrl, gen)
            }
        }
    }

    private data class SlotSchedule(
        val page: ViewerPage,
        val slot: SlotEntry,
        val needPreview: Boolean,
        val needHighRes: Boolean,
        val targetHighUrl: String,
    )

    private fun decodeHighRes(index: Int, expectedSlot: SlotEntry, expectedPage: ViewerPage, url: String, gen: Long) {
        val maxDimW = if (preferOriginal) (screenW * 2).coerceAtLeast(2048) else (screenW * 3 / 2).coerceAtLeast(1600)
        val maxDimH = if (preferOriginal) (screenH * 2).coerceAtLeast(2048) else (screenH * 3 / 2).coerceAtLeast(1600)
        val decoded = decodeForDisplayWithDims(url, maxDimW, maxDimH, hardware = true) ?: return
        val updated = synchronized(lock) {
            if (destroyed || generation.get() != gen) return@synchronized false
            val cur = slots[index] ?: return@synchronized false
            if (cur !== expectedSlot || cur.page != expectedPage) return@synchronized false
            cur.highResBitmap = decoded.first
            cur.fallbackBitmap = null
            true
        }
        if (updated) {
            mainHandler.post { if (!destroyed) onSlotUpdated(index) }
        }
    }

    /**
     * Decodes only the visible viewport region in full resolution when zoom > 2.0x.
     * All BitmapRegionDecoder operations run serially on `regionExecutor` so recycle/decode never race.
     */
    fun requestViewportTile(index: Int, visibleLeft: Float, visibleTop: Float, visibleRight: Float, visibleBottom: Float) {
        val expectedSlot: SlotEntry
        val expectedPage: ViewerPage
        val targetUrl: String
        val gen: Long
        val tGen: Long
        synchronized(lock) {
            if (destroyed) return
            expectedPage = pages.getOrNull(index) ?: return
            expectedSlot = slots[index] ?: return
            targetUrl = if (preferOriginal) expectedPage.origUrl else expectedPage.highResUrl
            gen = generation.get()
            tGen = tileGeneration.incrementAndGet()
        }

        regionExecutor.execute {
            if (destroyed || generation.get() != gen || tileGeneration.get() != tGen) return@execute
            val rd = ensureRegionDecoderSerial(expectedSlot, expectedPage, targetUrl, gen) ?: return@execute
            val imgW: Int
            val imgH: Int
            try {
                if (rd.isRecycled) return@execute
                imgW = rd.width
                imgH = rd.height
            } catch (_: Throwable) {
                return@execute
            }
            if (imgW <= 0 || imgH <= 0) return@execute
            if (imgW <= screenW && imgH <= screenH) return@execute

            val src = Rect(
                (visibleLeft.coerceIn(0f, 1f) * imgW).toInt(),
                (visibleTop.coerceIn(0f, 1f) * imgH).toInt(),
                (visibleRight.coerceIn(0f, 1f) * imgW).toInt().coerceAtLeast(1),
                (visibleBottom.coerceIn(0f, 1f) * imgH).toInt().coerceAtLeast(1),
            )
            if (src.width() < 16 || src.height() < 16) return@execute

            val maxTileW = screenW.coerceAtLeast(720)
            val maxTileH = screenH.coerceAtLeast(720)
            val sample = computeSampleSize(src.width(), src.height(), maxTileW, maxTileH)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val tile = try {
                if (rd.isRecycled) null else rd.decodeRegion(src, opts)
            } catch (_: Throwable) {
                null
            } ?: return@execute

            val frame = TileFrame(
                bitmap = tile,
                srcRect = src,
                originalWidth = imgW,
                originalHeight = imgH,
                url = targetUrl,
            )
            val updated = synchronized(lock) {
                if (destroyed || generation.get() != gen || tileGeneration.get() != tGen) return@synchronized false
                val cur = slots[index] ?: return@synchronized false
                if (cur !== expectedSlot || cur.page != expectedPage) return@synchronized false
                cur.tileFrame = frame
                true
            }
            if (updated) {
                mainHandler.post { if (!destroyed) onTileUpdated(index) }
            }
        }
    }

    fun clearTiles(index: Int) {
        synchronized(lock) {
            tileGeneration.incrementAndGet()
            slots[index]?.tileFrame = null
        }
    }

    private fun detachRegionDecoderLocked(slot: SlotEntry): BitmapRegionDecoder? {
        val old = slot.regionDecoder
        slot.regionDecoder = null
        slot.regionDecoderUrl = null
        return old
    }

    private fun recycleDecodersAsync(decoders: List<BitmapRegionDecoder>) {
        if (decoders.isEmpty()) return
        try {
            regionExecutor.execute {
                for (d in decoders) {
                    try {
                        if (!d.isRecycled) d.recycle()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    // Must be called ONLY on `regionExecutor`
    private fun ensureRegionDecoderSerial(
        slot: SlotEntry,
        expectedPage: ViewerPage,
        url: String,
        gen: Long,
    ): BitmapRegionDecoder? {
        val existing: BitmapRegionDecoder?
        val existingUrl: String?
        synchronized(lock) {
            existing = slot.regionDecoder
            existingUrl = slot.regionDecoderUrl
        }
        if (existing != null && existingUrl == url) {
            try {
                if (!existing.isRecycled) return existing
            } catch (_: Throwable) {
            }
        }

        val diskPath = RustBridge.getCachedImagePath(url)
        val decoder = try {
            if (diskPath != null && File(diskPath).isFile) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(diskPath)
                } else {
                    @Suppress("DEPRECATION")
                    BitmapRegionDecoder.newInstance(diskPath, false)
                }
            } else {
                val bytes = RustBridge.fetchImageBytes(url) ?: return null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
                } else {
                    @Suppress("DEPRECATION")
                    BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
                }
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        val oldToRecycle: BitmapRegionDecoder?
        val attached = synchronized(lock) {
            if (destroyed || generation.get() != gen || slots[slot.index] !== slot || slot.page != expectedPage) {
                oldToRecycle = decoder
                false
            } else {
                oldToRecycle = slot.regionDecoder
                slot.regionDecoder = decoder
                slot.regionDecoderUrl = url
                true
            }
        }
        if (oldToRecycle != null && oldToRecycle !== decoder) {
            try {
                if (!oldToRecycle.isRecycled) oldToRecycle.recycle()
            } catch (_: Throwable) {
            }
        } else if (!attached) {
            try {
                if (!decoder.isRecycled) decoder.recycle()
            } catch (_: Throwable) {
            }
            return null
        }
        return decoder
    }

    private fun decodeForDisplay(url: String, maxW: Int, maxH: Int, hardware: Boolean): Bitmap? =
        decodeForDisplayWithDims(url, maxW, maxH, hardware)?.first

    private fun decodeForDisplayWithDims(
        url: String,
        maxW: Int,
        maxH: Int,
        hardware: Boolean,
    ): Triple<Bitmap, Int, Int>? {
        val targetW = maxW.coerceAtLeast(256)
        val targetH = maxH.coerceAtLeast(256)

        val diskPath = RustBridge.getCachedImagePath(url)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val src = if (diskPath != null && File(diskPath).isFile) {
                    ImageDecoder.createSource(File(diskPath))
                } else {
                    val bytes = RustBridge.fetchImageBytes(url) ?: return null
                    ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                }
                var rawW = 0
                var rawH = 0
                val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    rawW = info.size.width
                    rawH = info.size.height
                    decoder.allocator = if (hardware) {
                        ImageDecoder.ALLOCATOR_HARDWARE
                    } else {
                        ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    if (rawW > targetW || rawH > targetH) {
                        val scale = minOf(targetW.toFloat() / rawW, targetH.toFloat() / rawH)
                        val outW = (rawW * scale).toInt().coerceAtLeast(1)
                        val outH = (rawH * scale).toInt().coerceAtLeast(1)
                        decoder.setTargetSize(outW, outH)
                    }
                }
                return Triple(bmp, rawW, rawH)
            } catch (_: Throwable) {
            }
        }

        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val bytes = if (diskPath != null && File(diskPath).isFile) {
                BitmapFactory.decodeFile(diskPath, bounds)
                null
            } else {
                val b = RustBridge.fetchImageBytes(url) ?: return null
                BitmapFactory.decodeByteArray(b, 0, b.size, bounds)
                b
            }
            val rawW = bounds.outWidth
            val rawH = bounds.outHeight
            if (rawW <= 0 || rawH <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeSampleSize(rawW, rawH, targetW, targetH)
            }
            val bmp = if (bytes == null && diskPath != null) {
                BitmapFactory.decodeFile(diskPath, opts)
            } else if (bytes != null) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } else {
                null
            } ?: return null
            Triple(bmp, rawW, rawH)
        } catch (_: Throwable) {
            null
        }
    }

    private fun computeSampleSize(rawW: Int, rawH: Int, reqW: Int, reqH: Int): Int {
        var sample = 1
        while (rawW / sample > reqW * 2 || rawH / sample > reqH * 2) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    fun clearAll() {
        val toRecycle = ArrayList<BitmapRegionDecoder>()
        synchronized(lock) {
            generation.incrementAndGet()
            tileGeneration.incrementAndGet()
            for (entry in slots.values) {
                detachRegionDecoderLocked(entry)?.let { toRecycle.add(it) }
                entry.clearBitmapsOnly()
            }
            slots.clear()
        }
        recycleDecodersAsync(toRecycle)
    }

    fun destroy() {
        val toRecycle = ArrayList<BitmapRegionDecoder>()
        synchronized(lock) {
            destroyed = true
            generation.incrementAndGet()
            tileGeneration.incrementAndGet()
            for (entry in slots.values) {
                detachRegionDecoderLocked(entry)?.let { toRecycle.add(it) }
                entry.clearBitmapsOnly()
            }
            slots.clear()
        }
        try {
            regionExecutor.execute {
                for (d in toRecycle) {
                    try {
                        if (!d.isRecycled) d.recycle()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        regionExecutor.shutdown()
    }
}
