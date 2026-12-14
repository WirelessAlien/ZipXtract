/*
 *  Copyright (C) 2023  WirelessAlien <https://github.com/WirelessAlien>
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

import com.wirelessalien.zipxtract.service.DamagedArchiveException
import com.wirelessalien.zipxtract.service.ExtractConflictPolicy
import com.wirelessalien.zipxtract.service.ExtractFailure
import com.wirelessalien.zipxtract.service.ExtractionCancelledException
import com.wirelessalien.zipxtract.service.ExtractionSupport
import com.wirelessalien.zipxtract.service.TypeMismatchException
import com.wirelessalien.zipxtract.service.WrongPasswordException
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.SevenZipException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class ExtractionSupportTest {

    @Test
    fun classifyEncryptedDataErrorsAsWrongPassword() {
        for (r in listOf(ExtractOperationResult.DATAERROR, ExtractOperationResult.CRCERROR, ExtractOperationResult.WRONG_PASSWORD)) {
            assertEquals(ExtractFailure.WRONG_PASSWORD, ExtractionSupport.classify(r, true))
        }
    }

    @Test
    fun classifyPlainDataErrorsAsDamaged() {
        assertEquals(ExtractFailure.DAMAGED, ExtractionSupport.classify(ExtractOperationResult.DATAERROR, false))
        assertEquals(ExtractFailure.DAMAGED, ExtractionSupport.classify(ExtractOperationResult.CRCERROR, false))
        assertEquals(ExtractFailure.DAMAGED, ExtractionSupport.classify(ExtractOperationResult.UNEXPECTED_END, true))
        assertEquals(ExtractFailure.WRONG_PASSWORD, ExtractionSupport.classify(ExtractOperationResult.WRONG_PASSWORD, false))
    }

    @Test
    fun classifyIgnoresOkAndUnsupportedMethod() {
        assertNull(ExtractionSupport.classify(ExtractOperationResult.OK, true))
        assertNull(ExtractionSupport.classify(ExtractOperationResult.UNSUPPORTEDMETHOD, true))
        assertNull(ExtractionSupport.classify(null, true))
    }

    @Test
    fun detectsTypedExceptionsInCauseChainNotMessages() {
        val wrapped = SevenZipException("HRESULT: 0x1 (FALSE). Error extracting", SevenZipException("x", ExtractionCancelledException()))
        assertTrue(ExtractionSupport.isCancelled(wrapped))
        assertEquals(ExtractFailure.WRONG_PASSWORD, ExtractionSupport.failureOf(SevenZipException("outer", WrongPasswordException())))
        assertEquals(ExtractFailure.DAMAGED, ExtractionSupport.failureOf(RuntimeException(DamagedArchiveException())))
    }

    @Test
    fun messagesAloneAreNotEnough() {
        assertFalse(ExtractionSupport.isCancelled(SevenZipException("Cancelled")))
        assertNull(ExtractionSupport.failureOf(SevenZipException("WrongPasswordDetected")))
        assertFalse(ExtractionSupport.isCancelled(null))
        assertNull(ExtractionSupport.failureOf(IOException("x")))
    }

    @Test
    fun discardRemovesOnlyTheGivenDirectory() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-discard").toFile()
        try {
            val keep = File(root, "existing.txt").also { it.writeText("user data") }
            val out = File(root, "out").also { File(it, "sub").mkdirs() }
            File(out, "sub/partial.bin").writeBytes(ByteArray(10))
            ExtractionSupport.discard(out)
            assertFalse(out.exists())
            assertTrue(keep.isFile)
            ExtractionSupport.discard(out)
            ExtractionSupport.discard(null)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolveDestinationDirRespectsCreateSubfolder() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-resolve").toFile()
        try {
            val direct = ExtractionSupport.resolveDestinationDir(root, "archive", createSubfolder = false)
            assertEquals(root, direct)

            val firstSub = ExtractionSupport.resolveDestinationDir(root, "archive", createSubfolder = true)
            assertEquals(File(root, "archive"), firstSub)
            firstSub.mkdirs()

            val secondSub = ExtractionSupport.resolveDestinationDir(root, "archive", createSubfolder = true)
            assertEquals(File(root, "archive (1)"), secondSub)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun discardDoesNotDeleteParentWhenCreateSubfolderIsFalse() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-discard-nosub").toFile()
        try {
            val keep = File(root, "existing.txt").also { it.writeText("user data") }
            ExtractionSupport.discard(root, createSubfolder = false)
            assertTrue(root.exists())
            assertTrue(keep.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun scanEntryConflictsDetectsFileAndTypeMismatches() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-scan").toFile()
        try {
            File(root, "existing.txt").writeText("old")
            File(root, "existingDir").mkdirs()
            File(root, "existingFile").writeText("blocker")

            val scan = ExtractionSupport.scanEntryConflicts(
                root,
                sequenceOf(
                    "new.txt" to false,
                    "existing.txt" to false,
                    "existingDir" to false,
                    "existingFile/child.txt" to false
                )
            )
            assertEquals(3, scan.conflictCount)
            assertTrue(scan.hasTypeMismatch)
            assertEquals("existingDir", scan.firstMismatchPath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolveEntryTargetHandlesSkipKeepBothAndReplaceMismatch() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-resolve-policy").toFile()
        try {
            File(root, "doc.txt").writeText("old")
            File(root, "folder").mkdirs()
            File(root, "blocked").writeText("file")

            // SKIP skips existing file and type-mismatched entries, keeps new
            assertNull(ExtractionSupport.resolveEntryTarget(root, "doc.txt", false, ExtractConflictPolicy.SKIP))
            assertNull(ExtractionSupport.resolveEntryTarget(root, "folder", false, ExtractConflictPolicy.SKIP))
            assertEquals(File(root, "fresh.txt"), ExtractionSupport.resolveEntryTarget(root, "fresh.txt", false, ExtractConflictPolicy.SKIP))

            // KEEP_BOTH auto-renames colliding file and remaps blocked directory
            val renamedFile = ExtractionSupport.resolveEntryTarget(root, "doc.txt", false, ExtractConflictPolicy.KEEP_BOTH)!!
            assertEquals("doc (1).txt", renamedFile.name)

            val renamedDirs = mutableMapOf<String, String>()
            val remappedDir = ExtractionSupport.resolveEntryTarget(root, "blocked", true, ExtractConflictPolicy.KEEP_BOTH, renamedDirs)!!
            assertEquals("blocked (1)", remappedDir.name)
            val childUnderRemapped = ExtractionSupport.resolveEntryTarget(root, "blocked/inner.txt", false, ExtractConflictPolicy.KEEP_BOTH, renamedDirs)!!
            assertEquals(File(root, "blocked (1)/inner.txt"), childUnderRemapped)

            // REPLACE throws TypeMismatchException on file-vs-directory mismatch
            var threw = false
            try {
                ExtractionSupport.resolveEntryTarget(root, "folder", false, ExtractConflictPolicy.REPLACE)
            } catch (_: TypeMismatchException) {
                threw = true
            }
            assertTrue(threw)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun remapBlockedAncestorUsesCleanPrefixWhenMultipleAncestorsBlocked() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-remap-multi").toFile()
        try {
            File(root, "a").writeText("fileA")

            val renamedDirs = mutableMapOf<String, String>()
            val pre = ExtractionSupport.resolveEntryTarget(root, "a/x.txt", false, ExtractConflictPolicy.KEEP_BOTH, renamedDirs)
            assertEquals(File(root, "a (1)/x.txt"), pre)
            assertEquals("a (1)", renamedDirs["a"])

            File(root, "a (1)/b").apply {
                parentFile?.mkdirs()
                writeText("fileB")
            }

            val first = ExtractionSupport.resolveEntryTarget(root, "a/b/c.txt", false, ExtractConflictPolicy.KEEP_BOTH, renamedDirs)
            assertEquals(File(root, "a (1)/b (1)/c.txt"), first)
            assertEquals("a (1)/b (1)", renamedDirs["a/b"])

            val second = ExtractionSupport.resolveEntryTarget(root, "a/b/d.txt", false, ExtractConflictPolicy.KEEP_BOTH, renamedDirs)
            assertEquals(File(root, "a (1)/b (1)/d.txt"), second)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun scanEntryConflictsHandlesSanitizationAndBlankFallback() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-scan-sanitize").toFile()
        try {
            File(root, "archive").writeText("existing")
            File(root, "sub/file.txt").apply {
                parentFile?.mkdirs()
                writeText("existing")
            }

            val result = ExtractionSupport.scanEntryConflicts(
                root,
                sequenceOf(
                    "" to false,
                    "./sub/file.txt" to false,
                    "../escape.txt" to false
                ),
                archiveName = "archive.gz"
            )
            assertEquals(2, result.conflictCount)
            assertFalse(result.hasTypeMismatch)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolveEntryTargetNormalizesDotSlashAndRejectsTraversal() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-resolve-norm").toFile()
        try {
            File(root, "dir").writeText("file")
            val renamedDirs = mutableMapOf<String, String>()
            val resolved = ExtractionSupport.resolveEntryTarget(
                root,
                "./dir/file.txt",
                false,
                ExtractConflictPolicy.KEEP_BOTH,
                renamedDirs
            )
            assertEquals(File(root, "dir (1)/file.txt"), resolved)
            assertEquals("dir (1)", renamedDirs["dir"])
            assertNull(ExtractionSupport.resolveEntryTarget(root, "../escape.txt", false, ExtractConflictPolicy.KEEP_BOTH))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun scanEntryConflictsHandlesLargeArchivesInEmptyAndNonEmptyDirs() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-scan-large").toFile()
        try {
            assertFalse(ExtractionSupport.hasExistingEntries(root))
            val largeEntries = (0 until 50_000).asSequence().map { i ->
                "bundle/dir_${i / 100}/file_$i.txt" to false
            }

            // Empty destination dir short-circuits without scanning entries
            val emptyScan = ExtractionSupport.scanEntryConflicts(root, largeEntries)
            assertEquals(0, emptyScan.conflictCount)
            assertFalse(emptyScan.hasTypeMismatch)

            // Non-empty destination dir with unrelated files and one conflict
            File(root, "unrelated.txt").writeText("keep")
            File(root, "bundle/dir_0/file_0.txt").apply {
                parentFile?.mkdirs()
                writeText("existing")
            }
            assertTrue(ExtractionSupport.hasExistingEntries(root))

            val nonEmptyScan = ExtractionSupport.scanEntryConflicts(root, largeEntries)
            assertEquals(1, nonEmptyScan.conflictCount)
            assertFalse(nonEmptyScan.hasTypeMismatch)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cachedEntryResolverMatchesResolveEntryTargetForLargeArchives() {
        val root = java.nio.file.Files.createTempDirectory("zipxtract-cached-resolver").toFile()
        try {
            File(root, "doc.txt").writeText("old")
            File(root, "blocked").writeText("blocker")

            val skipResolver = ExtractionSupport.CachedEntryResolver(root, ExtractConflictPolicy.SKIP)
            assertNull(skipResolver.resolve("doc.txt", false))
            assertNull(skipResolver.resolve("blocked/child.txt", false))
            assertEquals(File(root, "fresh.txt"), skipResolver.resolve("fresh.txt", false))

            val keepResolver = ExtractionSupport.CachedEntryResolver(root, ExtractConflictPolicy.KEEP_BOTH)
            assertEquals("doc (1).txt", keepResolver.resolve("doc.txt", false)?.name)
            assertEquals(File(root, "blocked (1)/child.txt"), keepResolver.resolve("blocked/child.txt", false))
            for (i in 0 until 50_000) {
                val resolved = skipResolver.resolve("bundle/dir_${i / 100}/file_$i.txt", false)
                assertEquals("file_$i.txt", resolved?.name)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

