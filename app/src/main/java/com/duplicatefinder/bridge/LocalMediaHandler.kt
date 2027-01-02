package com.duplicatefinder.bridge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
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
import java.util.Base64

/**
 * Serves strictly local thumbnails (/thumbs/<base64UrlPath>) and seekable in-app previews
 * (/preview/<base64UrlPath>) with HTTP byte-range (206 Partial Content) support so video and
 * audio scrubbing works accurately without enabling file:// access or external network requests.
 */
class LocalMediaHandler(
    private val volumeManager: VolumeManager,
    private val mode: Mode
) : WebViewAssetLoader.PathHandler {

    enum class Mode { THUMB, PREVIEW }

    override fun handle(path: String): WebResourceResponse? {
        return when (mode) {
            Mode.THUMB -> {
                val file = resolveAuthorizedFile(path) ?: return forbiddenOrNotFound(path)
                serveThumbnail(file)
            }
            Mode.PREVIEW -> handlePreview(path, null)
        }
    }

    fun handlePreview(token: String, requestHeaders: Map<String, String>?): WebResourceResponse {
        val decodedPath = decodeToken(token) ?: return notFound()
        if (!volumeManager.isPathInsideKnownVolume(decodedPath)) {
            return forbidden()
        }
        val file = File(decodedPath)
        if (!file.exists() || !file.isFile || !file.canRead()) {
            return notFound()
        }
        return servePreview(file, requestHeaders)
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

    private fun serveThumbnail(file: File): WebResourceResponse? {
        val category = FileClassifier.categoryOf(file.name)
        val isBin = file.extension.equals("bin", ignoreCase = true)
        val bitmap: Bitmap? = try {
            when {
                category == FileCategory.PHOTOS || isBin -> decodeSampledBitmap(file, 240, 240)
                category == FileCategory.VIDEOS -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?.let { scaleCenterCrop(it, Size(240, 240)) }
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }

        if (bitmap == null) {
            return notFound()
        }

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 76, out)
        bitmap.recycle()
        return WebResourceResponse(
            "image/jpeg",
            null,
            200,
            "OK",
            mapOf("Cache-Control" to "private, max-age=300"),
            ByteArrayInputStream(out.toByteArray())
        )
    }

    private fun servePreview(file: File, requestHeaders: Map<String, String>?): WebResourceResponse {
        val mime = FileClassifier.mimeTypeOf(file.name)
        val totalLength = file.length()
        if (totalLength <= 0L) {
            return WebResourceResponse(
                mime,
                null,
                200,
                "OK",
                mapOf(
                    "Accept-Ranges" to "bytes",
                    "Content-Length" to "0",
                    "Cache-Control" to "no-store"
                ),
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
                return WebResourceResponse(
                    mime,
                    null,
                    416,
                    "Range Not Satisfiable",
                    mapOf(
                        "Accept-Ranges" to "bytes",
                        "Content-Range" to "bytes */$totalLength",
                        "Cache-Control" to "no-store"
                    ),
                    ByteArrayInputStream(ByteArray(0))
                )
            }
            val (start, end) = parsed
            val contentLength = (end - start) + 1L
            return try {
                val raf = RandomAccessFile(file, "r")
                val stream = RangeFileInputStream(raf, start, contentLength)
                WebResourceResponse(
                    mime,
                    null,
                    206,
                    "Partial Content",
                    mapOf(
                        "Accept-Ranges" to "bytes",
                        "Content-Range" to "bytes $start-$end/$totalLength",
                        "Content-Length" to contentLength.toString(),
                        "Cache-Control" to "no-store"
                    ),
                    stream
                )
            } catch (_: Exception) {
                notFound()
            }
        }

        return try {
            WebResourceResponse(
                mime,
                null,
                200,
                "OK",
                mapOf(
                    "Accept-Ranges" to "bytes",
                    "Content-Length" to totalLength.toString(),
                    "Cache-Control" to "no-store"
                ),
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
            end = if (endPart.isEmpty()) {
                totalLength - 1L
            } else {
                (endPart.toLongOrNull() ?: return null).coerceAtMost(totalLength - 1L)
            }
        }

        if (start < 0L || start >= totalLength || end < start) return null
        return start to end
    }

    private class RangeFileInputStream(
        private val raf: RandomAccessFile,
        startOffset: Long,
        length: Long
    ) : InputStream() {
        private var remaining: Long = length

        init {
            raf.seek(startOffset)
        }

        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = raf.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val count = raf.read(b, off, toRead)
            if (count > 0) remaining -= count.toLong()
            return count
        }

        override fun available(): Int {
            return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        override fun close() {
            raf.close()
        }
    }

    private fun decodeSampledBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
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
        return scaleCenterCrop(raw, Size(reqWidth, reqHeight))
    }

    private fun scaleCenterCrop(src: Bitmap, target: Size): Bitmap {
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
