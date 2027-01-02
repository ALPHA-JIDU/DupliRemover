package com.duplicatefinder.bridge

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.webkit.JavascriptInterface
import com.duplicatefinder.cache.SqliteHashCache
import com.duplicatefinder.model.DuplicateGroup
import com.duplicatefinder.model.FavoriteFile
import com.duplicatefinder.model.FileCategory
import com.duplicatefinder.model.FileEntry
import com.duplicatefinder.model.MoveToBinResult
import com.duplicatefinder.model.OperationFailure
import com.duplicatefinder.model.RecycleBinItem
import com.duplicatefinder.model.ScanMode
import com.duplicatefinder.model.ScanProgress
import com.duplicatefinder.model.ScanState
import com.duplicatefinder.prefs.AppPreferences
import com.duplicatefinder.safety.SafetyPolicy
import com.duplicatefinder.service.ScanRepository
import com.duplicatefinder.service.ScanService
import com.duplicatefinder.storage.LastScanStore
import com.duplicatefinder.storage.RecycleBinManager
import com.duplicatefinder.storage.VolumeManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64

interface BridgeHost {
    fun requestAllFilesPermission()
    fun requestNotificationPermissionIfNeeded()
    fun openFolderPicker(purpose: String)
    fun openFileExternally(path: String, mimeType: String)
    fun playMediaNative(path: String)
    fun applyThemeMode(mode: String)
    fun updateKeepScreenOn()
    fun dispatchEvent(eventName: String, jsonPayload: String)
}

class AndroidBridge(
    private val context: Context,
    private val host: BridgeHost,
    private val volumeManager: VolumeManager,
    private val prefs: AppPreferences,
    private val recycleBin: RecycleBinManager,
    private val safetyPolicy: SafetyPolicy = SafetyPolicy()
) {

    @JavascriptInterface
    fun getInitialState(): String {
        val obj = JSONObject()
        obj.put("hasPermission", Environment.isExternalStorageManager())
        obj.put("themeMode", prefs.getThemeMode())
        obj.put("volumes", volumesJson())
        obj.put("excludedFolders", JSONArray(prefs.getExcludedFolders()))
        obj.put("selectedFolders", JSONArray(prefs.getSelectedFolders()))
        obj.put("favoriteFolders", JSONArray(prefs.getFavoriteFolders()))
        obj.put("favoriteFilesCount", prefs.getFavoriteFiles().size)
        obj.put("minFileSizeBytes", prefs.getMinFileSizeBytes())
        obj.put("scanCategories", JSONArray(prefs.getScanCategories().toList()))
        obj.put("includeHiddenFolders", prefs.getIncludeHiddenFolders())
        obj.put("autoExpireBin", prefs.getAutoExpireBin())
        obj.put("keepScreenOn", prefs.getKeepScreenOn())
        obj.put("quickFolders", quickFoldersJson())
        obj.put("progress", progressToJson(ScanRepository.progress))
        obj.put("binCount", recycleBin.listItems().size)
        obj.put("hasResults", ScanRepository.groups.isNotEmpty())
        obj.put("cacheCount", readCacheCount())
        return obj.toString()
    }

    @JavascriptInterface
    fun hasAllFilesPermission(): Boolean {
        return Environment.isExternalStorageManager()
    }

    @JavascriptInterface
    fun requestAllFilesPermission() {
        host.requestAllFilesPermission()
    }

    @JavascriptInterface
    fun getVolumes(): String = volumesJson().toString()

    @JavascriptInterface
    fun pickFolder(purpose: String) {
        host.openFolderPicker(purpose)
    }

    @JavascriptInterface
    fun startScan(rootsJson: String) {
        startScanWithMode(rootsJson, ScanMode.MIXED_THREE_STAGE.id)
    }

    @JavascriptInterface
    fun startScanWithMode(rootsJson: String, scanModeId: String) {
        if (!Environment.isExternalStorageManager()) {
            host.requestAllFilesPermission()
            return
        }
        host.requestNotificationPermissionIfNeeded()
        val roots = parseStringArray(rootsJson).ifEmpty {
            volumeManager.volumeRoots()
        }
        val mode = ScanMode.fromId(scanModeId)
        ScanService.startScan(context, ArrayList(roots), mode)
    }

    @JavascriptInterface
    fun clearScanResults() {
        if (!ScanRepository.isRunning()) {
            ScanRepository.reset()
            LastScanStore(context).clear()
        }
    }

    @JavascriptInterface
    fun pauseScan() {
        ScanService.sendAction(context, ScanService.ACTION_PAUSE)
    }

    @JavascriptInterface
    fun resumeScan() {
        ScanService.sendAction(context, ScanService.ACTION_RESUME)
    }

    @JavascriptInterface
    fun cancelScan() {
        ScanService.sendAction(context, ScanService.ACTION_CANCEL)
    }

    @JavascriptInterface
    fun getScanProgress(): String {
        return progressToJson(ScanRepository.progress).toString()
    }

    @JavascriptInterface
    fun getGroupsPage(filter: String, sortBy: String, offset: Int, limit: Int): String {
        return getGroupsPageFiltered(filter, sortBy, "", "", offset, limit)
    }

    @JavascriptInterface
    fun getGroupsPageFiltered(
        filter: String,
        sortBy: String,
        searchQuery: String,
        folderFilter: String,
        offset: Int,
        limit: Int
    ): String {
        val allGroups = ScanRepository.groups
        val favPaths = prefs.getFavoriteFilePaths()
        val query = searchQuery.trim().lowercase()
        val normFolder = folderFilter.trim().replace('\\', '/').trimEnd('/').lowercase()

        val filtered = allGroups.filter { g ->
            val catOk = when (filter) {
                "", "all" -> true
                "favorites" -> g.files.any { it.path in favPaths }
                else -> g.category.id == filter
            }
            if (!catOk) {
                false
            } else {
                val queryOk = query.isEmpty() || g.files.any { f ->
                    f.name.lowercase().contains(query) || f.parentPath.lowercase().contains(query)
                }
                val folderOk = normFolder.isEmpty() || g.files.any { f ->
                    val p = f.parentPath.replace('\\', '/').trimEnd('/').lowercase()
                    p == normFolder || p.startsWith("$normFolder/")
                }
                queryOk && folderOk
            }
        }

        val sorted = when (sortBy) {
            "size" -> filtered.sortedByDescending { it.size }
            "date" -> filtered.sortedByDescending { g -> g.files.maxOfOrNull { it.lastModified } ?: 0L }
            "name" -> filtered.sortedBy { g -> g.files.firstOrNull()?.name?.lowercase() ?: "" }
            else -> filtered.sortedByDescending { it.wastedBytes }
        }

        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, 100)
        val slice = if (safeOffset >= sorted.size) emptyList() else sorted.subList(safeOffset, minOf(safeOffset + safeLimit, sorted.size))

        val counts = JSONObject()
        counts.put("all", allGroups.size)
        counts.put("favorites", allGroups.count { g -> g.files.any { it.path in favPaths } })
        for (cat in FileCategory.entries) {
            counts.put(cat.id, allGroups.count { it.category == cat })
        }

        // Top folders sorted by wasted bytes for quick folder filtering in Results
        val folderWasted = LinkedHashMap<String, Long>()
        for (g in allGroups) {
            val distinctParents = g.files.map { it.parentPath }.distinct()
            for (parent in distinctParents) {
                if (parent.isNotEmpty()) {
                    folderWasted[parent] = (folderWasted[parent] ?: 0L) + g.size
                }
            }
        }
        val topFolders = JSONArray().apply {
            folderWasted.entries
                .sortedByDescending { it.value }
                .take(30)
                .forEach { put(it.key) }
        }

        val totalWasted = filtered.sumOf { it.wastedBytes }
        val response = JSONObject()
        response.put("totalGroups", filtered.size)
        response.put("totalWastedBytes", totalWasted)
        response.put("categoryCounts", counts)
        response.put("availableFolders", topFolders)
        response.put("offset", safeOffset)
        response.put("hasMore", safeOffset + slice.size < filtered.size)
        response.put("groups", JSONArray().apply {
            slice.forEachIndexed { idx, group ->
                put(groupToJson(group, favPaths, safeOffset + idx + 1))
            }
        })
        return response.toString()
    }

    @JavascriptInterface
    fun computeAutoSelect(mode: String, preferredFolder: String, filter: String): String {
        val favPaths = prefs.getFavoriteFilePaths()
        val groups = when (filter) {
            "", "all" -> ScanRepository.groups
            "favorites" -> ScanRepository.groups.filter { g -> g.files.any { it.path in favPaths } }
            else -> ScanRepository.groups.filter { it.category.id == filter }
        }
        val normFolder = preferredFolder.trim().replace('\\', '/').trimEnd('/').lowercase()
        val selected = JSONArray()
        var totalBytes = 0L

        for (group in groups) {
            if (group.files.size < 2) continue
            // Always prefer keeping a bookmarked/favorited copy if one exists in the group.
            val favInGroup = group.files.filter { it.path in favPaths }
            val kept: FileEntry = when (mode) {
                "keep_newest" -> favInGroup.maxByOrNull { it.lastModified }
                    ?: group.files.maxWithOrNull(compareBy<FileEntry> { it.lastModified }.thenBy { it.path })
                    ?: continue
                "keep_folder" -> {
                    val inFolder = group.files.firstOrNull { file ->
                        val p = file.parentPath.replace('\\', '/').trimEnd('/').lowercase()
                        normFolder.isNotEmpty() && (p == normFolder || p.startsWith("$normFolder/"))
                    }
                    inFolder ?: continue
                }
                else -> favInGroup.minByOrNull { it.lastModified }
                    ?: group.files.minWithOrNull(compareBy<FileEntry> { it.lastModified }.thenBy { it.path })
                    ?: continue
            }

            for (file in group.files) {
                if (file.path != kept.path && file.path !in favPaths) {
                    selected.put(file.path)
                    totalBytes += file.size
                }
            }
        }

        val obj = JSONObject()
        obj.put("paths", selected)
        obj.put("totalBytes", totalBytes)
        return obj.toString()
    }

    @JavascriptInterface
    fun getFavorites(): String {
        val files = prefs.getFavoriteFiles()
        val folders = prefs.getFavoriteFolders()
        return JSONObject().apply {
            put("files", JSONArray().apply {
                files.forEach { f ->
                    val token = encodePathToken(f.path)
                    put(JSONObject().apply {
                        put("path", f.path)
                        put("name", f.name)
                        put("parentPath", f.parentPath)
                        put("size", f.size)
                        put("lastModified", f.lastModified)
                        put("category", f.category.id)
                        put("mimeType", f.mimeType)
                        put("savedAt", f.savedAt)
                        put("exists", File(f.path).exists())
                        put("thumbUrl", "/thumbs/$token?v=${f.size}_${f.lastModified}")
                        put("previewUrl", "/preview/$token")
                    })
                }
            })
            put("folders", JSONArray(folders))
        }.toString()
    }

    @JavascriptInterface
    fun toggleFavoriteFile(fileJson: String): String {
        val obj = runCatching { JSONObject(fileJson) }.getOrNull()
            ?: return JSONObject().put("isFavorite", false).put("count", prefs.getFavoriteFiles().size).toString()
        val path = obj.optString("path", "")
        if (path.isBlank()) {
            return JSONObject().put("isFavorite", false).put("count", prefs.getFavoriteFiles().size).toString()
        }
        val cat = FileCategory.entries.firstOrNull { it.id == obj.optString("category") } ?: FileCategory.OTHERS
        val entry = FavoriteFile(
            path = path,
            name = obj.optString("name", path.substringAfterLast('/')),
            parentPath = obj.optString("parentPath", ""),
            size = obj.optLong("size", 0L),
            lastModified = obj.optLong("lastModified", 0L),
            category = cat,
            mimeType = obj.optString("mimeType", "application/octet-stream"),
            savedAt = System.currentTimeMillis()
        )
        val added = prefs.toggleFavoriteFile(entry)
        return JSONObject()
            .put("isFavorite", added)
            .put("count", prefs.getFavoriteFiles().size)
            .toString()
    }

    @JavascriptInterface
    fun removeFavoriteFile(path: String): String {
        val remaining = prefs.removeFavoriteFile(path)
        return JSONObject().put("count", remaining.size).toString()
    }

    @JavascriptInterface
    fun toggleFavoriteFolder(path: String): String {
        return JSONArray(prefs.toggleFavoriteFolder(path)).toString()
    }

    @JavascriptInterface
    fun moveToRecycleBin(pathsJson: String): String {
        return moveToRecycleBinWithOptions(pathsJson, "[]")
    }

    @JavascriptInterface
    fun moveToRecycleBinWithOptions(pathsJson: String, allowFullGroupIdsJson: String): String {
        val requested = parseStringArray(pathsJson).toSet()
        val allowedFullGroupIds = parseStringArray(allowFullGroupIdsJson).toSet()
        val currentGroups = ScanRepository.groups

        val plan = safetyPolicy.validateRemoval(currentGroups, requested, allowedFullGroupIds)
        val failures = plan.failures.toMutableList()
        val movedPaths = HashSet<String>()
        var freedBytes = 0L

        val hashCache = runCatching { SqliteHashCache(context) }.getOrNull()

        for ((group, entry) in plan.approvedEntries) {
            val result = recycleBin.moveToBin(entry, group.hash)
            result.onSuccess {
                movedPaths.add(entry.path)
                freedBytes += entry.size
                hashCache?.remove(entry.path)
                prefs.removeFavoriteFile(entry.path)
            }.onFailure { err ->
                failures.add(
                    OperationFailure(
                        path = entry.path,
                        reason = err.message ?: "Could not move file to recycle bin."
                    )
                )
            }
        }
        hashCache?.close()

        val updatedGroups: List<DuplicateGroup> = currentGroups.mapNotNull { group ->
            val remaining = group.files.filter { it.path !in movedPaths }
            if (remaining.size < 2) {
                null
            } else {
                group.copy(
                    files = remaining,
                    wastedBytes = group.size * (remaining.size - 1)
                )
            }
        }
        ScanRepository.updateGroups(updatedGroups)
        if (ScanRepository.progress.state == ScanState.COMPLETED) {
            val updatedProgress = ScanRepository.progress.copy(
                groupCount = updatedGroups.size,
                totalWastedBytes = updatedGroups.sumOf { it.wastedBytes }
            )
            ScanRepository.updateProgress(updatedProgress)
            if (updatedGroups.isEmpty()) {
                LastScanStore(context).clear()
            } else {
                LastScanStore(context).save(updatedProgress, updatedGroups)
            }
        }
        notifyMediaScanner(movedPaths.toList())

        val outcome = MoveToBinResult(
            movedCount = movedPaths.size,
            freedBytes = freedBytes,
            preservedCopies = plan.preservedCopies,
            failures = failures,
            updatedGroups = updatedGroups
        )

        return JSONObject().apply {
            put("movedCount", outcome.movedCount)
            put("freedBytes", outcome.freedBytes)
            put("preservedCopies", JSONArray(outcome.preservedCopies))
            put("remainingGroups", outcome.updatedGroups.size)
            put("binCount", recycleBin.listItems().size)
            put("favoriteFilesCount", prefs.getFavoriteFiles().size)
            put("failures", failuresToJson(outcome.failures))
        }.toString()
    }

    @JavascriptInterface
    fun getRecycleBinItems(): String {
        val items = recycleBin.listItems()
        val obj = JSONObject()
        obj.put("totalBytes", items.sumOf { it.size })
        obj.put("items", JSONArray().apply {
            items.forEach { put(binItemToJson(it)) }
        })
        return obj.toString()
    }

    @JavascriptInterface
    fun restoreFromBin(idsJson: String): String {
        val ids = parseStringArray(idsJson).toSet()
        val result = recycleBin.restoreItems(ids)
        notifyMediaScanner(result.restored.map { it.restoredPath })
        return JSONObject().apply {
            put("restored", JSONArray().apply {
                result.restored.forEach { r ->
                    put(JSONObject().apply {
                        put("id", r.id)
                        put("originalPath", r.originalPath)
                        put("restoredPath", r.restoredPath)
                        put("renamedOnConflict", r.renamedOnConflict)
                    })
                }
            })
            put("failures", failuresToJson(result.failures))
            put("binCount", recycleBin.listItems().size)
        }.toString()
    }

    @JavascriptInterface
    fun deleteForeverFromBin(idsJson: String): String {
        val ids = parseStringArray(idsJson).toSet()
        val result = recycleBin.deleteForever(ids)
        return JSONObject().apply {
            put("deletedCount", result.deletedCount)
            put("failures", failuresToJson(result.failures))
            put("binCount", recycleBin.listItems().size)
        }.toString()
    }

    @JavascriptInterface
    fun emptyRecycleBin(): String {
        val result = recycleBin.emptyBin()
        return JSONObject().apply {
            put("deletedCount", result.deletedCount)
            put("failures", failuresToJson(result.failures))
            put("binCount", recycleBin.listItems().size)
        }.toString()
    }

    @JavascriptInterface
    fun openFile(path: String, mimeType: String) {
        host.openFileExternally(path, mimeType)
    }

    @JavascriptInterface
    fun playMediaNative(path: String) {
        host.playMediaNative(path)
    }

    @JavascriptInterface
    fun getTextPreview(path: String): String {
        if (!volumeManager.isPathInsideKnownVolume(path)) return ""
        val file = File(path)
        if (!file.exists() || !file.isFile || !file.canRead()) return ""
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                val read = input.read(buf)
                if (read <= 0) "" else String(buf, 0, read, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    @JavascriptInterface
    fun getExcludedFolders(): String = JSONArray(prefs.getExcludedFolders()).toString()

    @JavascriptInterface
    fun addExcludedFolder(path: String): String {
        return JSONArray(prefs.addExcludedFolder(path)).toString()
    }

    @JavascriptInterface
    fun removeExcludedFolder(path: String): String {
        return JSONArray(prefs.removeExcludedFolder(path)).toString()
    }

    @JavascriptInterface
    fun setSelectedFolders(pathsJson: String) {
        prefs.setSelectedFolders(parseStringArray(pathsJson))
    }

    @JavascriptInterface
    fun setThemeMode(mode: String) {
        prefs.setThemeMode(mode)
        host.applyThemeMode(mode)
    }

    @JavascriptInterface
    fun setMinFileSizeBytes(bytes: Long) {
        prefs.setMinFileSizeBytes(bytes)
    }

    @JavascriptInterface
    fun setScanCategories(categoriesJson: String) {
        prefs.setScanCategories(parseStringArray(categoriesJson))
    }

    @JavascriptInterface
    fun setIncludeHiddenFolders(include: Boolean) {
        prefs.setIncludeHiddenFolders(include)
    }

    @JavascriptInterface
    fun setAutoExpireBin(enabled: Boolean) {
        prefs.setAutoExpireBin(enabled)
    }

    @JavascriptInterface
    fun setKeepScreenOn(enabled: Boolean) {
        prefs.setKeepScreenOn(enabled)
        host.updateKeepScreenOn()
    }

    @JavascriptInterface
    fun getQuickFolders(): String = quickFoldersJson().toString()

    private fun quickFoldersJson(): JSONArray {
        val arr = JSONArray()
        val roots = volumeManager.volumeRoots()
        val primary = roots.firstOrNull() ?: return arr
        val candidates = listOf(
            "DCIM" to "DCIM",
            "Pictures" to "Pictures",
            "Download" to "Downloads",
            "Documents" to "Documents",
            "Music" to "Music",
            "Movies" to "Movies"
        )
        for ((dirName, label) in candidates) {
            val f = File(primary, dirName)
            if (f.exists() && f.isDirectory) {
                arr.put(JSONObject().apply {
                    put("label", label)
                    put("path", f.absolutePath)
                })
            }
        }
        return arr
    }

    private fun notifyMediaScanner(paths: List<String>) {
        if (paths.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(
                context,
                paths.toTypedArray(),
                null,
                null
            )
        }
    }

    @JavascriptInterface
    fun clearHashCache(): Int {
        val cache = SqliteHashCache(context)
        return try {
            val before = cache.count()
            cache.clear()
            before
        } catch (_: Exception) {
            0
        } finally {
            cache.close()
        }
    }

    private fun readCacheCount(): Int {
        val cache = SqliteHashCache(context)
        return try {
            cache.count()
        } catch (_: Exception) {
            0
        } finally {
            cache.close()
        }
    }

    private fun encodePathToken(path: String): String {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8))
    }

    private fun volumesJson(): JSONArray {
        val arr = JSONArray()
        for (v in volumeManager.listVolumes()) {
            arr.put(JSONObject().apply {
                put("id", v.id)
                put("label", v.label)
                put("path", v.path)
                put("isRemovable", v.isRemovable)
                put("totalBytes", v.totalBytes)
                put("freeBytes", v.freeBytes)
            })
        }
        return arr
    }

    private fun progressToJson(p: ScanProgress): JSONObject {
        return JSONObject().apply {
            put("state", p.state.id)
            put("scanMode", p.scanMode.id)
            put("scanModeLabel", p.scanMode.label)
            put("stage", p.stage.id)
            put("stageLabel", p.stage.label)
            put("currentFolder", p.currentFolder)
            put("currentFile", p.currentFile)
            put("filesScanned", p.filesScanned)
            put("candidatesFound", p.candidatesFound)
            put("hashedCount", p.hashedCount)
            put("hashTotal", p.hashTotal)
            put("bytesProcessed", p.bytesProcessed)
            put("bytesTotal", p.bytesTotal)
            put("stageStep", p.stageStep)
            put("stageTotal", p.stageTotal)
            put("isIndeterminate", p.isIndeterminate)
            put("percent", p.percent)
            put("speedBytesPerSec", p.speedBytesPerSec)
            put("etaSeconds", p.etaSeconds)
            put("groupCount", p.groupCount)
            put("totalWastedBytes", p.totalWastedBytes)
            put("cacheHits", p.cacheHits)
            put("skippedCount", p.skippedCount)
            put("errorMessage", p.errorMessage ?: JSONObject.NULL)
        }
    }

    private fun groupToJson(group: DuplicateGroup, favPaths: Set<String>, indexNumber: Int): JSONObject {
        return JSONObject().apply {
            put("id", group.id)
            put("indexNumber", indexNumber)
            put("hash", group.hash)
            put("matchMode", group.matchMode.id)
            put("matchModeLabel", group.matchMode.label)
            put("size", group.size)
            put("wastedBytes", group.wastedBytes)
            put("category", group.category.id)
            put("files", JSONArray().apply {
                group.files.forEach { file ->
                    val token = encodePathToken(file.path)
                    put(JSONObject().apply {
                        put("path", file.path)
                        put("name", file.name)
                        put("parentPath", file.parentPath)
                        put("size", file.size)
                        put("lastModified", file.lastModified)
                        put("category", file.category.id)
                        put("mimeType", file.mimeType)
                        put("isFavorite", file.path in favPaths)
                        put("thumbUrl", "/thumbs/$token?v=${file.size}_${file.lastModified}")
                        put("previewUrl", "/preview/$token")
                    })
                }
            })
        }
    }

    private fun binItemToJson(item: RecycleBinItem): JSONObject {
        val token = encodePathToken(item.binFilePath)
        return JSONObject().apply {
            put("id", item.id)
            put("originalPath", item.originalPath)
            put("fileName", item.fileName)
            put("size", item.size)
            put("originalLastModified", item.originalLastModified)
            put("deletedAt", item.deletedAt)
            put("hash", item.hash)
            put("volumeRoot", item.volumeRoot)
            put("category", item.category.id)
            put("thumbUrl", "/thumbs/$token?v=${item.size}_${item.originalLastModified}")
        }
    }

    private fun failuresToJson(failures: List<OperationFailure>): JSONArray {
        return JSONArray().apply {
            failures.forEach { f ->
                put(JSONObject().apply {
                    put("path", f.path)
                    put("reason", f.reason)
                })
            }
        }
    }

    private fun parseStringArray(json: String): List<String> {
        return runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { idx -> arr.getString(idx) }
        }.getOrDefault(emptyList())
    }
}
