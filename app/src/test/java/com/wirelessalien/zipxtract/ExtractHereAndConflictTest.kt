/*
 *  Copyright (C) 2026  WirelessAlien <https://github.com/WirelessAlien>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.wirelessalien.zipxtract

import com.wirelessalien.zipxtract.helper.ExtractionConflictAction
import com.wirelessalien.zipxtract.helper.ExtractionConflictDecision
import com.wirelessalien.zipxtract.helper.ExtractionConflictState
import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import com.wirelessalien.zipxtract.helper.ZipSecurityHelper
import com.wirelessalien.zipxtract.service.ExtractionCancelledException
import com.wirelessalien.zipxtract.service.ExtractionSupport
import com.wirelessalien.zipxtract.service.TrackedExtractionSession
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExtractHereAndConflictTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolveAllVolumeFiles_protectsAllPartsOfMultipartSets() {
        val dir = tempFolder.newFolder("volumes")
        val zip001 = File(dir, "backup.zip.001").apply { writeText("1") }
        val zip002 = File(dir, "backup.zip.002").apply { writeText("2") }
        val z01 = File(dir, "split.z01").apply { writeText("1") }
        val zMaster = File(dir, "split.zip").apply { writeText("2") }
        val sevenZ001 = File(dir, "data.7z.001").apply { writeText("1") }
        val sevenZ002 = File(dir, "data.7z.002").apply { writeText("2") }
        val rarPart1 = File(dir, "movie.part1.rar").apply { writeText("1") }
        val rarPart2 = File(dir, "movie.part2.rar").apply { writeText("2") }
        val unrelated = File(dir, "notes.txt").apply { writeText("keep") }

        val zipProtected = MultipartArchiveHelper.resolveProtectedSourcePaths(zip002)
        assertTrue(MultipartArchiveHelper.isProtectedSourceFile(zip001, zipProtected))
        assertTrue(MultipartArchiveHelper.isProtectedSourceFile(zip002, zipProtected))
        assertFalse(MultipartArchiveHelper.isProtectedSourceFile(unrelated, zipProtected))

        val zProtected = MultipartArchiveHelper.resolveProtectedSourcePaths(z01)
        assertTrue(MultipartArchiveHelper.isProtectedSourceFile(z01, zProtected))
        assertTrue(MultipartArchiveHelper.isProtectedSourceFile(zMaster, zProtected))

        val sevenZProtected = MultipartArchiveHelper.resolveProtectedSourcePaths(sevenZ002)
        assertTrue(MultipartArchiveHelper.isProtectedSourceFile(sevenZ001, sevenZProtected))
        assertTrue(MultipartArchiveHelper.isProtectedSourceFile(sevenZ002, sevenZProtected))

        val rarProtected = MultipartArchiveHelper.resolveProtectedSourcePaths(rarPart2)
        assertTrue(MultipartArchiveHelper.isProtectedSourceFile(rarPart1, rarProtected))
        assertTrue(MultipartArchiveHelper.isProtectedSourceFile(rarPart2, rarProtected))
    }

    @Test
    fun trackedSession_neverDeletesSharedParentOrExistingOrProtectedFiles() {
        val sharedParent = tempFolder.newFolder("Download")
        val existingFile = File(sharedParent, "existing.txt").apply { writeText("important") }
        val protectedPart = File(sharedParent, "archive.7z.001").apply { writeText("vol1") }
        val protectedPaths = setOf(protectedPart.canonicalPath)

        val resolved = ExtractionSupport.resolveExtractionDestination(
            parentDir = sharedParent,
            archiveFile = protectedPart,
            createSubfolder = false
        )
        assertFalse(resolved.isSubfolderCreated)
        assertEquals(sharedParent.absolutePath, resolved.outputDir.absolutePath)

        val session = TrackedExtractionSession(
            destinationDir = resolved.outputDir,
            isSharedParent = true,
            protectedSourcePaths = protectedPaths
        )
        val newSubDir = File(sharedParent, "sub/nested")
        assertTrue(session.ensureParentDirs(newSubDir))
        val newFile = File(newSubDir, "extracted.txt").apply { writeText("temp") }
        session.recordCreatedFile(newFile)

        session.discardOnFailure()

        assertTrue(sharedParent.exists())
        assertTrue(existingFile.exists())
        assertEquals("important", existingFile.readText())
        assertTrue(protectedPart.exists())
        assertFalse(newFile.exists())
        assertFalse(File(sharedParent, "sub").exists())
    }

    @Test
    fun conflictState_handlesSkipReplaceKeepBothAndApplyToAll() = runBlocking {
        val parent = tempFolder.newFolder("dest")
        val existingA = File(parent, "a.txt").apply { writeText("old-a") }
        val existingB = File(parent, "b.txt").apply { writeText("old-b") }
        val existingC = File(parent, "c.txt").apply { writeText("old-c") }
        val protectedVol = File(parent, "arc.zip.001").apply { writeText("vol1") }

        val session = TrackedExtractionSession(parent, isSharedParent = true, setOf(protectedVol.canonicalPath))
        var promptCount = 0
        val state = ExtractionConflictState(
            createSubfolder = false,
            protectedSourcePaths = setOf(protectedVol.canonicalPath)
        ) { entryName, _, _, isProtected ->
            promptCount++
            when (entryName) {
                "a.txt" -> ExtractionConflictDecision(ExtractionConflictAction.SKIP)
                "b.txt" -> ExtractionConflictDecision(ExtractionConflictAction.KEEP_BOTH)
                "c.txt" -> ExtractionConflictDecision(ExtractionConflictAction.REPLACE, applyToAll = true)
                else -> {
                    assertTrue(isProtected)
                    ExtractionConflictDecision(ExtractionConflictAction.SKIP)
                }
            }
        }

        val resA = state.resolveTarget(parent, parent.canonicalPath, "a.txt", false, session)
        assertNull(resA)
        assertEquals("old-a", existingA.readText())

        val resB = state.resolveTarget(parent, parent.canonicalPath, "b.txt", false, session)
        assertNotNull(resB)
        assertEquals("b (1).txt", resB!!.name)
        assertEquals("old-b", existingB.readText())

        val resC = state.resolveTarget(parent, parent.canonicalPath, "c.txt", false, session)
        assertNotNull(resC)
        assertEquals(existingC.absolutePath, resC!!.absolutePath)
        assertFalse(existingC.exists()) // deleted for replace

        // Protected source file must NOT be replaced even when applyToAll = REPLACE
        val resProtected = state.resolveTarget(parent, parent.canonicalPath, "arc.zip.001", false, session)
        assertNull(resProtected)
        assertTrue(protectedVol.exists())
        assertEquals(3, promptCount)
    }

    @Test
    fun conflictState_handlesFolderKeepBothAndSkip() = runBlocking {
        val parent = tempFolder.newFolder("folder_dest")
        File(parent, "docs").mkdirs()
        File(parent, "skipme").mkdirs()

        val session = TrackedExtractionSession(parent, isSharedParent = true)
        val state = ExtractionConflictState(createSubfolder = false) { entryName, _, isDir, _ ->
            assertTrue(isDir)
            when (entryName) {
                "docs" -> ExtractionConflictDecision(ExtractionConflictAction.KEEP_BOTH)
                "skipme" -> ExtractionConflictDecision(ExtractionConflictAction.SKIP)
                else -> ExtractionConflictDecision(ExtractionConflictAction.REPLACE)
            }
        }

        val docsTarget = state.resolveTarget(parent, parent.canonicalPath, "docs/", true, session)
        assertNotNull(docsTarget)
        assertEquals("docs (1)", docsTarget!!.name)

        // Child inside remapped folder goes to docs (1)/readme.txt without prompting
        val childTarget = state.resolveTarget(parent, parent.canonicalPath, "docs/readme.txt", false, session)
        assertNotNull(childTarget)
        assertEquals(File(docsTarget, "readme.txt").absolutePath, childTarget!!.absolutePath)

        val skipDir = state.resolveTarget(parent, parent.canonicalPath, "skipme/", true, session)
        assertNull(skipDir)

        val skippedChild = state.resolveTarget(parent, parent.canonicalPath, "skipme/inner.txt", false, session)
        assertNull(skippedChild)
    }

    @Test(expected = ExtractionCancelledException::class)
    fun conflictState_cancelThrowsExtractionCancelledException() {
        runBlocking {
            val parent = tempFolder.newFolder("cancel_dest")
            File(parent, "item.txt").writeText("existing")
            val session = TrackedExtractionSession(parent, isSharedParent = true)
            val state = ExtractionConflictState(createSubfolder = false) { _, _, _, _ ->
                ExtractionConflictDecision(ExtractionConflictAction.CANCEL)
            }
            state.resolveTarget(parent, parent.canonicalPath, "item.txt", false, session)
        }
    }

    @Test
    fun conflictState_handlesNestedEntryWhenAncestorIsExistingFile() = runBlocking {
        val parent = tempFolder.newFolder("ancestor_dest")
        val blockingFile = File(parent, "docs").apply { writeText("regular file") }
        val session = TrackedExtractionSession(parent, isSharedParent = true)

        val state = ExtractionConflictState(createSubfolder = false) { _, _, isDir, _ ->
            assertTrue(isDir)
            ExtractionConflictDecision(ExtractionConflictAction.KEEP_BOTH)
        }

        val target = state.resolveTarget(parent, parent.canonicalPath, "docs/sub/readme.txt", false, session)
        assertNotNull(target)
        assertTrue(blockingFile.isFile)
        assertEquals(File(parent, "docs (1)/sub/readme.txt").absolutePath, target!!.absolutePath)
    }

    @Ignore("50,000-file disk benchmark (~7 min on Windows NTFS); run explicitly when profiling")
    @Test
    fun benchmark_50000Entries_extractHere_noConflicts() = runBlocking {
        val workDir = tempFolder.newFolder("perf50k")
        val zipFileOnDisk = File(workDir, "fifty_k.zip")
        val entryCount = 50_000
        val payload = "hello".toByteArray()

        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFileOnDisk))).use { zos ->
            for (i in 0 until entryCount) {
                val folder = i / 500
                zos.putNextEntry(ZipEntry("dir_$folder/file_$i.txt"))
                zos.write(payload)
                zos.closeEntry()
            }
        }

        val resolved = ExtractionSupport.resolveExtractionDestination(
            parentDir = workDir,
            archiveFile = zipFileOnDisk,
            createSubfolder = false
        )
        assertFalse(resolved.isSubfolderCreated)

        val protectedPaths = MultipartArchiveHelper.resolveProtectedSourcePaths(zipFileOnDisk)
        val session = TrackedExtractionSession(
            destinationDir = resolved.outputDir,
            isSharedParent = true,
            protectedSourcePaths = protectedPaths
        )
        var prompts = 0
        val conflictState = ExtractionConflictState(
            createSubfolder = false,
            protectedSourcePaths = protectedPaths
        ) { _, _, _, _ ->
            prompts++
            ExtractionConflictDecision(ExtractionConflictAction.SKIP)
        }

        val startNs = System.nanoTime()
        val zipFile = ZipFile(zipFileOnDisk)
        val headers = zipFile.fileHeaders
        ZipSecurityHelper.validateZipEntries(headers, resolved.outputDir, bypassLimits = false)
        val canonicalDst = resolved.outputDir.canonicalPath
        val buffer = ByteArray(8192)
        var extractedCount = 0

        for (header in headers) {
            if (ZipSecurityHelper.isSymbolicLink(header)) continue
            val targetFile = conflictState.resolveTarget(
                destinationDir = resolved.outputDir,
                destinationCanonical = canonicalDst,
                relativePath = header.fileName,
                isDirectory = header.isDirectory,
                session = session
            ) ?: continue
            if (!header.isDirectory) {
                val existedBefore = targetFile.exists()
                zipFile.getInputStream(header).use { input ->
                    BufferedOutputStream(FileOutputStream(targetFile)).use { output ->
                        if (!existedBefore) session.recordCreatedFile(targetFile)
                        var n: Int
                        while (input.read(buffer).also { n = it } != -1) {
                            output.write(buffer, 0, n)
                        }
                    }
                }
                extractedCount++
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        println("PERF_50K_EXTRACT_HERE: entries=$extractedCount prompts=$prompts elapsedMs=$elapsedMs")

        assertEquals(entryCount, extractedCount)
        assertEquals(0, prompts)
        assertTrue(File(workDir, "dir_0/file_0.txt").exists())
        assertTrue(File(workDir, "dir_99/file_49999.txt").exists())
    }
}
