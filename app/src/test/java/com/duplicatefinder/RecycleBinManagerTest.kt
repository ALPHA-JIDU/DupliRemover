package com.duplicatefinder

import com.duplicatefinder.model.FileCategory
import com.duplicatefinder.model.FileEntry
import com.duplicatefinder.storage.RecycleBinManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecycleBinManagerTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun storesBinOnSameVolumeAsOriginalFile() {
        val internalVol = temp.newFolder("internal")
        val sdVol = temp.newFolder("sdcard")
        val manager = RecycleBinManager(
            volumeRootsProvider = { listOf(internalVol.absolutePath, sdVol.absolutePath) }
        )

        val sdFile = File(sdVol, "DCIM/photo.jpg").apply {
            parentFile?.mkdirs()
            writeText("sd-photo-bytes")
        }
        val entry = FileEntry(
            path = sdFile.absolutePath,
            name = sdFile.name,
            parentPath = sdFile.parent ?: "",
            size = sdFile.length(),
            lastModified = sdFile.lastModified(),
            category = FileCategory.PHOTOS,
            mimeType = "image/jpeg"
        )

        val result = manager.moveToBin(entry, "abc123")
        assertTrue(result.isSuccess)
        val item = result.getOrThrow()
        assertFalse(sdFile.exists())
        assertEquals(sdVol.absolutePath.trimEnd('/'), item.volumeRoot)
        assertTrue(item.binFilePath.startsWith(sdVol.absolutePath))
        assertFalse(item.binFilePath.startsWith(internalVol.absolutePath))
    }

    @Test
    fun restoreNeverOverwritesExistingFile() {
        val volume = temp.newFolder("vol")
        val manager = RecycleBinManager(volumeRootsProvider = { listOf(volume.absolutePath) })

        val original = File(volume, "Documents/report.pdf").apply {
            parentFile?.mkdirs()
            writeText("original-version-content")
        }
        val entry = FileEntry(
            path = original.absolutePath,
            name = original.name,
            parentPath = original.parent ?: "",
            size = original.length(),
            lastModified = original.lastModified(),
            category = FileCategory.DOCUMENTS,
            mimeType = "application/pdf"
        )

        val moved = manager.moveToBin(entry, "hash1").getOrThrow()
        assertFalse(original.exists())

        // Recreate a new file at the exact same original path.
        original.writeText("newer-file-that-must-survive")

        val restoreResult = manager.restoreItems(setOf(moved.id))
        assertTrue(restoreResult.failures.isEmpty())
        assertEquals(1, restoreResult.restored.size)

        val restoredInfo = restoreResult.restored.first()
        assertTrue(restoredInfo.renamedOnConflict)
        assertEquals("newer-file-that-must-survive", original.readText())
        assertEquals("original-version-content", File(restoredInfo.restoredPath).readText())
        assertTrue(restoredInfo.restoredPath.contains("restored 1"))
    }

    @Test
    fun deleteForeverAndEmptyBinRemoveFilesAndManifest() {
        val volume = temp.newFolder("vol2")
        val manager = RecycleBinManager(volumeRootsProvider = { listOf(volume.absolutePath) })

        val f1 = File(volume, "f1.txt").apply { writeText("one") }
        val f2 = File(volume, "f2.txt").apply { writeText("two") }

        val item1 = manager.moveToBin(
            FileEntry(f1.absolutePath, f1.name, volume.absolutePath, f1.length(), f1.lastModified(), FileCategory.DOCUMENTS, "text/plain"),
            "h1"
        ).getOrThrow()
        val item2 = manager.moveToBin(
            FileEntry(f2.absolutePath, f2.name, volume.absolutePath, f2.length(), f2.lastModified(), FileCategory.DOCUMENTS, "text/plain"),
            "h2"
        ).getOrThrow()

        assertEquals(2, manager.listItems().size)

        val delOne = manager.deleteForever(setOf(item1.id))
        assertEquals(1, delOne.deletedCount)
        assertFalse(File(item1.binFilePath).exists())
        assertEquals(1, manager.listItems().size)

        val emptied = manager.emptyBin()
        assertEquals(1, emptied.deletedCount)
        assertFalse(File(item2.binFilePath).exists())
        assertTrue(manager.listItems().isEmpty())
    }

    @Test
    fun indexJsonSurvivesFreshManagerAndRestoresExactMetadataAndDate() {
        val volume = temp.newFolder("vol_reinstall")
        val oldTimestamp = 1_158_019_200_000L // 12 Sep 2006 UTC
        val original = File(volume, "Archive/Holiday \"2006\"/memory.jpg").apply {
            parentFile?.mkdirs()
            writeText("real-photo-bytes-2006")
            setLastModified(oldTimestamp)
        }
        val expectedMtime = original.lastModified()

        val firstManager = RecycleBinManager(volumeRootsProvider = { listOf(volume.absolutePath) })
        val moved = firstManager.moveToBin(
            FileEntry(
                path = original.absolutePath,
                name = original.name,
                parentPath = original.parent ?: "",
                size = original.length(),
                lastModified = expectedMtime,
                category = FileCategory.PHOTOS,
                mimeType = "image/jpeg"
            ),
            "sha256-2006"
        ).getOrThrow()

        assertFalse(original.exists())
        assertTrue(moved.binFilePath.endsWith(".bin"))
        val indexJson = File(volume, ".DuplicateFinderBin/index.json")
        assertTrue(indexJson.exists())
        val rawIndex = indexJson.readText(Charsets.UTF_8)
        assertTrue(rawIndex.contains("\"fileName\": \"memory.jpg\""))
        assertTrue(rawIndex.contains("\"extension\": \"jpg\""))
        assertTrue(rawIndex.contains("\"originalLastModified\": $expectedMtime"))

        // Simulate clearing app data or reinstalling: create a brand-new manager instance.
        val reinstalledManager = RecycleBinManager(volumeRootsProvider = { listOf(volume.absolutePath) })
        val recoveredItems = reinstalledManager.listItems()
        assertEquals(1, recoveredItems.size)
        val recovered = recoveredItems.first()
        assertEquals("memory.jpg", recovered.fileName)
        assertEquals(original.absolutePath, recovered.originalPath)
        assertEquals(expectedMtime, recovered.originalLastModified)
        assertTrue(recovered.deletedAt > recovered.originalLastModified)

        // Restore must bring back exact original name, extension, path, and modified time.
        val restored = reinstalledManager.restoreItems(setOf(recovered.id))
        assertTrue(restored.failures.isEmpty())
        assertEquals(1, restored.restored.size)
        assertFalse(restored.restored.first().renamedOnConflict)
        assertEquals(original.absolutePath, restored.restored.first().restoredPath)
        assertTrue(original.exists())
        assertEquals("real-photo-bytes-2006", original.readText())
        assertEquals(expectedMtime, original.lastModified())
    }
}

