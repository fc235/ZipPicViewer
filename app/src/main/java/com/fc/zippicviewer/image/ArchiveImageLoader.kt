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
import kotlinx.coroutines.launch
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

    private val fullSemaphore = Semaphore(permits = 2)
    private val waterfallSemaphore = Semaphore(permits = 3)
    private val thumbSemaphore = Semaphore(permits = 3)

    fun getCachedFull(entryId: String): Bitmap? = fullCache.get(entryId)

    fun getCachedWaterfall(entryId: String): Bitmap? = waterfallCache.get(entryId)

    fun getCachedThumb(entryId: String): Bitmap? = thumbCache.get(entryId)

    fun getCachedAspectRatio(entryId: String): Float? = aspectRatios[entryId]

    suspend fun loadFull(entry: ImageEntry, maxWidth: Int, maxHeight: Int): Bitmap? {
        fullCache.get(entry.id)?.let { return it }
        return withContext(Dispatchers.IO) {
            fullCache.get(entry.id)?.let { return@withContext it }
            fullSemaphore.withPermit {
                fullCache.get(entry.id)?.let { return@withPermit it }
                val bytes = runCatching { reader.readEntryBytes(entry) }.getOrNull() ?: return@withPermit null
                val bitmap = decodeSampledBitmap(bytes, maxWidth, maxHeight, preferredConfig = Bitmap.Config.ARGB_8888)
                if (bitmap != null) {
                    recordAspectRatio(entry.id, bitmap)
                    fullCache.put(entry.id, bitmap)
                }
                bitmap
            }
        }
    }

    suspend fun loadWaterfall(entry: ImageEntry, reqWidth: Int, reqHeight: Int): Bitmap? {
        waterfallCache.get(entry.id)?.let { return it }
        return withContext(Dispatchers.IO) {
            waterfallCache.get(entry.id)?.let { return@withContext it }
            waterfallSemaphore.withPermit {
                waterfallCache.get(entry.id)?.let { return@withPermit it }
                val bytes = runCatching { reader.readEntryBytes(entry) }.getOrNull() ?: return@withPermit null
                val bitmap = decodeSampledBitmap(bytes, reqWidth, reqHeight, preferredConfig = Bitmap.Config.RGB_565)
                if (bitmap != null) {
                    recordAspectRatio(entry.id, bitmap)
                    waterfallCache.put(entry.id, bitmap)
                }
                bitmap
            }
        }
    }

    suspend fun loadThumbnail(entry: ImageEntry, reqWidth: Int, reqHeight: Int): Bitmap? {
        thumbCache.get(entry.id)?.let { return it }
        return withContext(Dispatchers.IO) {
            thumbCache.get(entry.id)?.let { return@withContext it }
            thumbSemaphore.withPermit {
                thumbCache.get(entry.id)?.let { return@withPermit it }
                val bytes = runCatching { reader.readEntryBytes(entry) }.getOrNull() ?: return@withPermit null
                val bitmap = decodeSampledBitmap(bytes, reqWidth, reqHeight, preferredConfig = Bitmap.Config.RGB_565)
                if (bitmap != null) {
                    recordAspectRatio(entry.id, bitmap)
                    thumbCache.put(entry.id, bitmap)
                }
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
        val targets = listOf(currentIndex + 1, currentIndex - 1, currentIndex + 2)
            .filter { it in entries.indices }
        for (idx in targets) {
            val item = entries[idx]
            if (fullCache.get(item.id) == null) {
                scope.launch(Dispatchers.IO) {
                    loadFull(item, maxWidth, maxHeight)
                }
            }
        }
    }

    fun clear() {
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

            val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = preferredConfig
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val rotated = applyExifOrientation(bytes, decoded)
            // Guard against ultra-wide/tall textures exceeding GPU max texture size (4096px)
            clampMaxDimension(rotated, max(reqWidth, reqHeight).coerceAtMost(3840))
        }.getOrNull()
    }

    private fun calculateInSampleSize(rawW: Int, rawH: Int, reqW: Int, reqH: Int): Int {
        var inSampleSize = 1
        if (rawH > reqH || rawW > reqW) {
            val halfH = rawH / 2
            val halfW = rawW / 2
            while ((halfH / inSampleSize) >= reqH && (halfW / inSampleSize) >= reqW) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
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

    private fun clampMaxDimension(bitmap: Bitmap, maxDim: Int): Bitmap {
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= maxDim || maxDim <= 0) return bitmap
        val ratio = maxDim.toFloat() / largest.toFloat()
        val newW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val newH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, newW, newH, true)
        if (scaled !== bitmap) {
            bitmap.recycle()
        }
        return scaled
    }
}
