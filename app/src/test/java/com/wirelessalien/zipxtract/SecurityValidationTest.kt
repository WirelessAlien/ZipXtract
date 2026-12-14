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
import com.wirelessalien.zipxtract.helper.ZipLimitExceededException
import com.wirelessalien.zipxtract.helper.ZipSecurityHelper
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.FileHeader
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZipException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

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

    private fun fakeInArchive(entries: List<Map<PropID, Any?>>): IInArchive {
        return Proxy.newProxyInstance(
            IInArchive::class.java.classLoader,
            arrayOf(IInArchive::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getNumberOfItems" -> entries.size
                "getProperty" -> {
                    val idx = args[0] as Int
                    val propId = args[1] as PropID
                    entries[idx][propId]
                }
                "getStringProperty" -> {
                    val idx = args[0] as Int
                    val propId = args[1] as PropID
                    entries[idx][propId] as? String
                }
                else -> null
            }
        } as IInArchive
    }

    @Test
    fun validateSevenZipArchive_enforcesEntryCountLimit_unlessBypassed() {
        val dstDir = tempFolder.newFolder("7z_count")
        val archive = fakeInArchive(
            listOf(
                mapOf(PropID.PATH to "a.txt", PropID.SIZE to 10L, PropID.PACKED_SIZE to 10L),
                mapOf(PropID.PATH to "b.txt", PropID.SIZE to 10L, PropID.PACKED_SIZE to 10L)
            )
        )

        assertThrows(ZipLimitExceededException::class.java) {
            ZipSecurityHelper.validateSevenZipArchive(
                archive,
                dstDir,
                bypassLimits = false,
                maxEntryCount = 1,
                availableBytes = 10_000_000L
            )
        }

        ZipSecurityHelper.validateSevenZipArchive(
            archive,
            dstDir,
            bypassLimits = true,
            maxEntryCount = 1,
            availableBytes = 10_000_000L
        )
    }

    @Test
    fun validateSevenZipArchive_rejectsZipBombRatio_unlessBypassed() {
        val dstDir = tempFolder.newFolder("7z_ratio")
        val archive = fakeInArchive(
            listOf(
                mapOf(
                    PropID.PATH to "bomb.bin",
                    PropID.SIZE to 50L * 1024 * 1024,
                    PropID.PACKED_SIZE to 1024L
                )
            )
        )

        assertThrows(ZipLimitExceededException::class.java) {
            ZipSecurityHelper.validateSevenZipArchive(
                archive,
                dstDir,
                bypassLimits = false,
                availableBytes = 1_000_000_000L
            )
        }

        ZipSecurityHelper.validateSevenZipArchive(
            archive,
            dstDir,
            bypassLimits = true,
            availableBytes = 1_000_000_000L
        )
    }

    @Test
    fun validateSevenZipArchive_rejectsInsufficientStorage_unlessBypassed() {
        val dstDir = tempFolder.newFolder("7z_storage")
        val archive = fakeInArchive(
            listOf(
                mapOf(PropID.PATH to "big.bin", PropID.SIZE to 1_000_000L, PropID.PACKED_SIZE to 500_000L)
            )
        )

        assertThrows(ZipLimitExceededException::class.java) {
            ZipSecurityHelper.validateSevenZipArchive(
                archive,
                dstDir,
                bypassLimits = false,
                availableBytes = 500_000L
            )
        }

        ZipSecurityHelper.validateSevenZipArchive(
            archive,
            dstDir,
            bypassLimits = true,
            availableBytes = 500_000L
        )
    }

    @Test
    fun validateSevenZipArchive_rejectsSymlinkAndZipSlip_evenWhenBypassed() {
        val dstDir = tempFolder.newFolder("7z_sec")
        val symlinkArchive = fakeInArchive(
            listOf(mapOf(PropID.PATH to "link.txt", PropID.SYM_LINK to "/etc/passwd"))
        )
        assertThrows(ZipException::class.java) {
            ZipSecurityHelper.validateSevenZipArchive(symlinkArchive, dstDir, bypassLimits = true)
        }

        val posixSymlinkArchive = fakeInArchive(
            listOf(mapOf(PropID.PATH to "posix_link", PropID.POSIX_ATTRIB to 0xA1FF))
        )
        assertThrows(ZipException::class.java) {
            ZipSecurityHelper.validateSevenZipArchive(posixSymlinkArchive, dstDir, bypassLimits = true)
        }

        val slipArchive = fakeInArchive(
            listOf(mapOf(PropID.PATH to "..\\..\\evil.txt", PropID.SIZE to 10L, PropID.PACKED_SIZE to 10L))
        )
        assertThrows(ZipException::class.java) {
            ZipSecurityHelper.validateSevenZipArchive(slipArchive, dstDir, bypassLimits = true)
        }
    }
}
