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
     *
     * Progress reflects actual work:
     * - Directory walk reports indeterminate activity plus real scanned count & bytes discovered.
     * - Hashing stages report real byte-weighted percentages, active filename, item count, and
     *   in-file streaming byte updates so large files move the bar smoothly.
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

        val stageTotal = when (scanMode) {
            ScanMode.SIZE_ONLY -> 1
            ScanMode.PARTIAL_HASH -> 2
            ScanMode.FULL_HASH -> 2
            ScanMode.MIXED_THREE_STAGE -> 3
        }

        val allEntries = mutableListOf<FileEntry>()
        val bySize = HashMap<Long, MutableList<FileEntry>>()
        val seenFiles = HashSet<String>()
        val visitedDirs = HashSet<String>()
        var filesScanned = 0
        var skippedCount = 0
        var bytesDiscovered = 0L
        var lastEmitMs = 0L

        fun emit(progress: ScanProgress, force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (force || now - lastEmitMs >= 100L) {
                lastEmitMs = now
                onProgress(progress.copy(scanMode = scanMode, stageTotal = stageTotal))
            }
        }

        // Phase 1: Traverse directories (total file count is unknown, so mark indeterminate)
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
                        bytesProcessed = bytesDiscovered,
                        stageStep = 1,
                        stageTotal = stageTotal,
                        isIndeterminate = true,
                        skippedCount = skippedCount,
                        percent = 0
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
                        bytesDiscovered += size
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
                        if (filesScanned % 25 == 0) {
                            emit(
                                ScanProgress(
                                    state = ScanState.SCANNING,
                                    stage = ScanStage.WALKING,
                                    currentFolder = dir.absolutePath,
                                    filesScanned = filesScanned,
                                    bytesProcessed = bytesDiscovered,
                                    stageStep = 1,
                                    stageTotal = stageTotal,
                                    isIndeterminate = true,
                                    skippedCount = skippedCount,
                                    percent = 0
                                )
                            )
                        }
                    }
                }
            }
        }

        // Mode 1: Size only (real bucket grouping progress)
        if (scanMode == ScanMode.SIZE_ONLY) {
            val totalBuckets = bySize.size.coerceAtLeast(1)
            val buckets = HashMap<String, List<FileEntry>>(bySize.size)
            var processedBuckets = 0
            for ((sz, list) in bySize.entries) {
                control.checkpoint()
                buckets["size:$sz"] = list
                processedBuckets++
                val pct = ((processedBuckets.toDouble() / totalBuckets) * 100.0).toInt().coerceIn(0, 99)
                emit(
                    ScanProgress(
                        state = ScanState.SCANNING,
                        stage = ScanStage.SIZE_MATCH,
                        filesScanned = filesScanned,
                        hashedCount = processedBuckets,
                        hashTotal = totalBuckets,
                        bytesProcessed = bytesDiscovered,
                        bytesTotal = bytesDiscovered,
                        stageStep = 1,
                        stageTotal = 1,
                        isIndeterminate = false,
                        skippedCount = skippedCount,
                        percent = pct
                    )
                )
            }
            val groups = buildGroups(buckets = buckets, matchMode = ScanMode.SIZE_ONLY)
            return finish(groups, scanMode, filesScanned, skippedCount, 0, bytesDiscovered, stageTotal, ::emit)
        }

        val sizeCandidates = bySize.values.filter { it.size >= 2 }.flatten()
        if (scanMode != ScanMode.FULL_HASH && sizeCandidates.isEmpty()) {
            return finish(emptyList(), scanMode, filesScanned, skippedCount, 0, bytesDiscovered, stageTotal, ::emit)
        }

        var cacheHits = 0

        // Mode 3: Full SHA-256 directly on every file (real streaming byte progress 0..99%)
        if (scanMode == ScanMode.FULL_HASH) {
            val targets = allEntries
            if (targets.isEmpty()) {
                return finish(emptyList(), scanMode, filesScanned, skippedCount, 0, 0L, stageTotal, ::emit)
            }
            val totalBytes = targets.sumOf { it.size }.coerceAtLeast(1L)
            var processedBytes = 0L
            val byFull = HashMap<String, MutableList<FileEntry>>()

            emit(
                ScanProgress(
                    state = ScanState.SCANNING,
                    stage = ScanStage.FULL_HASH,
                    filesScanned = filesScanned,
                    candidatesFound = targets.size,
                    hashedCount = 0,
                    hashTotal = targets.size,
                    bytesProcessed = 0L,
                    bytesTotal = totalBytes,
                    stageStep = 2,
                    stageTotal = stageTotal,
                    isIndeterminate = false,
                    skippedCount = skippedCount,
                    percent = 0
                ),
                force = true
            )

            var done = 0
            for (entry in targets) {
                control.checkpoint()
                val file = File(entry.path)
                if (!file.exists() || !file.canRead() || isSymlink(file)) {
                    skippedCount++
                    done++
                    processedBytes += entry.size
                    continue
                }
                val cached = cache.get(entry.path, entry.size, entry.lastModified)
                val full = try {
                    if (cached?.fullHash != null) {
                        cacheHits++
                        processedBytes += entry.size
                        cached.fullHash
                    } else {
                        val computed = hasher.fullHash(file, control) { chunk ->
                            processedBytes += chunk
                            val pct = ((processedBytes.toDouble() / totalBytes) * 100.0)
                                .toInt()
                                .coerceIn(0, 99)
                            emit(
                                ScanProgress(
                                    state = ScanState.SCANNING,
                                    stage = ScanStage.FULL_HASH,
                                    currentFolder = entry.parentPath,
                                    currentFile = entry.name,
                                    filesScanned = filesScanned,
                                    candidatesFound = targets.size,
                                    hashedCount = done,
                                    hashTotal = targets.size,
                                    bytesProcessed = processedBytes.coerceAtMost(totalBytes),
                                    bytesTotal = totalBytes,
                                    stageStep = 2,
                                    stageTotal = stageTotal,
                                    isIndeterminate = false,
                                    cacheHits = cacheHits,
                                    skippedCount = skippedCount,
                                    percent = pct
                                )
                            )
                        }
                        cache.putFull(entry.path, entry.size, entry.lastModified, cached?.partialHash, computed)
                        computed
                    }
                } catch (e: ScanCancelledException) {
                    throw e
                } catch (_: Exception) {
                    skippedCount++
                    done++
                    continue
                }
                done++
                val updated = entry.copy(fullHash = full)
                byFull.getOrPut(full) { mutableListOf() }.add(updated)
                val pct = ((processedBytes.toDouble() / totalBytes) * 100.0).toInt().coerceIn(0, 99)
                emit(
                    ScanProgress(
                        state = ScanState.SCANNING,
                        stage = ScanStage.FULL_HASH,
                        currentFolder = entry.parentPath,
                        currentFile = entry.name,
                        filesScanned = filesScanned,
                        candidatesFound = targets.size,
                        hashedCount = done,
                        hashTotal = targets.size,
                        bytesProcessed = processedBytes.coerceAtMost(totalBytes),
                        bytesTotal = totalBytes,
                        stageStep = 2,
                        stageTotal = stageTotal,
                        isIndeterminate = false,
                        cacheHits = cacheHits,
                        skippedCount = skippedCount,
                        percent = pct
                    ),
                    force = done == targets.size
                )
            }
            val groups = buildGroups(byFull, ScanMode.FULL_HASH)
            return finish(groups, scanMode, filesScanned, skippedCount, cacheHits, totalBytes, stageTotal, ::emit)
        }

        // Stage 2 (used by PARTIAL_HASH and MIXED_THREE_STAGE)
        val partialTotalBytes = sizeCandidates.sumOf { minOf(it.size, FileHasher.FULL_THRESHOLD) }.coerceAtLeast(1L)
        var partialProcessedBytes = 0L
        var partialDone = 0
        val byPartial = HashMap<String, MutableList<FileEntry>>()
        val partialStartPct = 0
        val partialEndPct = if (scanMode == ScanMode.PARTIAL_HASH) 99 else 35

        emit(
            ScanProgress(
                state = ScanState.SCANNING,
                stage = ScanStage.PARTIAL_HASH,
                filesScanned = filesScanned,
                candidatesFound = sizeCandidates.size,
                hashedCount = 0,
                hashTotal = sizeCandidates.size,
                bytesProcessed = 0L,
                bytesTotal = partialTotalBytes,
                stageStep = 2,
                stageTotal = stageTotal,
                isIndeterminate = false,
                cacheHits = cacheHits,
                skippedCount = skippedCount,
                percent = partialStartPct
            ),
            force = true
        )

        for (entry in sizeCandidates) {
            control.checkpoint()
            val weightBytes = minOf(entry.size, FileHasher.FULL_THRESHOLD)
            val file = File(entry.path)
            if (!file.exists() || !file.canRead() || isSymlink(file)) {
                skippedCount++
                partialDone++
                partialProcessedBytes += weightBytes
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
                partialDone++
                partialProcessedBytes += weightBytes
                continue
            }

            partialDone++
            partialProcessedBytes += weightBytes
            val updated = entry.copy(partialHash = partial)
            byPartial.getOrPut("partial:$partial") { mutableListOf() }.add(updated)

            val ratio = (partialProcessedBytes.toDouble() / partialTotalBytes).coerceIn(0.0, 1.0)
            val pct = (partialStartPct + ratio * (partialEndPct - partialStartPct)).toInt().coerceIn(partialStartPct, partialEndPct)
            emit(
                ScanProgress(
                    state = ScanState.SCANNING,
                    stage = ScanStage.PARTIAL_HASH,
                    currentFolder = entry.parentPath,
                    currentFile = entry.name,
                    filesScanned = filesScanned,
                    candidatesFound = sizeCandidates.size,
                    hashedCount = partialDone,
                    hashTotal = sizeCandidates.size,
                    bytesProcessed = partialProcessedBytes.coerceAtMost(partialTotalBytes),
                    bytesTotal = partialTotalBytes,
                    stageStep = 2,
                    stageTotal = stageTotal,
                    isIndeterminate = false,
                    cacheHits = cacheHits,
                    skippedCount = skippedCount,
                    percent = pct
                ),
                force = partialDone == sizeCandidates.size
            )
        }

        // Mode 2: Partial hash only
        if (scanMode == ScanMode.PARTIAL_HASH) {
            val groups = buildGroups(byPartial, ScanMode.PARTIAL_HASH)
            return finish(groups, scanMode, filesScanned, skippedCount, cacheHits, partialTotalBytes, stageTotal, ::emit)
        }

        // Mode 4 (Mixed 3-stage): Stage 3 full SHA-256 verification on partial matches (real streaming bytes 35..99%)
        val partialCandidates = byPartial.values.filter { it.size >= 2 }.flatten()
        if (partialCandidates.isEmpty()) {
            return finish(emptyList(), scanMode, filesScanned, skippedCount, cacheHits, partialTotalBytes, stageTotal, ::emit)
        }

        val fullTotalBytes = partialCandidates.sumOf { it.size }.coerceAtLeast(1L)
        var fullProcessedBytes = 0L
        var fullDone = 0
        val byFull = HashMap<String, MutableList<FileEntry>>()
        val fullStartPct = 35
        val fullEndPct = 99

        emit(
            ScanProgress(
                state = ScanState.SCANNING,
                stage = ScanStage.FULL_HASH,
                filesScanned = filesScanned,
                candidatesFound = partialCandidates.size,
                hashedCount = 0,
                hashTotal = partialCandidates.size,
                bytesProcessed = 0L,
                bytesTotal = fullTotalBytes,
                stageStep = 3,
                stageTotal = stageTotal,
                isIndeterminate = false,
                cacheHits = cacheHits,
                skippedCount = skippedCount,
                percent = fullStartPct
            ),
            force = true
        )

        for (entry in partialCandidates) {
            control.checkpoint()
            val file = File(entry.path)
            if (!file.exists() || !file.canRead() || isSymlink(file)) {
                skippedCount++
                fullDone++
                fullProcessedBytes += entry.size
                continue
            }
            val cached = cache.get(entry.path, entry.size, entry.lastModified)
            val full = try {
                if (cached?.fullHash != null) {
                    cacheHits++
                    fullProcessedBytes += entry.size
                    cached.fullHash
                } else {
                    val computed = hasher.fullHash(file, control) { chunk ->
                        fullProcessedBytes += chunk
                        val ratio = (fullProcessedBytes.toDouble() / fullTotalBytes).coerceIn(0.0, 1.0)
                        val pct = (fullStartPct + ratio * (fullEndPct - fullStartPct)).toInt().coerceIn(fullStartPct, fullEndPct)
                        emit(
                            ScanProgress(
                                state = ScanState.SCANNING,
                                stage = ScanStage.FULL_HASH,
                                currentFolder = entry.parentPath,
                                currentFile = entry.name,
                                filesScanned = filesScanned,
                                candidatesFound = partialCandidates.size,
                                hashedCount = fullDone,
                                hashTotal = partialCandidates.size,
                                bytesProcessed = fullProcessedBytes.coerceAtMost(fullTotalBytes),
                                bytesTotal = fullTotalBytes,
                                stageStep = 3,
                                stageTotal = stageTotal,
                                isIndeterminate = false,
                                cacheHits = cacheHits,
                                skippedCount = skippedCount,
                                percent = pct
                            )
                        )
                    }
                    cache.putFull(entry.path, entry.size, entry.lastModified, entry.partialHash, computed)
                    computed
                }
            } catch (e: ScanCancelledException) {
                throw e
            } catch (_: Exception) {
                skippedCount++
                fullDone++
                continue
            }

            fullDone++
            val updated = entry.copy(fullHash = full)
            byFull.getOrPut(full) { mutableListOf() }.add(updated)

            val ratio = (fullProcessedBytes.toDouble() / fullTotalBytes).coerceIn(0.0, 1.0)
            val pct = (fullStartPct + ratio * (fullEndPct - fullStartPct)).toInt().coerceIn(fullStartPct, fullEndPct)
            emit(
                ScanProgress(
                    state = ScanState.SCANNING,
                    stage = ScanStage.FULL_HASH,
                    currentFolder = entry.parentPath,
                    currentFile = entry.name,
                    filesScanned = filesScanned,
                    candidatesFound = partialCandidates.size,
                    hashedCount = fullDone,
                    hashTotal = partialCandidates.size,
                    bytesProcessed = fullProcessedBytes.coerceAtMost(fullTotalBytes),
                    bytesTotal = fullTotalBytes,
                    stageStep = 3,
                    stageTotal = stageTotal,
                    isIndeterminate = false,
                    cacheHits = cacheHits,
                    skippedCount = skippedCount,
                    percent = pct
                ),
                force = fullDone == partialCandidates.size
            )
        }

        val groups = buildGroups(byFull, ScanMode.MIXED_THREE_STAGE)
        return finish(groups, scanMode, filesScanned, skippedCount, cacheHits, fullTotalBytes, stageTotal, ::emit)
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
        totalBytes: Long,
        stageTotal: Int,
        emit: (ScanProgress, Boolean) -> Unit
    ): ScanResult {
        val totalWasted = groups.sumOf { it.wastedBytes }
        emit(
            ScanProgress(
                state = ScanState.COMPLETED,
                scanMode = scanMode,
                stage = ScanStage.DONE,
                filesScanned = filesScanned,
                bytesProcessed = totalBytes,
                bytesTotal = totalBytes,
                stageStep = stageTotal,
                stageTotal = stageTotal,
                isIndeterminate = false,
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
