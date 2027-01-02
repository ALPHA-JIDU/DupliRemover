package com.duplicatefinder

import com.duplicatefinder.hash.FileHasher
import com.duplicatefinder.model.DuplicateGroup
import com.duplicatefinder.model.FileCategory
import com.duplicatefinder.model.FileEntry
import com.duplicatefinder.safety.SafetyPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SafetyPolicyTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val hasher = FileHasher()
    private val policy = SafetyPolicy(hasher)

    private fun entryFor(file: File, hash: String): FileEntry {
        return FileEntry(
            path = file.absolutePath,
            name = file.name,
            parentPath = file.parent ?: "",
            size = file.length(),
            lastModified = file.lastModified(),
            category = FileCategory.DOCUMENTS,
            mimeType = "text/plain",
            fullHash = hash
        )
    }

    @Test
    fun enforcesKeepAtLeastOneCopyWhenAllAreSelected() {
        val dir = temp.newFolder("group")
        val content = "identical-safety-test-content"
        val older = File(dir, "older.txt").apply {
            writeText(content)
            setLastModified(1_700_000_000_000L)
        }
        val newer = File(dir, "newer.txt").apply {
            writeText(content)
            setLastModified(1_700_000_060_000L)
        }
        val hash = hasher.fullHash(older)
        val group = DuplicateGroup(
            id = "${older.length()}-$hash",
            hash = hash,
            size = older.length(),
            wastedBytes = older.length(),
            category = FileCategory.DOCUMENTS,
            files = listOf(entryFor(older, hash), entryFor(newer, hash))
        )

        // Caller maliciously or accidentally requests removing BOTH files.
        val plan = policy.validateRemoval(
            groups = listOf(group),
            requestedPaths = setOf(older.absolutePath, newer.absolutePath)
        )

        assertEquals(listOf(older.absolutePath), plan.preservedCopies)
        assertEquals(1, plan.approvedEntries.size)
        assertEquals(newer.absolutePath, plan.approvedEntries.first().second.path)
        assertTrue(plan.failures.isEmpty())
    }

    @Test
    fun blocksRemovalWhenCandidateWasModifiedAfterScan() {
        val dir = temp.newFolder("modified")
        val kept = File(dir, "kept.txt").apply {
            writeText("original-content-123")
            setLastModified(1_700_000_000_000L)
        }
        val candidate = File(dir, "copy.txt").apply {
            writeText("original-content-123")
            setLastModified(1_700_000_010_000L)
        }
        val hash = hasher.fullHash(kept)
        val group = DuplicateGroup(
            id = "${kept.length()}-$hash",
            hash = hash,
            size = kept.length(),
            wastedBytes = kept.length(),
            category = FileCategory.DOCUMENTS,
            files = listOf(entryFor(kept, hash), entryFor(candidate, hash))
        )

        // Mutate candidate after scan (same length, different content)
        candidate.writeText("modified-content-999")

        val plan = policy.validateRemoval(
            groups = listOf(group),
            requestedPaths = setOf(candidate.absolutePath)
        )

        assertTrue(plan.approvedEntries.isEmpty())
        assertEquals(1, plan.failures.size)
        assertEquals(candidate.absolutePath, plan.failures.first().path)
    }

    @Test
    fun blocksRemovalWhenKeptCopyIsMissing() {
        val dir = temp.newFolder("missing_kept")
        val kept = File(dir, "kept.txt").apply {
            writeText("same-data-here")
            setLastModified(1_700_000_000_000L)
        }
        val candidate = File(dir, "copy.txt").apply {
            writeText("same-data-here")
            setLastModified(1_700_000_010_000L)
        }
        val hash = hasher.fullHash(kept)
        val group = DuplicateGroup(
            id = "${kept.length()}-$hash",
            hash = hash,
            size = kept.length(),
            wastedBytes = kept.length(),
            category = FileCategory.DOCUMENTS,
            files = listOf(entryFor(kept, hash), entryFor(candidate, hash))
        )

        // Remove the kept file externally before deletion runs
        assertTrue(kept.delete())

        val plan = policy.validateRemoval(
            groups = listOf(group),
            requestedPaths = setOf(candidate.absolutePath)
        )

        assertTrue(plan.approvedEntries.isEmpty())
        assertEquals(1, plan.failures.size)
        assertTrue(plan.failures.first().reason.contains("kept copy", ignoreCase = true))
    }

    @Test
    fun blocksRemovalOfDifferentContentFromSizeOnlyGroup() {
        val dir = temp.newFolder("size_only_safety")
        val kept = File(dir, "a.txt").apply {
            writeText("1234567890")
            setLastModified(1_700_000_000_000L)
        }
        val sameSizeDifferent = File(dir, "b.txt").apply {
            writeText("abcdefghij")
            setLastModified(1_700_000_010_000L)
        }
        val group = DuplicateGroup(
            id = "size_only-10-size:10",
            hash = "size:10",
            size = 10L,
            wastedBytes = 10L,
            category = FileCategory.DOCUMENTS,
            files = listOf(entryFor(kept, ""), entryFor(sameSizeDifferent, "")),
            matchMode = com.duplicatefinder.model.ScanMode.SIZE_ONLY
        )

        val plan = policy.validateRemoval(
            groups = listOf(group),
            requestedPaths = setOf(sameSizeDifferent.absolutePath)
        )

        assertTrue(plan.approvedEntries.isEmpty())
        assertEquals(1, plan.failures.size)
    }

    @Test
    fun allowsFullGroupDeleteWhenExplicitlyOptedInAndAllMatch() {
        val dir = temp.newFolder("full_group_ok")
        val content = "identical-full-group-delete-payload"
        val first = File(dir, "copy1.txt").apply {
            writeText(content)
            setLastModified(1_158_019_200_000L) // Sep 2006
        }
        val second = File(dir, "copy2.txt").apply {
            writeText(content)
            setLastModified(1_700_000_000_000L)
        }
        val hash = hasher.fullHash(first)
        val group = DuplicateGroup(
            id = "full-${first.length()}-$hash",
            hash = hash,
            size = first.length(),
            wastedBytes = first.length(),
            category = FileCategory.DOCUMENTS,
            files = listOf(entryFor(first, hash), entryFor(second, hash))
        )

        val plan = policy.validateRemoval(
            groups = listOf(group),
            requestedPaths = setOf(first.absolutePath, second.absolutePath),
            allowedFullGroupIds = setOf(group.id)
        )

        assertTrue(plan.preservedCopies.isEmpty())
        assertTrue(plan.failures.isEmpty())
        assertEquals(2, plan.approvedEntries.size)
    }

    @Test
    fun blocksFullGroupDeleteWhenAnyFileChangedOrDiffers() {
        val dir = temp.newFolder("full_group_blocked")
        val first = File(dir, "a.txt").apply {
            writeText("identical-12345")
            setLastModified(1_700_000_000_000L)
        }
        val second = File(dir, "b.txt").apply {
            writeText("identical-12345")
            setLastModified(1_700_000_060_000L)
        }
        val hash = hasher.fullHash(first)
        val group = DuplicateGroup(
            id = "full-bad-${first.length()}-$hash",
            hash = hash,
            size = first.length(),
            wastedBytes = first.length(),
            category = FileCategory.DOCUMENTS,
            files = listOf(entryFor(first, hash), entryFor(second, hash))
        )

        // Alter one copy after scan without changing its length
        second.writeText("different-98765")

        val plan = policy.validateRemoval(
            groups = listOf(group),
            requestedPaths = setOf(first.absolutePath, second.absolutePath),
            allowedFullGroupIds = setOf(group.id)
        )

        assertTrue(plan.approvedEntries.isEmpty())
        assertEquals(1, plan.failures.size)
        assertEquals(second.absolutePath, plan.failures.first().path)
    }
}

