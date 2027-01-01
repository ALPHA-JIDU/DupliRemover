package com.duplicatefinder.storage

import com.duplicatefinder.model.DeleteForeverResult
import com.duplicatefinder.model.FileCategory
import com.duplicatefinder.model.FileEntry
import com.duplicatefinder.model.OperationFailure
import com.duplicatefinder.model.RecycleBinItem
import com.duplicatefinder.model.RestoreBatchResult
import com.duplicatefinder.model.RestoreItemResult
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * Manages the per-volume recycle bin stored strictly on the same storage volume as the original file:
 * `<volumeRoot>/.DuplicateFinderBin/items/<id>.bin`
 * `<volumeRoot>/.DuplicateFinderBin/index.tsv`
 *
 * Uses a simple base64-encoded TSV manifest so it works identically in Android runtime and pure JVM unit tests.
 */
class RecycleBinManager(
    private val volumeRootsProvider: () -> List<String>,
    private val binDirName: String = ".DuplicateFinderBin"
) {

    private val lock = Any()

    companion object {
        private const val ITEMS_SUBDIR = "items"
        private const val INDEX_FILE = "index.tsv"
        private const val NOMEDIA_FILE = ".nomedia"
    }

    fun binDirectoryForVolume(volumeRoot: String): File {
        return File(volumeRoot, binDirName)
    }

    fun resolveVolumeRoot(filePath: String): String? {
        val normalized = normalizePath(filePath)
        val roots = volumeRootsProvider()
            .map { normalizePath(it) }
            .filter { it.isNotEmpty() }
            .sortedByDescending { it.length }

        return roots.firstOrNull { root ->
            normalized == root || normalized.startsWith("$root/")
        }
    }

    /**
     * Moves [entry] to the recycle bin on its exact same storage volume.
     * Refuses to move across volumes and never deletes the original unless the destination is safely written.
     */
    fun moveToBin(entry: FileEntry, hash: String): Result<RecycleBinItem> = synchronized(lock) {
        val source = File(entry.path)
        if (!source.exists() || !source.isFile) {
            return Result.failure(IllegalStateException("File does not exist: ${entry.path}"))
        }
        val volumeRoot = resolveVolumeRoot(entry.path)
            ?: return Result.failure(
                IllegalStateException("Could not determine storage volume for: ${entry.path}")
            )

        val binDir = binDirectoryForVolume(volumeRoot)
        val itemsDir = File(binDir, ITEMS_SUBDIR)
        if (!itemsDir.exists() && !itemsDir.mkdirs()) {
            return Result.failure(
                IllegalStateException("Cannot create recycle bin folder at ${itemsDir.absolutePath}")
            )
        }
        ensureNoMedia(binDir)

        val id = UUID.randomUUID().toString()
        val dest = File(itemsDir, "$id.bin")

        val moved = moveOnSameVolume(source, dest)
        if (!moved) {
            if (dest.exists()) dest.delete()
            return Result.failure(
                IllegalStateException("Failed to move file into same-volume recycle bin.")
            )
        }

        val item = RecycleBinItem(
            id = id,
            originalPath = entry.path,
            fileName = entry.name,
            size = entry.size,
            originalLastModified = entry.lastModified,
            deletedAt = System.currentTimeMillis(),
            hash = hash,
            volumeRoot = volumeRoot,
            binFilePath = dest.absolutePath,
            category = entry.category
        )

        val existing = readManifest(volumeRoot).toMutableList()
        existing.add(item)
        if (!writeManifest(volumeRoot, existing)) {
            // Roll back move so the file is never orphaned or lost.
            moveOnSameVolume(dest, source)
            return Result.failure(
                IllegalStateException("Failed to update recycle bin index; original file was kept in place.")
            )
        }

        return Result.success(item)
    }

    fun listItems(): List<RecycleBinItem> = synchronized(lock) {
        val items = mutableListOf<RecycleBinItem>()
        val seenRoots = HashSet<String>()
        for (root in volumeRootsProvider()) {
            val norm = normalizePath(root)
            if (!seenRoots.add(norm)) continue
            items.addAll(readManifest(norm))
        }
        return items.sortedByDescending { it.deletedAt }
    }

    /**
     * Restores the requested recycle bin item IDs.
     * NEVER overwrites an existing file: if the original path already exists, chooses a unique
     * non-colliding sibling name such as `photo (restored 1).jpg`.
     */
    fun restoreItems(ids: Set<String>): RestoreBatchResult = synchronized(lock) {
        val restored = mutableListOf<RestoreItemResult>()
        val failures = mutableListOf<OperationFailure>()
        if (ids.isEmpty()) return RestoreBatchResult(restored, failures)

        val allItems = listItems()
        val foundIds = HashSet<String>()

        val byVolume = allItems.groupBy { it.volumeRoot }
        for ((volumeRoot, volumeItems) in byVolume) {
            val remaining = mutableListOf<RecycleBinItem>()
            var changed = false

            for (item in volumeItems) {
                if (item.id !in ids) {
                    remaining.add(item)
                    continue
                }
                foundIds.add(item.id)

                val binFile = File(item.binFilePath)
                if (!binFile.exists()) {
                    failures.add(
                        OperationFailure(
                            path = item.originalPath,
                            reason = "Recycle bin data file is missing."
                        )
                    )
                    changed = true
                    continue
                }

                val targetFile = resolveNonOverwritingTarget(File(item.originalPath))
                val parent = targetFile.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    failures.add(
                        OperationFailure(
                            path = item.originalPath,
                            reason = "Cannot recreate original folder: ${parent.absolutePath}"
                        )
                    )
                    remaining.add(item)
                    continue
                }

                val renamedOnConflict = targetFile.absolutePath != File(item.originalPath).absolutePath
                val ok = moveOnSameVolume(binFile, targetFile)
                if (!ok) {
                    failures.add(
                        OperationFailure(
                            path = item.originalPath,
                            reason = "Failed to move file back to original location."
                        )
                    )
                    remaining.add(item)
                    continue
                }

                runCatching { targetFile.setLastModified(item.originalLastModified) }
                restored.add(
                    RestoreItemResult(
                        id = item.id,
                        originalPath = item.originalPath,
                        restoredPath = targetFile.absolutePath,
                        renamedOnConflict = renamedOnConflict
                    )
                )
                changed = true
            }

            if (changed) {
                writeManifest(volumeRoot, remaining)
            }
        }

        for (id in ids) {
            if (id !in foundIds) {
                failures.add(OperationFailure(path = id, reason = "Item not found in recycle bin."))
            }
        }

        return RestoreBatchResult(restored, failures)
    }

    fun deleteForever(ids: Set<String>): DeleteForeverResult = synchronized(lock) {
        if (ids.isEmpty()) return DeleteForeverResult(0, emptyList())
        var deletedCount = 0
        val failures = mutableListOf<OperationFailure>()

        val byVolume = listItems().groupBy { it.volumeRoot }
        for ((volumeRoot, volumeItems) in byVolume) {
            val remaining = mutableListOf<RecycleBinItem>()
            var changed = false

            for (item in volumeItems) {
                if (item.id !in ids) {
                    remaining.add(item)
                    continue
                }
                val binFile = File(item.binFilePath)
                val removed = !binFile.exists() || binFile.delete()
                if (removed) {
                    deletedCount++
                    changed = true
                } else {
                    failures.add(
                        OperationFailure(
                            path = item.originalPath,
                            reason = "Failed to permanently delete file from recycle bin."
                        )
                    )
                    remaining.add(item)
                }
            }

            if (changed) {
                writeManifest(volumeRoot, remaining)
            }
        }

        return DeleteForeverResult(deletedCount, failures)
    }

    fun emptyBin(): DeleteForeverResult = synchronized(lock) {
        val allIds = listItems().map { it.id }.toSet()
        return deleteForever(allIds)
    }

    /**
     * Computes a restore target path that NEVER overwrites an existing file.
     */
    internal fun resolveNonOverwritingTarget(original: File): File {
        if (!original.exists()) return original
        val parent = original.parentFile
        val name = original.name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""

        var index = 1
        while (index <= 10_000) {
            val candidateName = "$base (restored $index)$ext"
            val candidate = if (parent != null) File(parent, candidateName) else File(candidateName)
            if (!candidate.exists()) return candidate
            index++
        }
        return File(parent, "$base (restored ${UUID.randomUUID().toString().take(8)})$ext")
    }

    private fun moveOnSameVolume(source: File, destination: File): Boolean {
        if (destination.exists()) return false
        if (source.renameTo(destination)) {
            return true
        }
        // Only fall back to copy+verify+delete when source and destination share the exact same resolved volume root.
        val srcVol = resolveVolumeRoot(source.absolutePath)
        val dstVol = resolveVolumeRoot(destination.absolutePath)
        if (srcVol == null || dstVol == null || srcVol != dstVol) {
            return false
        }
        return try {
            source.inputStream().use { input ->
                destination.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (destination.length() == source.length()) {
                if (source.delete()) {
                    true
                } else {
                    destination.delete()
                    false
                }
            } else {
                destination.delete()
                false
            }
        } catch (_: Exception) {
            if (destination.exists()) destination.delete()
            false
        }
    }

    private fun ensureNoMedia(binDir: File) {
        val noMedia = File(binDir, NOMEDIA_FILE)
        if (!noMedia.exists()) {
            runCatching { noMedia.createNewFile() }
        }
    }

    private fun readManifest(volumeRoot: String): List<RecycleBinItem> {
        val indexFile = File(binDirectoryForVolume(volumeRoot), INDEX_FILE)
        if (!indexFile.exists() || !indexFile.canRead()) return emptyList()
        val items = mutableListOf<RecycleBinItem>()
        runCatching {
            indexFile.forEachLine(Charsets.UTF_8) { line ->
                if (line.isBlank()) return@forEachLine
                val parts = line.split('\t')
                if (parts.size < 10) return@forEachLine
                val category = FileCategory.entries.firstOrNull { it.id == parts[9] } ?: FileCategory.OTHERS
                items.add(
                    RecycleBinItem(
                        id = decode(parts[0]),
                        originalPath = decode(parts[1]),
                        fileName = decode(parts[2]),
                        size = parts[3].toLongOrNull() ?: 0L,
                        originalLastModified = parts[4].toLongOrNull() ?: 0L,
                        deletedAt = parts[5].toLongOrNull() ?: 0L,
                        hash = decode(parts[6]),
                        volumeRoot = decode(parts[7]),
                        binFilePath = decode(parts[8]),
                        category = category
                    )
                )
            }
        }
        return items
    }

    private fun writeManifest(volumeRoot: String, items: List<RecycleBinItem>): Boolean {
        return try {
            val binDir = binDirectoryForVolume(volumeRoot)
            if (!binDir.exists() && !binDir.mkdirs()) return false
            val target = File(binDir, INDEX_FILE)
            val temp = File(binDir, "$INDEX_FILE.tmp")
            val content = buildString {
                for (item in items) {
                    append(encode(item.id)).append('\t')
                    append(encode(item.originalPath)).append('\t')
                    append(encode(item.fileName)).append('\t')
                    append(item.size).append('\t')
                    append(item.originalLastModified).append('\t')
                    append(item.deletedAt).append('\t')
                    append(encode(item.hash)).append('\t')
                    append(encode(item.volumeRoot)).append('\t')
                    append(encode(item.binFilePath)).append('\t')
                    append(item.category.id).append('\n')
                }
            }
            temp.writeText(content, Charsets.UTF_8)
            if (target.exists()) target.delete()
            temp.renameTo(target)
        } catch (_: Exception) {
            false
        }
    }

    private fun encode(raw: String): String {
        return Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    private fun decode(b64: String): String {
        return String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/').trimEnd('/')
    }
}
