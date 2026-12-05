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

import com.wirelessalien.zipxtract.helper.SevenZipExtractHelper
import com.wirelessalien.zipxtract.helper.ZipSecurityHelper
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.FileHeader
import net.sf.sevenzipjbinding.SevenZipException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SecurityValidationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun isLinkPropertySet_handlesBooleanStringAndNull() {
        assertTrue(SevenZipExtractHelper.isLinkPropertySet("/etc/passwd"))
        assertTrue(SevenZipExtractHelper.isLinkPropertySet(true))
        assertFalse(SevenZipExtractHelper.isLinkPropertySet(""))
        assertFalse(SevenZipExtractHelper.isLinkPropertySet(false))
        assertFalse(SevenZipExtractHelper.isLinkPropertySet(null))
    }

    @Test
    fun resolveTargetFile_rejectsNonDirectoryAtRootDestination() {
        val dstDir = tempFolder.newFolder("extract_root")
        val canonical = dstDir.canonicalPath

        assertThrows(SevenZipException::class.java) {
            SevenZipExtractHelper.resolveTargetFile(".", isDir = false, dstDir, canonical, "archive.7z")
        }
        assertThrows(SevenZipException::class.java) {
            SevenZipExtractHelper.resolveTargetFile("/", isDir = false, dstDir, canonical, "archive.7z")
        }

        // Directory entry at root destination is allowed
        val dirTarget = SevenZipExtractHelper.resolveTargetFile(".", isDir = true, dstDir, canonical, "archive.7z")
        assertEquals(canonical, dirTarget.canonicalPath)
    }

    @Test
    fun resolveTargetFile_resolvesSafeAndBlankEntries() {
        val dstDir = tempFolder.newFolder("extract_safe")
        val canonical = dstDir.canonicalPath

        val resolved = SevenZipExtractHelper.resolveTargetFile("sub\\file.txt", isDir = false, dstDir, canonical, "archive.7z")
        assertEquals(File(dstDir, "sub${File.separator}file.txt").canonicalPath, resolved.canonicalPath)

        val fallback = SevenZipExtractHelper.resolveTargetFile(null, isDir = false, dstDir, canonical, "sample.tar.gz")
        assertEquals(File(dstDir, "sample.tar").canonicalPath, fallback.canonicalPath)
    }

    @Test
    fun validateZipEntries_rejectsBackslashTraversal() {
        val dstDir = tempFolder.newFolder("zip_dst")
        val evilHeader = FileHeader().apply {
            fileName = "..\\..\\outside.txt"
            uncompressedSize = 10L
            compressedSize = 10L
        }

        assertThrows(ZipException::class.java) {
            ZipSecurityHelper.validateZipEntries(listOf(evilHeader), dstDir, availableBytes = 10_000_000L)
        }
    }

    @Test
    fun validateZipEntries_allowsSafeBackslashSubpath() {
        val dstDir = tempFolder.newFolder("zip_dst_safe")
        val safeHeader = FileHeader().apply {
            fileName = "folder\\inside.txt"
            uncompressedSize = 10L
            compressedSize = 10L
        }

        ZipSecurityHelper.validateZipEntries(listOf(safeHeader), dstDir, availableBytes = 10_000_000L)
    }
}
