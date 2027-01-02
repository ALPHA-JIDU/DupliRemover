package com.duplicatefinder.model

enum class FileCategory(val id: String) {
    PHOTOS("photos"),
    VIDEOS("videos"),
    AUDIO("audio"),
    DOCUMENTS("documents"),
    APKS("apks"),
    OTHERS("others")
}

enum class ScanState(val id: String) {
    IDLE("idle"),
    SCANNING("scanning"),
    PAUSED("paused"),
    COMPLETED("completed"),
    CANCELLED("cancelled"),
    ERROR("error")
}

enum class ScanMode(val id: String, val label: String) {
    SIZE_ONLY("size_only", "Size only"),
    PARTIAL_HASH("partial_hash", "Head & tail 64 KB"),
    FULL_HASH("full_hash", "Full SHA-256"),
    MIXED_THREE_STAGE("mixed", "All 3 stages");

    companion object {
        fun fromId(id: String?): ScanMode {
            return entries.firstOrNull { it.id == id } ?: MIXED_THREE_STAGE
        }
    }
}

enum class ScanStage(val id: String, val label: String) {
    WALKING("walking", "Scanning folders"),
    SIZE_MATCH("size_match", "Grouping by file size"),
    PARTIAL_HASH("partial_hash", "Comparing file heads & tails"),
    FULL_HASH("full_hash", "Verifying SHA-256 checksums"),
    DONE("done", "Finished")
}

data class FileEntry(
    val path: String,
    val name: String,
    val parentPath: String,
    val size: Long,
    val lastModified: Long,
    val category: FileCategory,
    val mimeType: String,
    val partialHash: String? = null,
    val fullHash: String? = null
)

data class FavoriteFile(
    val path: String,
    val name: String,
    val parentPath: String,
    val size: Long,
    val lastModified: Long,
    val category: FileCategory,
    val mimeType: String,
    val savedAt: Long
)

data class DuplicateGroup(
    val id: String,
    val hash: String,
    val size: Long,
    val wastedBytes: Long,
    val category: FileCategory,
    val files: List<FileEntry>,
    val matchMode: ScanMode = ScanMode.MIXED_THREE_STAGE
)

data class ScanProgress(
    val state: ScanState = ScanState.IDLE,
    val scanMode: ScanMode = ScanMode.MIXED_THREE_STAGE,
    val stage: ScanStage = ScanStage.WALKING,
    val currentFolder: String = "",
    val currentFile: String = "",
    val filesScanned: Int = 0,
    val candidatesFound: Int = 0,
    val hashedCount: Int = 0,
    val hashTotal: Int = 0,
    val bytesProcessed: Long = 0L,
    val bytesTotal: Long = 0L,
    val stageStep: Int = 1,
    val stageTotal: Int = 1,
    val isIndeterminate: Boolean = false,
    val percent: Int = 0,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val groupCount: Int = 0,
    val totalWastedBytes: Long = 0L,
    val cacheHits: Int = 0,
    val skippedCount: Int = 0,
    val errorMessage: String? = null
)

data class VolumeInfo(
    val id: String,
    val label: String,
    val path: String,
    val isRemovable: Boolean,
    val totalBytes: Long,
    val freeBytes: Long
)

data class RecycleBinItem(
    val id: String,
    val originalPath: String,
    val fileName: String,
    val size: Long,
    val originalLastModified: Long,
    val deletedAt: Long,
    val hash: String,
    val volumeRoot: String,
    val binFilePath: String,
    val category: FileCategory
)

data class OperationFailure(
    val path: String,
    val reason: String
)

data class MoveToBinResult(
    val movedCount: Int,
    val freedBytes: Long,
    val preservedCopies: List<String>,
    val failures: List<OperationFailure>,
    val updatedGroups: List<DuplicateGroup>
)

data class RestoreItemResult(
    val id: String,
    val originalPath: String,
    val restoredPath: String,
    val renamedOnConflict: Boolean
)

data class RestoreBatchResult(
    val restored: List<RestoreItemResult>,
    val failures: List<OperationFailure>
)

data class DeleteForeverResult(
    val deletedCount: Int,
    val failures: List<OperationFailure>
)
