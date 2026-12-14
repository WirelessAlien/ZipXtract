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

import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.CompressionMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MultipartArchiveHelperTest {

    @Test
    fun resolveFirstZipVolume_preservesOnDiskCase() {
        val dir = Files.createTempDirectory("zipxtract-zip-vol").toFile()
        try {
            val vol1 = File(dir, "ARCHIVE.ZIP.001").apply { writeText("1") }
            val vol2 = File(dir, "ARCHIVE.ZIP.002").apply { writeText("2") }
            assertEquals(vol1.name, MultipartArchiveHelper.resolveFirstZipVolume(vol2).name)

            val mainZip = File(dir, "SplitSet.ZIP").apply { writeText("main") }
            val z01 = File(dir, "SplitSet.Z01").apply { writeText("z01") }
            assertEquals(mainZip.name, MultipartArchiveHelper.resolveFirstZipVolume(z01).name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolveFirst7zVolume_preservesOnDiskCase() {
        val dir = Files.createTempDirectory("zipxtract-7z-vol").toFile()
        try {
            val vol1 = File(dir, "ARCHIVE.7Z.001").apply { writeText("1") }
            val vol2 = File(dir, "ARCHIVE.7Z.002").apply { writeText("2") }
            assertEquals(vol1.name, MultipartArchiveHelper.resolveFirst7zVolume(vol2).name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolveFirst7zVolume_fallbackPreservesInputCase() {
        val missing = File("/nonexistent/ARCHIVE.7Z.002")
        assertEquals("ARCHIVE.7Z.001", MultipartArchiveHelper.resolveFirst7zVolume(missing).name)
    }

    @Test
    fun resolveFirstRarVolume_preservesOnDiskCase() {
        val dir = Files.createTempDirectory("zipxtract-rar-vol").toFile()
        try {
            val part01 = File(dir, "SetA.PART01.RAR").apply { writeText("1") }
            val part02 = File(dir, "SetA.PART02.RAR").apply { writeText("2") }
            assertEquals(part01.name, MultipartArchiveHelper.resolveFirstRarVolume(part02).name)

            val mainRar = File(dir, "ARCHIVE.RAR").apply { writeText("main") }
            val r00 = File(dir, "ARCHIVE.R00").apply { writeText("r00") }
            assertEquals(mainRar.name, MultipartArchiveHelper.resolveFirstRarVolume(r00).name)

            val num001 = File(dir, "OLDSET.001").apply { writeText("1") }
            val num002 = File(dir, "OLDSET.002").apply { writeText("2") }
            assertEquals(num001.name, MultipartArchiveHelper.resolveFirstRarVolume(num002).name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun multipartZipRouting_distinguishesSequentialZipFromPkwareSplitZip() {
        val dir = Files.createTempDirectory("zipxtract-routing").toFile()
        try {
            // Sequential .zip.001 should route to 7z volumed service, not zip4j or rar
            val seqZip = File(dir, "backup.zip.001").apply { writeText("seq") }
            assertTrue(MultipartArchiveHelper.isSequentialMultipartZip(seqZip))
            assertFalse(MultipartArchiveHelper.isMultipartZip(seqZip))
            assertFalse(MultipartArchiveHelper.isMultipart7z(seqZip))
            assertFalse(MultipartArchiveHelper.isMultipartRar(seqZip))

            // PKWARE .z01 should route to ExtractMultipartZipService (zip4j)
            val pkwarePart = File(dir, "split.z01").apply { writeText("z01") }
            assertTrue(MultipartArchiveHelper.isMultipartZip(pkwarePart))
            assertFalse(MultipartArchiveHelper.isSequentialMultipartZip(pkwarePart))
            assertFalse(MultipartArchiveHelper.isMultipartRar(pkwarePart))

            // .7z.001 should route to ExtractMultipart7zService
            val sevenZPart = File(dir, "archive.7z.001").apply { writeText("7z") }
            assertTrue(MultipartArchiveHelper.isMultipart7z(sevenZPart))
            assertFalse(MultipartArchiveHelper.isSequentialMultipartZip(sevenZPart))
            assertFalse(MultipartArchiveHelper.isMultipartZip(sevenZPart))

            // Real PKWARE split .zip master should have isMultipartZip == true
            val payload = File(dir, "payload.bin").apply { writeBytes(ByteArray(200_000) { (it % 251).toByte() }) }
            val splitMaster = File(dir, "real_split.zip")
            val storeParams = ZipParameters().apply { compressionMethod = CompressionMethod.STORE }
            ZipFile(splitMaster).use { zf ->
                zf.createSplitZipFile(listOf(payload), storeParams, true, 65536L)
            }
            assertTrue(MultipartArchiveHelper.isMultipartZip(splitMaster))
            assertFalse(MultipartArchiveHelper.isSequentialMultipartZip(splitMaster))

            // Regular single .zip should have isMultipartZip == false
            val regularZip = File(dir, "regular.zip")
            ZipFile(regularZip).use { zf ->
                zf.addFile(payload)
            }
            assertFalse(MultipartArchiveHelper.isMultipartZip(regularZip))
            assertFalse(MultipartArchiveHelper.isSequentialMultipartZip(regularZip))
        } finally {
            dir.deleteRecursively()
        }
    }
}
