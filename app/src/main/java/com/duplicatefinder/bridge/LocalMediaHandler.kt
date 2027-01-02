package com.duplicatefinder.bridge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.util.LruCache
import android.util.Size
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import com.duplicatefinder.model.FileCategory
import com.duplicatefinder.storage.VolumeManager
import com.duplicatefinder.util.FileClassifier
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64

/**
 * Serves EXIF-correct, cached local thumbnails (/thumbs/<base64UrlPath>) and seekable in-app
 * previews (/preview/<base64UrlPath>) with RFC 7233 HTTP byte-range (206 Partial Content) support,
 * chunked open-ended reads, HEAD handling, and Chromium-friendly caching headers.
 */
class LocalMediaHandler(
    private val volumeManager: VolumeManager,
    private val mode: Mode,
    private val thumbCacheDir: File? = null
) : WebViewAssetLoader.PathHandler {

    enum class Mode { THUMB, PREVIEW }

    companion object {
        private const val THUMB_SIZE_PX = 192
        private const val THUMB_JPEG_QUALITY = 72
        private const val MEMORY_CACHE_BYTES = 12 * 1024 * 1024
        private const val MAX_DISK_CACHE_BYTES = 64L * 1024L * 1024L
        private const val MAX_OPEN_RANGE_CHUNK = 1024L * 1024L // 1 MB per open-ended 206 chunk
        private const val ALLOWED_ORIGIN = "https://appassets.androidplatform.net"

        private val memoryCache = object : LruCache<String, ByteArray>(MEMORY_CACHE_BYTES) {
            override fun sizeOf(key: String, value: ByteArray): Int = value.size
        }

        fun clearCaches(cacheDir: File?) {
            memoryCache.evictAll()
            if (cacheDir != null && cacheDir.exists()) {
                runCatching {
                    val files = cacheDir.listFiles()
                    if (files != null) {
                        for (f in files) {
                            f.delete()
                        }
                    }
                }
            }
        }
    }

    init {
        thumbCacheDir?.let { cacheDir ->
            if (!cacheDir.exists()) {
                runCatching { cacheDir.mkdirs() }
            }
        }
    }

    override fun handle(path: String): WebResourceResponse? {
        return when (mode) {
            Mode.THUMB -> {
                val file = resolveAuthorizedFile(path) ?: return forbiddenOrNotFound(path)
                serveThumbnail(file)
            }
            Mode.PREVIEW -> handlePreview(path, null, "GET")
        }
    }

    fun handlePreview(
        token: String,
        requestHeaders: Map<String, String>?,
        method: String = "GET"
    ): WebResourceResponse {
        val decodedPath = decodeToken(token) ?: return notFound()
        if (!volumeManager.isPathInsideKnownVolume(decodedPath)) {
            return forbidden()
        }
        val file = File(decodedPath)
        if (!file.exists() || !file.isFile || !file.canRead()) {
            return notFound()
        }
        return servePreview(file, requestHeaders, method)
    }

    private fun resolveAuthorizedFile(token: String): File? {
        val decodedPath = decodeToken(token) ?: return null
        if (!volumeManager.isPathInsideKnownVolume(decodedPath)) return null
        val file = File(decodedPath)
        if (!file.exists() || !file.isFile || !file.canRead()) return null
        return file
    }

    private fun forbiddenOrNotFound(token: String): WebResourceResponse {
        val decodedPath = decodeToken(token) ?: return notFound()
        return if (!volumeManager.isPathInsideKnownVolume(decodedPath)) forbidden() else notFound()
    }

    private fun decodeToken(token: String): String? {
        return runCatching {
            String(Base64.getUrlDecoder().decode(token), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun cacheKeyFor(file: File): String {
        val raw = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    private fun serveThumbnail(file: File): WebResourceResponse {
        val key = cacheKeyFor(file)
        val headers = mapOf(
            "Cache-Control" to "private, max-age=86400, immutable",
            "X-Content-Type-Options" to "nosniff"
        )

        // 1. Fast in-memory cache hit (< 1 ms)
        val memHit = memoryCache.get(key)
        if (memHit != null) {
            return WebResourceResponse("image/jpeg", null, 200, "OK", headers, ByteArrayInputStream(memHit))
        }

        // 2. Persistent disk cache hit
        val diskFile = thumbCacheDir?.let { File(it, "$key.jpg") }
        if (diskFile != null && diskFile.exists() && diskFile.length() > 0L) {
            val diskBytes = runCatching { diskFile.readBytes() }.getOrNull()
            if (diskBytes != null && diskBytes.isNotEmpty()) {
                memoryCache.put(key, diskBytes)
                return WebResourceResponse("image/jpeg", null, 200, "OK", headers, ByteArrayInputStream(diskBytes))
            }
        }

        // 3. Decode upright thumbnail once, compress, and cache
        val category = FileClassifier.categoryOf(file.name)
        val isBin = file.extension.equals("bin", ignoreCase = true)
        val bitmap: Bitmap? = try {
            when {
                category == FileCategory.PHOTOS || isBin -> decodePhotoThumbnail(file)
                category == FileCategory.VIDEOS -> decodeVideoThumbnail(file)
                else -> null
            }
        } catch (_: Exception) {
            null
        }

        if (bitmap == null) {
            return notFound()
        }

        val out = ByteArrayOutputStream(8192)
        bitmap.compress(Bitmap.CompressFormat.JPEG, THUMB_JPEG_QUALITY, out)
        bitmap.recycle()
        val jpegBytes = out.toByteArray()

        memoryCache.put(key, jpegBytes)
        if (diskFile != null) {
            runCatching {
                diskFile.writeBytes(jpegBytes)
                trimDiskCacheIfNeeded()
            }
        }

        return WebResourceResponse(
            "image/jpeg",
            null,
            200,
            "OK",
            headers,
            ByteArrayInputStream(jpegBytes)
        )
    }

    private fun decodePhotoThumbnail(file: File): Bitmap? {
        val target = Size(THUMB_SIZE_PX, THUMB_SIZE_PX)
        // Android 11+ ThumbnailUtils uses ImageDecoder internally: respects EXIF orientation,
        // supports HEIC/WebP/PNG/JPEG, and leverages embedded camera EXIF thumbnails.
        val nativeThumb = runCatching {
            ThumbnailUtils.createImageThumbnail(file, target, null)
        }.getOrNull()
        if (nativeThumb != null) {
            return scaleCenterCrop(nativeThumb, target)
        }
        return decodeSampledBitmapWithExif(file, THUMB_SIZE_PX, THUMB_SIZE_PX)
    }

    private fun decodeVideoThumbnail(file: File): Bitmap? {
        val target = Size(THUMB_SIZE_PX, THUMB_SIZE_PX)
        val retriever = MediaMetadataRetriever()
        val frame: Bitmap? = try {
            retriever.setDataSource(file.absolutePath)
            // Scaled decoding avoids pulling a full 4K frame into RAM and respects video rotation.
            retriever.getScaledFrameAtTime(
                1_000_000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_SIZE_PX,
                THUMB_SIZE_PX
            ) ?: retriever.getScaledFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_SIZE_PX,
                THUMB_SIZE_PX
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }

        if (frame != null) {
            return scaleCenterCrop(frame, target)
        }

        val fallback = runCatching {
            ThumbnailUtils.createVideoThumbnail(file, target, null)
        }.getOrNull()
        return fallback?.let { scaleCenterCrop(it, target) }
    }

    private fun trimDiskCacheIfNeeded() {
        val dir = thumbCacheDir ?: return
        val files = dir.listFiles() ?: return
        var totalBytes = 0L
        for (f in files) {
            totalBytes += f.length()
        }
        if (totalBytes <= MAX_DISK_CACHE_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (totalBytes <= MAX_DISK_CACHE_BYTES * 3 / 4) break
            val sz = f.length()
            if (f.delete()) {
                totalBytes -= sz
            }
        }
    }

    private fun servePreview(
        file: File,
        requestHeaders: Map<String, String>?,
        method: String
    ): WebResourceResponse {
        val mime = FileClassifier.mimeTypeOf(file.name)
        val totalLength = file.length()
        val isHead = method.equals("HEAD", ignoreCase = true)
        val etag = "\"${totalLength}-${file.lastModified()}\""

        val baseHeaders = mutableMapOf(
            "Accept-Ranges" to "bytes",
            "ETag" to etag,
            "Vary" to "Range",
            "Cache-Control" to "private, max-age=3600",
            "X-Content-Type-Options" to "nosniff",
            "Access-Control-Allow-Origin" to ALLOWED_ORIGIN
        )

        if (totalLength <= 0L) {
            baseHeaders["Content-Length"] = "0"
            return WebResourceResponse(
                mime,
                null,
                200,
                "OK",
                baseHeaders,
                ByteArrayInputStream(ByteArray(0))
            )
        }

        val rangeHeader = requestHeaders
            ?.entries
            ?.firstOrNull { it.key.equals("Range", ignoreCase = true) }
            ?.value
            ?.trim()

        if (!rangeHeader.isNullOrEmpty() && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            val spec = rangeHeader.substring(6).substringBefore(',').trim()
            val parsed = parseByteRange(spec, totalLength)
            if (parsed == null) {
                baseHeaders["Content-Range"] = "bytes */$totalLength"
                return WebResourceResponse(
                    mime,
                    null,
                    416,
                    "Range Not Satisfiable",
                    baseHeaders,
                    ByteArrayInputStream(ByteArray(0))
                )
            }
            val (start, end) = parsed
            val contentLength = (end - start) + 1L
            baseHeaders["Content-Range"] = "bytes $start-$end/$totalLength"
            baseHeaders["Content-Length"] = contentLength.toString()

            if (isHead) {
                return WebResourceResponse(
                    mime,
                    null,
                    206,
                    "Partial Content",
                    baseHeaders,
                    ByteArrayInputStream(ByteArray(0))
                )
            }

            return try {
                val raf = RandomAccessFile(file, "r")
                val stream = RangeFileInputStream(raf, start, contentLength)
                WebResourceResponse(
                    mime,
                    null,
                    206,
                    "Partial Content",
                    baseHeaders,
                    stream
                )
            } catch (_: Exception) {
                notFound()
            }
        }

        baseHeaders["Content-Length"] = totalLength.toString()
        if (isHead) {
            return WebResourceResponse(
                mime,
                null,
                200,
                "OK",
                baseHeaders,
                ByteArrayInputStream(ByteArray(0))
            )
        }

        return try {
            WebResourceResponse(
                mime,
                null,
                200,
                "OK",
                baseHeaders,
                FileInputStream(file)
            )
        } catch (_: Exception) {
            notFound()
        }
    }

    private fun parseByteRange(spec: String, totalLength: Long): Pair<Long, Long>? {
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()

        val start: Long
        val end: Long
        if (startPart.isEmpty()) {
            val suffixLength = endPart.toLongOrNull() ?: return null
            if (suffixLength <= 0L) return null
            start = (totalLength - suffixLength).coerceAtLeast(0L)
            end = totalLength - 1L
        } else {
            start = startPart.toLongOrNull() ?: return null
            if (start < 0L || start >= totalLength) return null
            end = if (endPart.isEmpty()) {
                // Cap open-ended chunks at 1 MB so Chromium buffers smoothly without stalling
                // WebView's IO threads and jumps immediately on seek / moov-atom fetches.
                (start + MAX_OPEN_RANGE_CHUNK - 1L).coerceAtMost(totalLength - 1L)
            } else {
                (endPart.toLongOrNull() ?: return null).coerceAtMost(totalLength - 1L)
            }
        }

        if (end < start) return null
        return start to end
    }

    private class RangeFileInputStream(
        private val raf: RandomAccessFile,
        startOffset: Long,
        length: Long
    ) : InputStream() {
        private var remaining: Long = length
        private var closed: Boolean = false

        init {
            raf.seek(startOffset)
        }

        override fun read(): Int {
            if (closed || remaining <= 0L) return -1
            val b = raf.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed || remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val count = raf.read(b, off, toRead)
            if (count > 0) remaining -= count.toLong()
            return count
        }

        override fun skip(n: Long): Long {
            if (closed || n <= 0L || remaining <= 0L) return 0L
            val toSkip = minOf(n, remaining)
            raf.seek(raf.filePointer + toSkip)
            remaining -= toSkip
            return toSkip
        }

        override fun available(): Int {
            if (closed) return 0
            return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        override fun close() {
            if (!closed) {
                closed = true
                runCatching { raf.close() }
            }
        }
    }

    private fun decodeSampledBitmapWithExif(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null

        var inSampleSize = 1
        while (options.outHeight / inSampleSize >= reqHeight * 2 &&
            options.outWidth / inSampleSize >= reqWidth * 2
        ) {
            inSampleSize *= 2
        }

        val loadOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, loadOpts) ?: return null
        val upright = applyExifOrientation(raw, file)
        return scaleCenterCrop(upright, Size(reqWidth, reqHeight))
    }

    private fun applyExifOrientation(bitmap: Bitmap, file: File): Bitmap {
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }

        return try {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun scaleCenterCrop(src: Bitmap, target: Size): Bitmap {
        if (src.width == target.width && src.height == target.height) {
            return src
        }
        val scale = maxOf(
            target.width.toFloat() / src.width.toFloat(),
            target.height.toFloat() / src.height.toFloat()
        )
        val newW = (src.width * scale).toInt().coerceAtLeast(1)
        val newH = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, newW, newH, true)
        if (scaled !== src) src.recycle()
        val x = ((scaled.width - target.width) / 2).coerceAtLeast(0)
        val y = ((scaled.height - target.height) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(
            scaled,
            x,
            y,
            minOf(target.width, scaled.width - x),
            minOf(target.height, scaled.height - y)
        )
        if (cropped !== scaled) scaled.recycle()
        return cropped
    }

    private fun notFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun forbidden(): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
}
