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
import org.junit.Assert.assertEquals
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
}
