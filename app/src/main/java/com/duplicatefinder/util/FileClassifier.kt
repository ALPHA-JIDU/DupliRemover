package com.duplicatefinder.util

import com.duplicatefinder.model.FileCategory
import java.util.Locale

object FileClassifier {

    private val photoExt = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "dng", "raw", "tif", "tiff")
    private val videoExt = setOf("mp4", "mkv", "mov", "avi", "wmv", "flv", "webm", "3gp", "m4v", "ts")
    private val audioExt = setOf("mp3", "m4a", "flac", "wav", "ogg", "opus", "aac", "wma", "amr")
    private val docExt = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "txt", "md", "csv", "rtf", "odt", "ods", "odp", "epub", "json", "xml"
    )
    private val apkExt = setOf("apk", "apks", "xapk", "aab")

    fun extensionOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.length - 1) return ""
        return fileName.substring(dot + 1).lowercase(Locale.ROOT)
    }

    fun categoryOf(fileName: String): FileCategory {
        val ext = extensionOf(fileName)
        return when {
            ext in photoExt -> FileCategory.PHOTOS
            ext in videoExt -> FileCategory.VIDEOS
            ext in audioExt -> FileCategory.AUDIO
            ext in docExt -> FileCategory.DOCUMENTS
            ext in apkExt -> FileCategory.APKS
            else -> FileCategory.OTHERS
        }
    }

    fun mimeTypeOf(fileName: String): String {
        val ext = extensionOf(fileName)
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "tif", "tiff" -> "image/tiff"
            "dng" -> "image/x-adobe-dng"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "avi" -> "video/x-msvideo"
            "wmv" -> "video/x-ms-wmv"
            "flv" -> "video/x-flv"
            "ts" -> "video/mp2t"
            "mp3" -> "audio/mpeg"
            "m4a", "m4b" -> "audio/mp4"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg", "oga", "opus" -> "audio/ogg"
            "aac" -> "audio/aac"
            "wma" -> "audio/x-ms-wma"
            "amr" -> "audio/amr"
            "pdf" -> "application/pdf"
            "txt", "md", "csv", "log" -> "text/plain"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "apk" -> "application/vnd.android.package-archive"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }
}
