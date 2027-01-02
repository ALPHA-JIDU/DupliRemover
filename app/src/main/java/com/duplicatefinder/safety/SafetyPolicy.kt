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
 * 1) By default, at least one copy in every duplicate group must always remain untouched.
 * 2) A full group can only be removed when its group ID is explicitly listed in [allowedFullGroupIds].
 * 3) Before removing any candidate, re-verify that it still exists, is unchanged (size, mtime),
 *    and matches the exact full SHA-256 hash of either the verified kept copy (default mode) or
 *    the group's verified full SHA-256 hash (full-group delete mode).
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
        requestedPaths: Set<String>,
        allowedFullGroupIds: Set<String> = emptySet()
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

            val allowFullDelete = group.id in allowedFullGroupIds && groupSelected.size == group.files.size
            val hasFullExpectedHash = !group.hash.startsWith("size:") && !group.hash.startsWith("partial:")
            val expectedFullHash = if (hasFullExpectedHash) group.hash else null

            if (allowFullDelete) {
                // Verify every file in the group is still unchanged and identical before allowing full-group removal.
                val computedHashes = mutableListOf<Pair<FileEntry, String>>()
                val groupFailures = mutableListOf<OperationFailure>()

                for (candidate in groupSelected) {
                    val (hash, reason) = hashAndVerifyUnchanged(candidate, expectedFullHash, group.size)
                    if (reason != null || hash == null) {
                        groupFailures.add(OperationFailure(candidate.path, reason ?: "Verification failed."))
                    } else {
                        computedHashes.add(candidate to hash)
                    }
                }

                if (groupFailures.isNotEmpty()) {
                    failures.addAll(groupFailures)
                    continue
                }

                val firstHash = computedHashes.firstOrNull()?.second
                val allMatch = firstHash != null && computedHashes.all { it.second.equals(firstHash, ignoreCase = true) }
                if (!allMatch) {
                    for (candidate in groupSelected) {
                        failures.add(
                            OperationFailure(
                                path = candidate.path,
                                reason = "Skipped full-group delete because files do not all share the same SHA-256 hash."
                            )
                        )
                    }
                    continue
                }

                for ((candidate, _) in computedHashes) {
                    approved.add(group to candidate)
                }
                continue
            }

            // Default safe path: at least one copy must remain.
            val (allowedCandidates, forcedKeep) = enforceKeepOneInGroup(group, requestedPaths)
            if (forcedKeep != null) {
                preserved.add(forcedKeep.path)
            }
            if (allowedCandidates.isEmpty()) continue

            val allowedSet = allowedCandidates.map { it.path }.toSet()
            val keptCandidates = group.files.filter { it.path !in allowedSet }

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
                val (_, failureReason) = hashAndVerifyUnchanged(candidate, verifiedKeptHash, group.size)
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
            val (liveHash, reason) = hashAndVerifyUnchanged(entry, expectedFullHash, expectedSize)
            if (reason == null && liveHash != null) {
                return liveHash
            }
        }
        return null
    }

    private fun hashAndVerifyUnchanged(
        entry: FileEntry,
        expectedFullHash: String?,
        expectedSize: Long
    ): Pair<String?, String?> {
        val file = File(entry.path)
        if (!file.exists()) {
            return null to "File no longer exists."
        }
        if (isSymlink(file)) {
            return null to "File is a symbolic link and was skipped."
        }
        if (!file.isFile || !file.canRead()) {
            return null to "File is not readable."
        }
        val currentSize = file.length()
        if (currentSize != expectedSize || currentSize != entry.size) {
            return null to "File size changed since scan."
        }
        if (file.lastModified() != entry.lastModified) {
            return null to "File modified time changed since scan."
        }
        val actualHash = try {
            hasher.fullHash(file)
        } catch (e: Exception) {
            return null to "Could not re-hash file: ${e.message ?: "I/O error"}"
        }
        if (expectedFullHash != null && !actualHash.equals(expectedFullHash, ignoreCase = true)) {
            return null to "File content SHA-256 does not match the kept copy."
        }
        return actualHash to null
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            false
        }
    }
}
