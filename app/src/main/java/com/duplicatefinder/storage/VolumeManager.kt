package com.duplicatefinder.storage

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import com.duplicatefinder.model.VolumeInfo
import java.io.File

class VolumeManager(private val context: Context) {

    fun listVolumes(): List<VolumeInfo> {
        val result = mutableListOf<VolumeInfo>()
        val seen = HashSet<String>()
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager

        for (volume in storageManager.storageVolumes) {
            val dir: File? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                volume.directory
            } else {
                null
            }
            val resolved = dir ?: continue
            val path = resolved.absolutePath.trimEnd('/')
            if (!resolved.exists() || !seen.add(path)) continue

            val stats = runCatching { StatFs(path) }.getOrNull()
            val total = stats?.totalBytes ?: 0L
            val free = stats?.availableBytes ?: 0L
            val label = volume.getDescription(context).takeIf { !it.isNullOrBlank() }
                ?: if (volume.isRemovable) "SD card" else "Internal storage"

            result.add(
                VolumeInfo(
                    id = volume.uuid ?: "primary",
                    label = label,
                    path = path,
                    isRemovable = volume.isRemovable,
                    totalBytes = total,
                    freeBytes = free
                )
            )
        }

        if (result.isEmpty()) {
            val primary = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
            val stats = runCatching { StatFs(primary) }.getOrNull()
            result.add(
                VolumeInfo(
                    id = "primary",
                    label = "Internal storage",
                    path = primary,
                    isRemovable = false,
                    totalBytes = stats?.totalBytes ?: 0L,
                    freeBytes = stats?.availableBytes ?: 0L
                )
            )
        }

        return result
    }

    fun volumeRoots(): List<String> = listVolumes().map { it.path }

    /**
     * Resolves a SAF document tree URI (from ACTION_OPEN_DOCUMENT_TREE) to a real filesystem path
     * for internal storage or removable SD card volumes. Returns null if the provider is not local.
     */
    fun resolveTreeUriToPath(treeUri: Uri): String? {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri) ?: return null
            val parts = docId.split(":", limit = 2)
            val volumeId = parts[0]
            val relPath = if (parts.size > 1) parts[1].trimStart('/') else ""

            val root = if (volumeId.equals("primary", ignoreCase = true)) {
                Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
            } else {
                val matching = listVolumes().firstOrNull { it.id.equals(volumeId, ignoreCase = true) }
                matching?.path ?: "/storage/$volumeId"
            }

            val full = if (relPath.isEmpty()) root else "$root/$relPath"
            val file = File(full)
            if (file.exists() && file.isDirectory) file.absolutePath else null
        } catch (_: Exception) {
            null
        }
    }

    @Volatile
    private var cachedRoots: List<String> = emptyList()
    @Volatile
    private var cachedCanonicalRoots: List<String> = emptyList()
    @Volatile
    private var cacheTimestampMs: Long = 0L

    fun invalidateCache() {
        cacheTimestampMs = 0L
    }

    private fun ensureRootsCached() {
        val now = System.currentTimeMillis()
        if (cachedRoots.isNotEmpty() && (now - cacheTimestampMs) < 5_000L) {
            return
        }
        val roots = listVolumes().map { it.path }
        val canonical = roots.map { root ->
            runCatching { File(root).canonicalPath }.getOrDefault(root)
        }
        cachedRoots = roots
        cachedCanonicalRoots = canonical
        cacheTimestampMs = now
    }

    fun isPathInsideKnownVolume(path: String): Boolean {
        val canonical = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
        ensureRootsCached()
        return cachedCanonicalRoots.any { canonRoot ->
            canonical == canonRoot || canonical.startsWith("$canonRoot/")
        }
    }
}
