package com.fc.zippicviewer.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import com.fc.zippicviewer.archive.ArchiveReader
import com.fc.zippicviewer.model.ImageEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

class ArchiveImageLoader(
    private val reader: ArchiveReader
) {
    private val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
    private val fullCacheSizeKb = (maxMemoryKb / 5).coerceIn(16 * 1024, 96 * 1024)
    private val waterfallCacheSizeKb = (maxMemoryKb / 7).coerceIn(12 * 1024, 48 * 1024)
    private val thumbCacheSizeKb = (maxMemoryKb / 12).coerceIn(8 * 1024, 32 * 1024)

    private val aspectRatios = ConcurrentHashMap<String, Float>()

    private val fullCache = object : LruCache<String, Bitmap>(fullCacheSizeKb) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private val waterfallCache = object : LruCache<String, Bitmap>(waterfallCacheSizeKb) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private val thumbCache = object : LruCache<String, Bitmap>(thumbCacheSizeKb) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private var preloadJob: Job? = null
    private val fullSemaphore = Semaphore(permits = 2)
    private val waterfallSemaphore = Semaphore(permits = 3)
    private val thumbSemaphore = Semaphore(permits = 3)

    fun getCachedFull(entryId: String): Bitmap? = fullCache.get(entryId)

    fun getCachedWaterfall(entryId: String): Bitmap? = waterfallCache.get(entryId)

    fun getCachedThumb(entryId: String): Bitmap? = thumbCache.get(entryId)

    fun getCachedAspectRatio(entryId: String): Float? = aspectRatios[entryId]

    // A page can be requested simultaneously by ViewPager, preload and the strip.
    private val entryLocks = Array(128) { Mutex() }

    suspend fun loadFull(entry: ImageEntry, maxWidth: Int, maxHeight: Int): Bitmap? =
        load(entry, maxWidth, maxHeight, fullCache, fullSemaphore, Bitmap.Config.ARGB_8888)

    suspend fun loadWaterfall(entry: ImageEntry, reqWidth: Int, reqHeight: Int): Bitmap? =
        load(entry, reqWidth, reqHeight, waterfallCache, waterfallSemaphore, Bitmap.Config.RGB_565)

    suspend fun loadThumbnail(entry: ImageEntry, reqWidth: Int, reqHeight: Int): Bitmap? =
        load(entry, reqWidth, reqHeight, thumbCache, thumbSemaphore, Bitmap.Config.RGB_565)

    private suspend fun load(
        entry: ImageEntry,
        width: Int,
        height: Int,
        cache: LruCache<String, Bitmap>,
        permits: Semaphore,
        config: Bitmap.Config
    ): Bitmap? {
        cache.get(entry.id)?.let { return it }
        return withContext(Dispatchers.IO) {
            val entryLock = entryLocks[entry.id.hashCode() and (entryLocks.size - 1)]
            withDecodeSlot(permits, entryLock) {
                cache.get(entry.id)?.let { return@withDecodeSlot it }
                currentCoroutineContext().ensureActive()
                val source = if (cache === thumbCache) {
                    fullCache.get(entry.id) ?: waterfallCache.get(entry.id)
                } else null
                val bitmap = if (source != null) {
                    clampMaxDimension(source, max(width, height), recycleSource = false)
                } else {
                    val bytes = runCatching { reader.readEntryBytes(entry) }.getOrNull()
                        ?: return@withDecodeSlot null
                    currentCoroutineContext().ensureActive()
                    decodeSampledBitmap(bytes, width, height, config) ?: return@withDecodeSlot null
                }
                currentCoroutineContext().ensureActive()
                recordAspectRatio(entry.id, bitmap)
                cache.put(entry.id, bitmap)
                bitmap.prepareToDraw()
                bitmap
            }
        }
    }

    private fun recordAspectRatio(entryId: String, bitmap: Bitmap) {
        if (bitmap.width > 0 && bitmap.height > 0) {
            aspectRatios[entryId] = bitmap.width.toFloat() / bitmap.height.toFloat()
        }
    }

    fun preloadAdjacent(
        scope: CoroutineScope,
        entries: List<ImageEntry>,
        currentIndex: Int,
        maxWidth: Int,
        maxHeight: Int
    ) {
        cancelPreload()
        val current = entries.getOrNull(currentIndex) ?: return
        preloadJob = scope.launch {
            loadFull(current, maxWidth, maxHeight)
            // Skip speculative work while the user is dragging the page slider.
            delay(60)
            for (offset in intArrayOf(1, -1, 2)) {
                val item = entries.getOrNull(currentIndex + offset) ?: continue
                loadFull(item, maxWidth, maxHeight)
            }
        }
    }

    fun cancelPreload() {
        preloadJob?.cancel()
        preloadJob = null
    }

    fun clear() {
        cancelPreload()
        fullCache.evictAll()
        waterfallCache.evictAll()
        thumbCache.evictAll()
        aspectRatios.clear()
    }

    private fun decodeSampledBitmap(
        bytes: ByteArray,
        reqWidth: Int,
        reqHeight: Int,
        preferredConfig: Bitmap.Config
    ): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val limit = max(reqWidth, reqHeight).coerceIn(1, 3840)
            val sampleSize = sampleForMaxDimension(bounds.outWidth, bounds.outHeight, limit)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = preferredConfig
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val rotated = applyExifOrientation(bytes, decoded)
            // Guard against ultra-wide/tall textures exceeding GPU max texture size (4096px)
            clampMaxDimension(rotated, limit)
        }.getOrNull()
    }

    private fun applyExifOrientation(bytes: ByteArray, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }

        val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (transformed !== bitmap) {
            bitmap.recycle()
        }
        return transformed
    }

    private fun clampMaxDimension(bitmap: Bitmap, maxDim: Int, recycleSource: Boolean = true): Bitmap {
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= maxDim || maxDim <= 0) return bitmap
        val ratio = maxDim.toFloat() / largest.toFloat()
        val newW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val newH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, newW, newH, true)
        if (recycleSource && scaled !== bitmap) {
            bitmap.recycle()
        }
        return scaled
    }
}

// A thumbnail waiting for its own pool must leave the shared lock free for a visible page.
internal suspend inline fun <T> withDecodeSlot(permits: Semaphore, entryLock: Mutex, decode: () -> T): T =
    permits.withPermit { entryLock.withLock { decode() } }

// Match the final long-edge clamp even for panoramas and very tall comic pages.
internal fun sampleForMaxDimension(width: Int, height: Int, limit: Int): Int =
    Integer.highestOneBit((max(width, height) / limit).coerceAtLeast(1))
