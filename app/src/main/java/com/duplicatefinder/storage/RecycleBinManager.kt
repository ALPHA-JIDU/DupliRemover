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
 * `<volumeRoot>/.DuplicateFinderBin/index.json` (self-contained, human-readable, survives app data clear / reinstall)
 *
 * Also reads legacy `index.tsv` manifests if present so no previously deleted file metadata is ever lost.
 * Preserves the file's original modified timestamp on rename/move AND restores exact name, extension,
 * path, and modified time without ever overwriting an existing file.
 */
class RecycleBinManager(
    private val volumeRootsProvider: () -> List<String>,
    private val binDirName: String = ".DuplicateFinderBin"
) {

    private val lock = Any()

    companion object {
        private const val ITEMS_SUBDIR = "items"
        private const val INDEX_JSON_FILE = "index.json"
        private const val LEGACY_INDEX_TSV_FILE = "index.tsv"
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

        val originalMtime = source.lastModified().takeIf { it > 0L } ?: entry.lastModified
        val id = UUID.randomUUID().toString()
        val dest = File(itemsDir, "$id.bin")

        val moved = moveOnSameVolume(source, dest)
        if (!moved) {
            if (dest.exists()) dest.delete()
            return Result.failure(
                IllegalStateException("Failed to move file into same-volume recycle bin.")
            )
        }

        // Preserve original modified date on the .bin file itself.
        if (originalMtime > 0L) {
            runCatching { dest.setLastModified(originalMtime) }
        }

        val item = RecycleBinItem(
            id = id,
            originalPath = entry.path,
            fileName = entry.name,
            size = entry.size,
            originalLastModified = originalMtime,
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
            if (originalMtime > 0L) {
                runCatching { source.setLastModified(originalMtime) }
            }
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
     * Restores the requested recycle bin item IDs with exact original name, extension, path,
     * and original modified timestamp. NEVER overwrites an existing file.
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

                val desiredOriginal = if (item.originalPath.isNotBlank()) {
                    File(item.originalPath)
                } else {
                    File(volumeRoot, item.fileName)
                }
                val targetFile = resolveNonOverwritingTarget(desiredOriginal)
                val parent = targetFile.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    failures.add(
                        OperationFailure(
                            path = desiredOriginal.absolutePath,
                            reason = "Cannot recreate original folder: ${parent.absolutePath}"
                        )
                    )
                    remaining.add(item)
                    continue
                }

                val renamedOnConflict = targetFile.absolutePath != desiredOriginal.absolutePath
                val ok = moveOnSameVolume(binFile, targetFile)
                if (!ok) {
                    failures.add(
                        OperationFailure(
                            path = desiredOriginal.absolutePath,
                            reason = "Failed to move file back to original location."
                        )
                    )
                    remaining.add(item)
                    continue
                }

                // Restore exact original modified time.
                if (item.originalLastModified > 0L) {
                    runCatching { targetFile.setLastModified(item.originalLastModified) }
                }

                restored.add(
                    RestoreItemResult(
                        id = item.id,
                        originalPath = desiredOriginal.absolutePath,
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

    fun purgeExpired(maxAgeDays: Int, nowMs: Long = System.currentTimeMillis()): DeleteForeverResult = synchronized(lock) {
        if (maxAgeDays <= 0) return DeleteForeverResult(0, emptyList())
        val cutoff = nowMs - (maxAgeDays.toLong() * 86_400_000L)
        val expiredIds = listItems()
            .filter { it.deletedAt > 0L && it.deletedAt < cutoff }
            .map { it.id }
            .toSet()
        if (expiredIds.isEmpty()) return DeleteForeverResult(0, emptyList())
        return deleteForever(expiredIds)
    }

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
        val binDir = binDirectoryForVolume(volumeRoot)
        val jsonFile = File(binDir, INDEX_JSON_FILE)
        if (jsonFile.exists() && jsonFile.canRead()) {
            val parsed = parseIndexJson(jsonFile.readText(Charsets.UTF_8), volumeRoot)
            if (parsed.isNotEmpty() || !File(binDir, LEGACY_INDEX_TSV_FILE).exists()) {
                return parsed
            }
        }
        // Fallback migration for legacy index.tsv
        val legacyFile = File(binDir, LEGACY_INDEX_TSV_FILE)
        if (legacyFile.exists() && legacyFile.canRead()) {
            val migrated = readLegacyTsv(legacyFile)
            if (migrated.isNotEmpty()) {
                writeManifest(volumeRoot, migrated)
                runCatching { legacyFile.delete() }
            }
            return migrated
        }
        return emptyList()
    }

    private fun writeManifest(volumeRoot: String, items: List<RecycleBinItem>): Boolean {
        return try {
            val binDir = binDirectoryForVolume(volumeRoot)
            if (!binDir.exists() && !binDir.mkdirs()) return false
            val target = File(binDir, INDEX_JSON_FILE)
            val temp = File(binDir, "$INDEX_JSON_FILE.tmp")
            temp.writeText(serializeIndexJson(items), Charsets.UTF_8)
            if (target.exists()) target.delete()
            val renamed = temp.renameTo(target)
            if (!renamed) {
                target.writeText(serializeIndexJson(items), Charsets.UTF_8)
                temp.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Pure-Kotlin JSON serializer so index.json is human-readable, self-contained inside
     * `<volumeRoot>/.DuplicateFinderBin/index.json`, and works identically in JVM unit tests.
     */
    internal fun serializeIndexJson(items: List<RecycleBinItem>): String {
        val sb = StringBuilder()
        sb.append("{\n  \"version\": 1,\n  \"items\": [")
        if (items.isNotEmpty()) {
            sb.append('\n')
        }
        items.forEachIndexed { idx, item ->
            val binFileName = File(item.binFilePath).name
            val ext = item.fileName.substringAfterLast('.', missingDelimiterValue = "")
            sb.append("    {\n")
            sb.append("      \"id\": \"").append(escapeJson(item.id)).append("\",\n")
            sb.append("      \"originalPath\": \"").append(escapeJson(item.originalPath)).append("\",\n")
            sb.append("      \"fileName\": \"").append(escapeJson(item.fileName)).append("\",\n")
            sb.append("      \"extension\": \"").append(escapeJson(ext)).append("\",\n")
            sb.append("      \"size\": ").append(item.size).append(",\n")
            sb.append("      \"originalLastModified\": ").append(item.originalLastModified).append(",\n")
            sb.append("      \"deletedAt\": ").append(item.deletedAt).append(",\n")
            sb.append("      \"hash\": \"").append(escapeJson(item.hash)).append("\",\n")
            sb.append("      \"volumeRoot\": \"").append(escapeJson(item.volumeRoot)).append("\",\n")
            sb.append("      \"binFileName\": \"").append(escapeJson(binFileName)).append("\",\n")
            sb.append("      \"binFilePath\": \"").append(escapeJson(item.binFilePath)).append("\",\n")
            sb.append("      \"category\": \"").append(escapeJson(item.category.id)).append("\"\n")
            sb.append("    }")
            if (idx < items.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n}\n")
        return sb.toString()
    }

    internal fun parseIndexJson(raw: String, fallbackVolumeRoot: String): List<RecycleBinItem> {
        val items = mutableListOf<RecycleBinItem>()
        val itemsStart = raw.indexOf('[')
        val itemsEnd = raw.lastIndexOf(']')
        if (itemsStart < 0 || itemsEnd <= itemsStart) return items

        var cursor = itemsStart + 1
        while (cursor < itemsEnd) {
            val objStart = raw.indexOf('{', cursor)
            if (objStart < 0 || objStart >= itemsEnd) break
            var depth = 0
            var inStr = false
            var escaped = false
            var objEnd = -1
            for (i in objStart until itemsEnd) {
                val c = raw[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (c == '\\' && inStr) {
                    escaped = true
                    continue
                }
                if (c == '"') {
                    inStr = !inStr
                    continue
                }
                if (!inStr) {
                    if (c == '{') depth++
                    else if (c == '}') {
                        depth--
                        if (depth == 0) {
                            objEnd = i
                            break
                        }
                    }
                }
            }
            if (objEnd < 0) break
            val obj = parseFlatJsonObject(raw.substring(objStart + 1, objEnd))
            val id = obj["id"] ?: ""
            val originalPath = obj["originalPath"] ?: ""
            if (id.isNotEmpty() && originalPath.isNotEmpty()) {
                val volRoot = obj["volumeRoot"]?.ifBlank { fallbackVolumeRoot } ?: fallbackVolumeRoot
                val binFileName = obj["binFileName"] ?: "$id.bin"
                val binFilePath = obj["binFilePath"]?.ifBlank {
                    File(File(binDirectoryForVolume(volRoot), ITEMS_SUBDIR), binFileName).absolutePath
                } ?: File(File(binDirectoryForVolume(volRoot), ITEMS_SUBDIR), binFileName).absolutePath
                val catId = obj["category"] ?: "others"
                val category = FileCategory.entries.firstOrNull { it.id == catId } ?: FileCategory.OTHERS
                items.add(
                    RecycleBinItem(
                        id = id,
                        originalPath = originalPath,
                        fileName = obj["fileName"]?.ifBlank { File(originalPath).name } ?: File(originalPath).name,
                        size = obj["size"]?.toLongOrNull() ?: 0L,
                        originalLastModified = obj["originalLastModified"]?.toLongOrNull() ?: 0L,
                        deletedAt = obj["deletedAt"]?.toLongOrNull() ?: 0L,
                        hash = obj["hash"] ?: "",
                        volumeRoot = volRoot,
                        binFilePath = binFilePath,
                        category = category
                    )
                )
            }
            cursor = objEnd + 1
        }
        return items
    }

    private fun parseFlatJsonObject(body: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        var i = 0
        val n = body.length
        while (i < n) {
            while (i < n && (body[i].isWhitespace() || body[i] == ',')) i++
            if (i >= n || body[i] != '"') break
            val (key, afterKey) = readJsonString(body, i)
            i = afterKey
            while (i < n && (body[i].isWhitespace() || body[i] == ':')) i++
            if (i >= n) break
            if (body[i] == '"') {
                val (value, afterVal) = readJsonString(body, i)
                map[key] = value
                i = afterVal
            } else {
                val start = i
                while (i < n && body[i] != ',' && body[i] != '\n' && body[i] != '\r') i++
                map[key] = body.substring(start, i).trim()
            }
        }
        return map
    }

    private fun readJsonString(s: String, startQuote: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startQuote + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                val next = s[i + 1]
                when (next) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (i + 5 < s.length) {
                            val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) sb.append(code.toChar())
                            i += 4
                        }
                    }
                    else -> sb.append(next)
                }
                i += 2
            } else if (c == '"') {
                return sb.toString() to (i + 1)
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString() to s.length
    }

    private fun escapeJson(raw: String): String {
        val sb = StringBuilder(raw.length + 8)
        for (c in raw) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append(String.format("\\u%04x", c.code))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun readLegacyTsv(indexFile: File): List<RecycleBinItem> {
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

    private fun decode(b64: String): String {
        return String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/').trimEnd('/')
    }
}
