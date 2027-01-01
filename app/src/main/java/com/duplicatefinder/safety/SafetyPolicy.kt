package com.duplicatefinder.safety

import com.duplicatefinder.hash.FileHasher
import com.duplicatefinder.model.DuplicateGroup
import com.duplicatefinder.model.FileEntry
import com.duplicatefinder.model.OperationFailure
import java.io.File
import java.nio.file.Files

data class ValidatedRemovalPlan(
    val approvedEntries: List<Pair<DuplicateGroup, FileEntry>>,
    val preservedCopies: List<String>,
    val failures: List<OperationFailure>
)

/**
 * Enforces safety invariants in Kotlin before any file can be moved to the recycle bin:
 * 1) At least one copy in every duplicate group must always remain untouched.
 * 2) Before removing a candidate, re-verify that it still exists, is unchanged (size, mtime),
 *    and matches the exact full SHA-256 hash of the verified kept copy (even if the group
 *    originated from a Size-only or Partial 64 KB scan).
 */
class SafetyPolicy(
    private val hasher: FileHasher = FileHasher()
) {

    fun enforceKeepOneInGroup(
        group: DuplicateGroup,
        requestedPaths: Set<String>
    ): Pair<List<FileEntry>, FileEntry?> {
        val requestedInGroup = group.files.filter { it.path in requestedPaths }
        if (requestedInGroup.isEmpty()) {
            return emptyList<FileEntry>() to null
        }

        val remaining = group.files.filter { it.path !in requestedPaths }
        if (remaining.isNotEmpty()) {
            return requestedInGroup to null
        }

        val kept = group.files.minWithOrNull(
            compareBy<FileEntry> { it.lastModified }.thenBy { it.path }
        ) ?: return emptyList<FileEntry>() to null

        val allowed = requestedInGroup.filter { it.path != kept.path }
        return allowed to kept
    }

    fun validateRemoval(
        groups: List<DuplicateGroup>,
        requestedPaths: Set<String>
    ): ValidatedRemovalPlan {
        val approved = mutableListOf<Pair<DuplicateGroup, FileEntry>>()
        val preserved = mutableListOf<String>()
        val failures = mutableListOf<OperationFailure>()

        if (requestedPaths.isEmpty()) {
            return ValidatedRemovalPlan(approved, preserved, failures)
        }

        val matchedPaths = HashSet<String>()

        for (group in groups) {
            val groupSelected = group.files.filter { it.path in requestedPaths }
            if (groupSelected.isEmpty()) continue
            groupSelected.forEach { matchedPaths.add(it.path) }

            val (allowedCandidates, forcedKeep) = enforceKeepOneInGroup(group, requestedPaths)
            if (forcedKeep != null) {
                preserved.add(forcedKeep.path)
            }
            if (allowedCandidates.isEmpty()) continue

            val allowedSet = allowedCandidates.map { it.path }.toSet()
            val keptCandidates = group.files.filter { it.path !in allowedSet }
            val hasFullExpectedHash = !group.hash.startsWith("size:") && !group.hash.startsWith("partial:")
            val expectedFullHash = if (hasFullExpectedHash) group.hash else null

            val verifiedKeptHash = findVerifiedKeptHash(keptCandidates, expectedFullHash, group.size)
            if (verifiedKeptHash == null) {
                for (candidate in allowedCandidates) {
                    failures.add(
                        OperationFailure(
                            path = candidate.path,
                            reason = "Skipped because no unchanged kept copy with matching SHA-256 hash exists."
                        )
                    )
                }
                continue
            }

            for (candidate in allowedCandidates) {
                val failureReason = verifyCandidateUnchanged(candidate, verifiedKeptHash, group.size)
                if (failureReason != null) {
                    failures.add(OperationFailure(candidate.path, failureReason))
                } else {
                    approved.add(group to candidate)
                }
            }
        }

        for (path in requestedPaths) {
            if (path !in matchedPaths) {
                failures.add(
                    OperationFailure(
                        path = path,
                        reason = "File is not part of any current duplicate group."
                    )
                )
            }
        }

        return ValidatedRemovalPlan(approved, preserved, failures)
    }

    private fun findVerifiedKeptHash(
        keptCandidates: List<FileEntry>,
        expectedFullHash: String?,
        expectedSize: Long
    ): String? {
        for (entry in keptCandidates) {
            val file = File(entry.path)
            if (!file.exists() || isSymlink(file) || !file.isFile || !file.canRead()) continue
            if (file.length() != expectedSize || file.length() != entry.size) continue
            if (file.lastModified() != entry.lastModified) continue
            val liveHash = try {
                hasher.fullHash(file)
            } catch (_: Exception) {
                continue
            }
            if (expectedFullHash == null || liveHash.equals(expectedFullHash, ignoreCase = true)) {
                return liveHash
            }
        }
        return null
    }

    private fun verifyCandidateUnchanged(
        entry: FileEntry,
        expectedFullHash: String,
        expectedSize: Long
    ): String? {
        val file = File(entry.path)
        if (!file.exists()) {
            return "File no longer exists."
        }
        if (isSymlink(file)) {
            return "File is a symbolic link and was skipped."
        }
        if (!file.isFile || !file.canRead()) {
            return "File is not readable."
        }
        val currentSize = file.length()
        if (currentSize != expectedSize || currentSize != entry.size) {
            return "File size changed since scan."
        }
        if (file.lastModified() != entry.lastModified) {
            return "File modified time changed since scan."
        }
        val actualHash = try {
            hasher.fullHash(file)
        } catch (e: Exception) {
            return "Could not re-hash file: ${e.message ?: "I/O error"}"
        }
        if (!actualHash.equals(expectedFullHash, ignoreCase = true)) {
            return "File content SHA-256 does not match the kept copy."
        }
        return null
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            false
        }
    }
}
