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
import java.util.Base64

/**
 * Serves strictly local thumbnails (/thumbs/<base64UrlPath>) and in-app previews (/preview/<base64UrlPath>)
 * through WebViewAssetLoader without enabling file:// access or external network requests.
 */
class LocalMediaHandler(
    private val volumeManager: VolumeManager,
    private val mode: Mode
) : WebViewAssetLoader.PathHandler {

    enum class Mode { THUMB, PREVIEW }

    override fun handle(path: String): WebResourceResponse? {
        val decodedPath = runCatching {
            String(Base64.getUrlDecoder().decode(path), Charsets.UTF_8)
        }.getOrNull() ?: return notFound()

        if (!volumeManager.isPathInsideKnownVolume(decodedPath)) {
            return forbidden()
        }
        val file = File(decodedPath)
        if (!file.exists() || !file.isFile || !file.canRead()) {
            return notFound()
        }

        return when (mode) {
            Mode.THUMB -> serveThumbnail(file)
            Mode.PREVIEW -> servePreview(file)
        }
    }

    private fun serveThumbnail(file: File): WebResourceResponse? {
        val category = FileClassifier.categoryOf(file.name)
        val isBin = file.extension.equals("bin", ignoreCase = true)
        val bitmap: Bitmap? = try {
            when {
                category == FileCategory.PHOTOS || isBin -> decodeSampledBitmap(file, 160, 160)
                category == FileCategory.VIDEOS -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?.let { scaleCenterCrop(it, Size(160, 160)) }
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

    private fun servePreview(file: File): WebResourceResponse {
        val mime = FileClassifier.mimeTypeOf(file.name)
        return WebResourceResponse(
            mime,
            null,
            200,
            "OK",
            mapOf("Cache-Control" to "no-store"),
            FileInputStream(file)
        )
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
