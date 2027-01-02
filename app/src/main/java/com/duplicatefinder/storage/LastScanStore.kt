package com.duplicatefinder.storage

import android.content.Context
import com.duplicatefinder.model.DuplicateGroup
import com.duplicatefinder.model.FileCategory
import com.duplicatefinder.model.FileEntry
import com.duplicatefinder.model.ScanMode
import com.duplicatefinder.model.ScanProgress
import com.duplicatefinder.model.ScanStage
import com.duplicatefinder.model.ScanState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persists the most recent completed scan result in app-internal storage (`last_scan.json`)
 * so users keep their duplicate groups even if Android reclaims the app process in the background.
 */
class LastScanStore(context: Context) {

    private val file = File(context.filesDir, FILE_NAME)
    private val tempFile = File(context.filesDir, "$FILE_NAME.tmp")

    companion object {
        private const val FILE_NAME = "last_scan.json"
        private const val VERSION = 1
    }

    data class Snapshot(
        val progress: ScanProgress,
        val groups: List<DuplicateGroup>
    )

    fun save(progress: ScanProgress, groups: List<DuplicateGroup>) {
        runCatching {
            val root = JSONObject().apply {
                put("version", VERSION)
                put("scanMode", progress.scanMode.id)
                put("filesScanned", progress.filesScanned)
                put("skippedCount", progress.skippedCount)
                put("cacheHits", progress.cacheHits)
                put("totalWastedBytes", groups.sumOf { it.wastedBytes })
                put("groups", JSONArray().apply {
                    for (g in groups) {
                        put(JSONObject().apply {
                            put("id", g.id)
                            put("hash", g.hash)
                            put("size", g.size)
                            put("wastedBytes", g.wastedBytes)
                            put("category", g.category.id)
                            put("matchMode", g.matchMode.id)
                            put("files", JSONArray().apply {
                                for (f in g.files) {
                                    put(JSONObject().apply {
                                        put("path", f.path)
                                        put("name", f.name)
                                        put("parentPath", f.parentPath)
                                        put("size", f.size)
                                        put("lastModified", f.lastModified)
                                        put("category", f.category.id)
                                        put("mimeType", f.mimeType)
                                        if (f.partialHash != null) put("partialHash", f.partialHash)
                                        if (f.fullHash != null) put("fullHash", f.fullHash)
                                    })
                                }
                            })
                        })
                    }
                })
            }
            tempFile.writeText(root.toString(), Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tempFile.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tempFile.delete()
            }
        }
    }

    fun load(): Snapshot? {
        if (!file.exists() || !file.canRead()) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val scanMode = ScanMode.fromId(root.optString("scanMode"))
            val groupsArr = root.optJSONArray("groups") ?: JSONArray()
            val groups = ArrayList<DuplicateGroup>(groupsArr.length())

            for (i in 0 until groupsArr.length()) {
                val gObj = groupsArr.getJSONObject(i)
                val filesArr = gObj.optJSONArray("files") ?: JSONArray()
                val files = ArrayList<FileEntry>(filesArr.length())
                for (j in 0 until filesArr.length()) {
                    val fObj = filesArr.getJSONObject(j)
                    val path = fObj.optString("path")
                    if (path.isEmpty()) continue
                    val cat = FileCategory.entries.firstOrNull { it.id == fObj.optString("category") }
                        ?: FileCategory.OTHERS
                    files.add(
                        FileEntry(
                            path = path,
                            name = fObj.optString("name", path.substringAfterLast('/')),
                            parentPath = fObj.optString("parentPath", ""),
                            size = fObj.optLong("size", 0L),
                            lastModified = fObj.optLong("lastModified", 0L),
                            category = cat,
                            mimeType = fObj.optString("mimeType", "application/octet-stream"),
                            partialHash = if (fObj.isNull("partialHash")) null else fObj.optString("partialHash"),
                            fullHash = if (fObj.isNull("fullHash")) null else fObj.optString("fullHash")
                        )
                    )
                }
                if (files.size < 2) continue
                val gCat = FileCategory.entries.firstOrNull { it.id == gObj.optString("category") }
                    ?: FileCategory.OTHERS
                val size = gObj.optLong("size", files[0].size)
                groups.add(
                    DuplicateGroup(
                        id = gObj.optString("id"),
                        hash = gObj.optString("hash"),
                        size = size,
                        wastedBytes = size * (files.size - 1),
                        category = gCat,
                        files = files,
                        matchMode = ScanMode.fromId(gObj.optString("matchMode", scanMode.id))
                    )
                )
            }

            val totalWasted = groups.sumOf { it.wastedBytes }
            val progress = ScanProgress(
                state = ScanState.COMPLETED,
                scanMode = scanMode,
                stage = ScanStage.DONE,
                filesScanned = root.optInt("filesScanned", 0),
                skippedCount = root.optInt("skippedCount", 0),
                cacheHits = root.optInt("cacheHits", 0),
                groupCount = groups.size,
                totalWastedBytes = totalWasted,
                percent = 100
            )
            Snapshot(progress = progress, groups = groups)
        }.getOrNull()
    }

    fun clear() {
        runCatching {
            if (file.exists()) file.delete()
            if (tempFile.exists()) tempFile.delete()
        }
    }
}
