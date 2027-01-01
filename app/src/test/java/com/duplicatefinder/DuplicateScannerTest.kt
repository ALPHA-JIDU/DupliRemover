package com.duplicatefinder

import com.duplicatefinder.cache.InMemoryHashCache
import com.duplicatefinder.hash.FileHasher
import com.duplicatefinder.scan.DuplicateScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class DuplicateScannerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun detectsExactDuplicatesAcrossThreeStagesAndRejectsDifferentMiddles() {
        val root = temp.newFolder("storage")
        // Build two large files (> 128 KB) sharing identical first and last 64 KB but different middle bytes.
        val head = ByteArray(FileHasher.EDGE_BYTES) { 1 }
        val tail = ByteArray(FileHasher.EDGE_BYTES) { 9 }
        val midA = ByteArray(1024) { 2 }
        val midB = ByteArray(1024) { 3 }

        val fileA1 = File(root, "a1.bin").apply { writeBytes(head + midA + tail) }
        val fileA2 = File(root, "a2.bin").apply { writeBytes(head + midA + tail) }
        val fileB = File(root, "b.bin").apply { writeBytes(head + midB + tail) }

        val scanner = DuplicateScanner(cache = InMemoryHashCache())
        val result = scanner.scan(listOf(root))

        assertEquals(1, result.groups.size)
        val group = result.groups.first()
        val paths = group.files.map { it.path }.toSet()
        assertEquals(setOf(fileA1.absolutePath, fileA2.absolutePath), paths)
        assertTrue(fileB.absolutePath !in paths)
        assertEquals(fileA1.length(), group.wastedBytes)
    }

    @Test
    fun skipsEmptyFilesExcludedFoldersAndroidDataObbAndRecycleBin() {
        val root = temp.newFolder("phone")
        val content = "same-duplicate-bytes".repeat(20)

        val valid1 = File(root, "DCIM/one.txt").apply {
            parentFile?.mkdirs()
            writeText(content)
        }
        val valid2 = File(root, "Download/two.txt").apply {
            parentFile?.mkdirs()
            writeText(content)
        }
        // Should all be skipped:
        File(root, "empty1.txt").writeText("")
        File(root, "empty2.txt").writeText("")
        File(root, "Android/data/com.example/copy.txt").apply {
            parentFile?.mkdirs()
            writeText(content)
        }
        File(root, "Android/obb/com.example/copy.txt").apply {
            parentFile?.mkdirs()
            writeText(content)
        }
        File(root, ".DuplicateFinderBin/items/copy.txt").apply {
            parentFile?.mkdirs()
            writeText(content)
        }
        val customExcluded = File(root, "Private").apply { mkdirs() }
        File(customExcluded, "copy.txt").writeText(content)

        val scanner = DuplicateScanner(cache = InMemoryHashCache())
        val result = scanner.scan(
            roots = listOf(root),
            excludedFolders = listOf(customExcluded.absolutePath)
        )

        assertEquals(1, result.groups.size)
        assertEquals(
            setOf(valid1.absolutePath, valid2.absolutePath),
            result.groups.first().files.map { it.path }.toSet()
        )
    }

    @Test
    fun skipsSymlinksWhenSupported() {
        val root = temp.newFolder("symtest")
        val real = File(root, "real.txt").apply { writeText("hello-world-content") }
        val link = File(root, "link.txt")
        val symlinkCreated = try {
            Files.createSymbolicLink(link.toPath(), real.toPath())
            true
        } catch (_: Exception) {
            false
        }
        if (!symlinkCreated) return

        val scanner = DuplicateScanner(cache = InMemoryHashCache())
        val result = scanner.scan(listOf(root))
        assertEquals(0, result.groups.size)
    }

    @Test
    fun reusesHashCacheOnSecondScan() {
        val root = temp.newFolder("cached")
        val payload = ByteArray(2048) { (it % 251).toByte() }
        File(root, "copy1.dat").writeBytes(payload)
        File(root, "copy2.dat").writeBytes(payload)

        val cache = InMemoryHashCache()
        val scanner = DuplicateScanner(cache = cache)

        val first = scanner.scan(listOf(root))
        assertEquals(1, first.groups.size)
        assertEquals(0, first.cacheHits)

        val second = scanner.scan(listOf(root))
        assertEquals(1, second.groups.size)
        assertTrue("Expected cache hits on second scan", second.cacheHits >= 4)
    }

    @Test
    fun supportsAllFourScanModesSeparately() {
        val root = temp.newFolder("modes")
        val head = ByteArray(FileHasher.EDGE_BYTES) { 7 }
        val tail = ByteArray(FileHasher.EDGE_BYTES) { 8 }
        val midA = ByteArray(256) { 1 }
        val midB = ByteArray(256) { 2 }

        File(root, "same1.bin").writeBytes(head + midA + tail)
        File(root, "same2.bin").writeBytes(head + midA + tail)
        File(root, "diffMid.bin").writeBytes(head + midB + tail)

        val scanner = DuplicateScanner(cache = InMemoryHashCache())

        val sizeOnly = scanner.scan(listOf(root), scanMode = com.duplicatefinder.model.ScanMode.SIZE_ONLY)
        assertEquals(1, sizeOnly.groups.size)
        assertEquals(3, sizeOnly.groups.first().files.size)

        val partialOnly = scanner.scan(listOf(root), scanMode = com.duplicatefinder.model.ScanMode.PARTIAL_HASH)
        assertEquals(1, partialOnly.groups.size)
        assertEquals(3, partialOnly.groups.first().files.size)

        val fullOnly = scanner.scan(listOf(root), scanMode = com.duplicatefinder.model.ScanMode.FULL_HASH)
        assertEquals(1, fullOnly.groups.size)
        assertEquals(2, fullOnly.groups.first().files.size)

        val mixed = scanner.scan(listOf(root), scanMode = com.duplicatefinder.model.ScanMode.MIXED_THREE_STAGE)
        assertEquals(1, mixed.groups.size)
        assertEquals(2, mixed.groups.first().files.size)
    }
}
