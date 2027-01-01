package com.duplicatefinder.scan

import com.duplicatefinder.cache.HashCache
import com.duplicatefinder.cache.InMemoryHashCache
import com.duplicatefinder.hash.FileHasher
import com.duplicatefinder.hash.HashControl
import com.duplicatefinder.hash.NoOpHashControl
import com.duplicatefinder.hash.ScanCancelledException
import com.duplicatefinder.model.DuplicateGroup
import com.duplicatefinder.model.FileEntry
import com.duplicatefinder.model.ScanMode
import com.duplicatefinder.model.ScanProgress
import com.duplicatefinder.model.ScanStage
import com.duplicatefinder.model.ScanState
import com.duplicatefinder.util.FileClassifier
import java.io.File
import java.nio.file.Files
import java.util.Locale

class DuplicateScanner(
    private val hasher: FileHasher = FileHasher(),
    private val cache: HashCache = InMemoryHashCache(),
    private val recycleBinDirName: String = ".DuplicateFinderBin"
) {

    data class ScanResult(
        val groups: List<DuplicateGroup>,
        val scanMode: ScanMode,
        val filesScanned: Int,
        val skippedCount: Int,
        val cacheHits: Int,
        val totalWastedBytes: Long
    )

    private val defaultExcludedSegments = listOf(
        "/android/data",
        "/android/obb"
    )

    /**
     * Scans [roots] using one of the 4 user-selectable modes:
     * - [ScanMode.SIZE_ONLY]: Stage 1 only (group by exact file size)
     * - [ScanMode.PARTIAL_HASH]: Stage 2 (group by SHA-256 of first & last 64 KB)
     * - [ScanMode.FULL_HASH]: Stage 3 (compute full SHA-256 on every file directly)
     * - [ScanMode.MIXED_THREE_STAGE]: Full 3-stage pipeline (size -> partial 64 KB -> full SHA-256)
     */
    fun scan(
        roots: List<File>,
        excludedFolders: List<String> = emptyList(),
        scanMode: ScanMode = ScanMode.MIXED_THREE_STAGE,
        control: HashControl = NoOpHashControl,
        onProgress: (ScanProgress) -> Unit = {}
    ): ScanResult {
        val normalizedExcluded = excludedFolders
            .map { normalizePath(it) }
            .filter { it.isNotEmpty() }

        val allEntries = mutableListOf<FileEntry>()
        val bySize = HashMap<Long, MutableList<FileEntry>>()
        val seenFiles = HashSet<String>()
        val visitedDirs = HashSet<String>()
        var filesScanned = 0
        var skippedCount = 0
        var lastEmitMs = 0L

        fun emit(progress: ScanProgress, force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (force || now - lastEmitMs >= 100L) {
                lastEmitMs = now
                onProgress(progress.copy(scanMode = scanMode))
            }
        }

        // Traverse directories and collect non-empty regular files
        for (root in roots) {
            control.checkpoint()
            if (!root.exists() || !root.isDirectory || isSymlink(root)) {
                skippedCount++
                continue
            }
            val stack = ArrayDeque<File>()
            stack.add(root)

            while (stack.isNotEmpty()) {
                control.checkpoint()
                val dir = stack.removeLast()
                val normalizedDir = normalizePath(dir.absolutePath)
                if (shouldSkipDirectory(normalizedDir, normalizedExcluded)) {
                    skippedCount++
                    continue
                }
                val canonicalDir = runCatching { dir.canonicalPath }.getOrNull() ?: continue
                if (!visitedDirs.add(canonicalDir)) continue

                emit(
                    ScanProgress(
                        state = ScanState.SCANNING,
                        stage = ScanStage.WALKING,
                        currentFolder = dir.absolutePath,
                        filesScanned = filesScanned,
                        skippedCount = skippedCount,
                        percent = 5
                    )
                )

                val children = dir.listFiles()
                if (children == null) {
                    skippedCount++
                    continue
                }

                for (child in children) {
                    control.checkpoint()
                    if (isSymlink(child)) {
                        skippedCount++
                        continue
                    }
                    if (child.isDirectory) {
                        val childNorm = normalizePath(child.absolutePath)
                        if (shouldSkipDirectory(childNorm, normalizedExcluded)) {
                            skippedCount++
                        } else {
                            stack.add(child)
                        }
                    } else if (child.isFile) {
                        val size = child.length()
                        if (size <= 0L) {
                            skippedCount++
                            continue
                        }
                        val absPath = child.absolutePath
                        val canonicalFile = runCatching { child.canonicalPath }.getOrDefault(absPath)
                        if (!seenFiles.add(canonicalFile)) continue

                        filesScanned++
                        val entry = FileEntry(
                            path = absPath,
                            name = child.name,
                            parentPath = child.parent ?: "",
                            size = size,
                            lastModified = child.lastModified(),
                            category = FileClassifier.categoryOf(child.name),
                            mimeType = FileClassifier.mimeTypeOf(child.name)
                        )
                        allEntries.add(entry)
                        bySize.getOrPut(size) { mutableListOf() }.add(entry)
                        if (filesScanned % 40 == 0) {
                            emit(
                                ScanProgress(
                                    state = ScanState.SCANNING,
                                    stage = ScanStage.WALKING,
                                    currentFolder = dir.absolutePath,
                                    filesScanned = filesScanned,
                                    skippedCount = skippedCount,
                                    percent = 12
                                )
                            )
                        }
                    }
                }
            }
        }

        // Mode 1: Size only
        if (scanMode == ScanMode.SIZE_ONLY) {
            emit(
                ScanProgress(
                    state = ScanState.SCANNING,
                    stage = ScanStage.SIZE_MATCH,
                    filesScanned = filesScanned,
                    skippedCount = skippedCount,
                    percent = 70
                ),
                force = true
            )
            val groups = buildGroups(
                buckets = bySize.entries.associate { (sz, list) -> "size:$sz" to list },
                matchMode = ScanMode.SIZE_ONLY
            )
            return finish(groups, scanMode, filesScanned, skippedCount, 0, ::emit)
        }

        val sizeCandidates = bySize.values.filter { it.size >= 2 }.flatten()
        if (scanMode != ScanMode.FULL_HASH && sizeCandidates.isEmpty()) {
            return finish(emptyList(), scanMode, filesScanned, skippedCount, 0, ::emit)
        }

        var cacheHits = 0

        // Mode 3: Full SHA-256 directly on every file
        if (scanMode == ScanMode.FULL_HASH) {
            val targets = allEntries
            if (targets.isEmpty()) {
                return finish(emptyList(), scanMode, filesScanned, skippedCount, 0, ::emit)
            }
            val byFull = HashMap<String, MutableList<FileEntry>>()
            emit(
                ScanProgress(
                    state = ScanState.SCANNING,
                    stage = ScanStage.FULL_HASH,
                    filesScanned = filesScanned,
                    candidatesFound = targets.size,
                    hashedCount = 0,
                    hashTotal = targets.size,
                    skippedCount = skippedCount,
                    percent = 15
                ),
                force = true
            )
            var done = 0
            for (entry in targets) {
                control.checkpoint()
                done++
                val file = File(entry.path)
                if (!file.exists() || !file.canRead() || isSymlink(file)) {
                    skippedCount++
                    continue
                }
                val cached = cache.get(entry.path, entry.size, entry.lastModified)
                val full = try {
                    if (cached?.fullHash != null) {
                        cacheHits++
                        cached.fullHash
                    } else {
                        val computed = hasher.fullHash(file, control)
                        cache.putFull(entry.path, entry.size, entry.lastModified, cached?.partialHash, computed)
                        computed
                    }
                } catch (e: ScanCancelledException) {
                    throw e
                } catch (_: Exception) {
                    skippedCount++
                    continue
                }
                val updated = entry.copy(fullHash = full)
                byFull.getOrPut(full) { mutableListOf() }.add(updated)
                val pct = 15 + ((done.toFloat() / targets.size) * 83f).toInt()
                emit(
                    ScanProgress(
                        state = ScanState.SCANNING,
                        stage = ScanStage.FULL_HASH,
                        currentFolder = entry.parentPath,
                        filesScanned = filesScanned,
                        candidatesFound = targets.size,
                        hashedCount = done,
                        hashTotal = targets.size,
                        cacheHits = cacheHits,
                        skippedCount = skippedCount,
                        percent = pct.coerceIn(15, 98)
                    )
                )
            }
            val groups = buildGroups(byFull, ScanMode.FULL_HASH)
            return finish(groups, scanMode, filesScanned, skippedCount, cacheHits, ::emit)
        }

        // Stage 2 (used by PARTIAL_HASH and MIXED_THREE_STAGE)
        var partialDone = 0
        val byPartial = HashMap<String, MutableList<FileEntry>>()
        val partialEndPct = if (scanMode == ScanMode.PARTIAL_HASH) 98 else 50
        emit(
            ScanProgress(
                state = ScanState.SCANNING,
                stage = ScanStage.PARTIAL_HASH,
                filesScanned = filesScanned,
                candidatesFound = sizeCandidates.size,
                hashedCount = 0,
                hashTotal = sizeCandidates.size,
                cacheHits = cacheHits,
                skippedCount = skippedCount,
                percent = 15
            ),
            force = true
        )

        for (entry in sizeCandidates) {
            control.checkpoint()
            partialDone++
            val file = File(entry.path)
            if (!file.exists() || !file.canRead() || isSymlink(file)) {
                skippedCount++
                continue
            }
            val cached = cache.get(entry.path, entry.size, entry.lastModified)
            val partial = try {
                if (cached?.partialHash != null) {
                    cacheHits++
                    cached.partialHash
                } else {
                    val computed = hasher.partialHash(file, control)
                    cache.putPartial(entry.path, entry.size, entry.lastModified, computed)
                    computed
                }
            } catch (e: ScanCancelledException) {
                throw e
            } catch (_: Exception) {
                skippedCount++
                continue
            }

            val updated = entry.copy(partialHash = partial)
            byPartial.getOrPut("partial:$partial") { mutableListOf() }.add(updated)

            val span = (partialEndPct - 15).toFloat()
            val pct = 15 + ((partialDone.toFloat() / sizeCandidates.size) * span).toInt()
            emit(
                ScanProgress(
                    state = ScanState.SCANNING,
                    stage = ScanStage.PARTIAL_HASH,
                    currentFolder = entry.parentPath,
                    filesScanned = filesScanned,
                    candidatesFound = sizeCandidates.size,
                    hashedCount = partialDone,
                    hashTotal = sizeCandidates.size,
                    cacheHits = cacheHits,
                    skippedCount = skippedCount,
                    percent = pct.coerceIn(15, partialEndPct)
                )
            )
        }

        // Mode 2: Partial hash only
        if (scanMode == ScanMode.PARTIAL_HASH) {
            val groups = buildGroups(byPartial, ScanMode.PARTIAL_HASH)
            return finish(groups, scanMode, filesScanned, skippedCount, cacheHits, ::emit)
        }

        // Mode 4 (Mixed 3-stage): Stage 3 full SHA-256 verification on partial matches
        val partialCandidates = byPartial.values.filter { it.size >= 2 }.flatten()
        if (partialCandidates.isEmpty()) {
            return finish(emptyList(), scanMode, filesScanned, skippedCount, cacheHits, ::emit)
        }

        var fullDone = 0
        val byFull = HashMap<String, MutableList<FileEntry>>()
        emit(
            ScanProgress(
                state = ScanState.SCANNING,
                stage = ScanStage.FULL_HASH,
                filesScanned = filesScanned,
                candidatesFound = partialCandidates.size,
                hashedCount = 0,
                hashTotal = partialCandidates.size,
                cacheHits = cacheHits,
                skippedCount = skippedCount,
                percent = 50
            ),
            force = true
        )

        for (entry in partialCandidates) {
            control.checkpoint()
            fullDone++
            val file = File(entry.path)
            if (!file.exists() || !file.canRead() || isSymlink(file)) {
                skippedCount++
                continue
            }
            val cached = cache.get(entry.path, entry.size, entry.lastModified)
            val full = try {
                if (cached?.fullHash != null) {
                    cacheHits++
                    cached.fullHash
                } else {
                    val computed = hasher.fullHash(file, control)
                    cache.putFull(entry.path, entry.size, entry.lastModified, entry.partialHash, computed)
                    computed
                }
            } catch (e: ScanCancelledException) {
                throw e
            } catch (_: Exception) {
                skippedCount++
                continue
            }

            val updated = entry.copy(fullHash = full)
            byFull.getOrPut(full) { mutableListOf() }.add(updated)

            val pct = 50 + ((fullDone.toFloat() / partialCandidates.size) * 48f).toInt()
            emit(
                ScanProgress(
                    state = ScanState.SCANNING,
                    stage = ScanStage.FULL_HASH,
                    currentFolder = entry.parentPath,
                    filesScanned = filesScanned,
                    candidatesFound = partialCandidates.size,
                    hashedCount = fullDone,
                    hashTotal = partialCandidates.size,
                    cacheHits = cacheHits,
                    skippedCount = skippedCount,
                    percent = pct.coerceIn(50, 98)
                )
            )
        }

        val groups = buildGroups(byFull, ScanMode.MIXED_THREE_STAGE)
        return finish(groups, scanMode, filesScanned, skippedCount, cacheHits, ::emit)
    }

    private fun buildGroups(
        buckets: Map<String, List<FileEntry>>,
        matchMode: ScanMode
    ): List<DuplicateGroup> {
        return buckets.entries
            .filter { it.value.size >= 2 }
            .map { (keyHash, entries) ->
                val sortedFiles = entries.sortedWith(
                    compareBy<FileEntry> { it.lastModified }.thenBy { it.path }
                )
                val first = sortedFiles.first()
                val wasted = first.size * (sortedFiles.size - 1)
                DuplicateGroup(
                    id = "${matchMode.id}-${first.size}-$keyHash",
                    hash = keyHash,
                    size = first.size,
                    wastedBytes = wasted,
                    category = first.category,
                    files = sortedFiles,
                    matchMode = matchMode
                )
            }
            .sortedByDescending { it.wastedBytes }
    }

    private fun finish(
        groups: List<DuplicateGroup>,
        scanMode: ScanMode,
        filesScanned: Int,
        skippedCount: Int,
        cacheHits: Int,
        emit: (ScanProgress, Boolean) -> Unit
    ): ScanResult {
        val totalWasted = groups.sumOf { it.wastedBytes }
        emit(
            ScanProgress(
                state = ScanState.COMPLETED,
                scanMode = scanMode,
                stage = ScanStage.DONE,
                filesScanned = filesScanned,
                groupCount = groups.size,
                totalWastedBytes = totalWasted,
                cacheHits = cacheHits,
                skippedCount = skippedCount,
                percent = 100
            ),
            true
        )
        return ScanResult(
            groups = groups,
            scanMode = scanMode,
            filesScanned = filesScanned,
            skippedCount = skippedCount,
            cacheHits = cacheHits,
            totalWastedBytes = totalWasted
        )
    }

    internal fun shouldSkipDirectory(normalizedPath: String, excludedFolders: List<String>): Boolean {
        val lower = normalizedPath.lowercase(Locale.ROOT)
        val binSegment = "/${recycleBinDirName.lowercase(Locale.ROOT)}"
        if (lower.endsWith(binSegment) || lower.contains("$binSegment/")) {
            return true
        }
        for (segment in defaultExcludedSegments) {
            if (lower.endsWith(segment) || lower.contains("$segment/")) {
                return true
            }
        }
        for (excluded in excludedFolders) {
            val exLower = excluded.lowercase(Locale.ROOT)
            if (lower == exLower || lower.startsWith("$exLower/")) {
                return true
            }
        }
        return false
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            false
        }
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/').trimEnd('/')
    }
}
