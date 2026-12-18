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

import com.wirelessalien.zipxtract.helper.EncryptionCheckHelper
import com.wirelessalien.zipxtract.helper.ExtractionGuard
import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import com.wirelessalien.zipxtract.helper.ZipLimitExceededException
import com.wirelessalien.zipxtract.helper.ZipSecurityHelper
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExtractionGuardAndRoutingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun defaultMaxTotalUncompressedSize_is50Gb() {
        assertEquals(50L * 1024 * 1024 * 1024, ZipSecurityHelper.DEFAULT_MAX_TOTAL_UNCOMPRESSED_SIZE)
    }

    @Test
    fun extractionGuard_enforcesEntryCountLimit() {
        val guard = ExtractionGuard(
            totalInputBytes = 1024L,
            initialAvailableBytes = null,
            maxEntryCount = 3
        )
        guard.onEntryStarted()
        guard.onEntryStarted()
        guard.onEntryStarted()
        assertThrows(ZipLimitExceededException::class.java) {
            guard.onEntryStarted()
        }
    }

    @Test
    fun extractionGuard_enforcesMaxUncompressedSize() {
        val guard = ExtractionGuard(
            totalInputBytes = 100_000_000L,
            initialAvailableBytes = null,
            maxTotalUncompressedSize = 1_000L,
            checkIntervalBytes = 500L
        )
        guard.onBytesWritten(400)
        assertThrows(ZipLimitExceededException::class.java) {
            guard.onBytesWritten(700)
        }
    }

    @Test
    fun extractionGuard_enforcesDynamicCompressionRatioAfterMinBytes() {
        val guard = ExtractionGuard(
            totalInputBytes = 100L,
            initialAvailableBytes = null,
            maxCompressionRatio = 10.0,
            ratioCheckMinBytes = 2_000L,
            checkIntervalBytes = 500L
        )
        // 1,500 bytes written: ratio is 15:1, but below ratioCheckMinBytes (2,000) so allowed
        guard.onBytesWritten(1_500)
        // Crosses 2,000 bytes with 20:1 > 10:1 -> rejected
        assertThrows(ZipLimitExceededException::class.java) {
            guard.onBytesWritten(600)
        }
    }

    @Test
    fun extractionGuard_enforcesAvailableStorageFloor() {
        val guard = ExtractionGuard(
            totalInputBytes = 10_000L,
            initialAvailableBytes = 1_000L,
            checkIntervalBytes = 500L
        )
        guard.onBytesWritten(500)
        assertThrows(ZipLimitExceededException::class.java) {
            guard.onBytesWritten(500)
        }
    }

    @Test
    fun extractionGuard_bypassAllowsExceedingAllLimits() {
        val guard = ExtractionGuard(
            totalInputBytes = 1L,
            initialAvailableBytes = 100L,
            bypassLimits = true,
            maxEntryCount = 1,
            maxTotalUncompressedSize = 10L,
            maxCompressionRatio = 1.0,
            ratioCheckMinBytes = 1L,
            checkIntervalBytes = 1L
        )
        repeat(5) { guard.onEntryStarted() }
        guard.onBytesWritten(10_000)
    }

    @Test
    fun findLimitExceeded_unwrapsNestedSevenZipException() {
        val root = ZipLimitExceededException("limit hit")
        val wrapped = SevenZipException("wrapper", root)
        assertSame(root, ZipSecurityHelper.findLimitExceeded(wrapped))
    }

    @Test
    fun isNonPkwareMultipartZip_distinguishes001FromPkwareAnd7z() {
        assertTrue(MultipartArchiveHelper.isNonPkwareMultipartZip(File("archive.zip.001")))
        assertTrue(MultipartArchiveHelper.isNonPkwareMultipartZip(File("ARCHIVE.ZIP.002")))
        assertFalse(MultipartArchiveHelper.isNonPkwareMultipartZip(File("archive.zip")))
        assertFalse(MultipartArchiveHelper.isNonPkwareMultipartZip(File("archive.z01")))
        assertFalse(MultipartArchiveHelper.isNonPkwareMultipartZip(File("archive.7z.001")))
        assertFalse(MultipartArchiveHelper.isNonPkwareMultipartZip(File("archive.rar")))
    }

    @Test
    fun encryptionCheckHelper_detectsPlainAndEncryptedZip() {
        SevenZip.initSevenZipFromPlatformJAR()
        val srcFile = tempFolder.newFile("sample.txt").apply { writeText("hello zipxtract") }

        val plainZip = File(tempFolder.root, "plain.zip")
        ZipFile(plainZip).use { it.addFile(srcFile) }
        assertFalse(EncryptionCheckHelper.isEncrypted(plainZip))

        val encryptedZip = File(tempFolder.root, "encrypted.zip")
        val params = ZipParameters().apply {
            isEncryptFiles = true
            encryptionMethod = EncryptionMethod.ZIP_STANDARD
        }
        ZipFile(encryptedZip, "secret".toCharArray()).use { it.addFile(srcFile, params) }
        assertTrue(EncryptionCheckHelper.isEncrypted(encryptedZip))
    }
}
