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

package com.wirelessalien.zipxtract.helper

import net.lingala.zip4j.ZipFile
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import net.sf.sevenzipjbinding.impl.VolumedArchiveInStream
import java.io.File
import java.io.RandomAccessFile

object EncryptionCheckHelper {

    fun isEncrypted(file: File): Boolean {
        val name = file.name.lowercase(java.util.Locale.ROOT)
        return try {
            when {
                MultipartArchiveHelper.isNonPkwareMultipartZip(file) -> checkMultipartSevenZip(
                    file,
                    MultipartArchiveHelper.resolveFirstZipVolume(file)
                )
                name.endsWith(".zip") -> checkZipWithSevenZipFallback(file)
                name.matches(Regex(".*\\.z\\d{2}$")) -> checkZip(file)
                MultipartArchiveHelper.isMultipartRar(file) -> checkRar(file)
                MultipartArchiveHelper.isMultipart7z(file) -> checkMultipartSevenZip(
                    file,
                    MultipartArchiveHelper.resolveFirst7zVolume(file)
                )
                else -> checkGenericSevenZip(file)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            true // Default to true (encrypted) on error
        }
    }

    private fun checkZipWithSevenZipFallback(file: File): Boolean {
        return try {
            checkGenericSevenZip(file)
        } catch (_: Exception) {
            checkZip(file)
        }
    }

    private fun checkZip(file: File): Boolean {
        val zipFileToCheck = MultipartArchiveHelper.resolveFirstZipVolume(file)
        // If constructed zip path doesn't exist, try original file as fallback or fail safe
        val fileToOpen = if (zipFileToCheck.exists()) zipFileToCheck else file

        return ZipFile(fileToOpen).use { zip ->
            zip.isEncrypted
        }
    }

    private fun checkRar(file: File): Boolean {
        var inArchive: IInArchive? = null
        val callback = ArchiveOpenMultipartRarCallback(file.absoluteFile.parentFile ?: file)

        try {

            val modifiedFileName = MultipartArchiveHelper.resolveFirstRarVolume(file).name

            val inStream = callback.getStream(modifiedFileName) ?: return true // Fail safe

            // Open with callback to handle volumes
            inArchive = SevenZip.openInArchive(null, inStream, callback)

            return checkForEncryptedItems(inArchive)

        } catch (e: Exception) {
            throw e
        } finally {
            try { inArchive?.close() } catch (e: Exception) { e.printStackTrace() }
            try { callback.close() } catch (e: Exception) { e.printStackTrace() }
        }
    }

    private fun checkMultipartSevenZip(file: File, firstVolume: File): Boolean {
        var inArchive: IInArchive? = null
        var inStream: VolumedArchiveInStream? = null
        val callback = ArchiveOpenMultipart7zCallback(file.absoluteFile.parentFile ?: file)

        try {
            val modifiedFileName = firstVolume.name

            // VolumedArchiveInStream handles the glue logic for .001 volumes
            inStream = VolumedArchiveInStream(modifiedFileName, callback)

            inArchive = SevenZip.openInArchive(null, inStream)

            return checkForEncryptedItems(inArchive)
        } catch (e: Exception) {
            throw e
        } finally {
            try { inArchive?.close() } catch (e: Exception) { e.printStackTrace() }
            try { inStream?.close() } catch (e: Exception) { e.printStackTrace() }
            try { callback.close() } catch (e: Exception) { e.printStackTrace() }
        }
    }

    private fun checkGenericSevenZip(file: File): Boolean {
        var randomAccessFile: RandomAccessFile? = null
        var inStream: RandomAccessFileInStream? = null
        var inArchive: IInArchive? = null

        try {
            randomAccessFile = RandomAccessFile(file, "r")
            inStream = RandomAccessFileInStream(randomAccessFile)

            inArchive = SevenZip.openInArchive(null, inStream)

            return checkForEncryptedItems(inArchive)
        } catch (e: Exception) {
            throw e
        } finally {
            try { inArchive?.close() } catch (e: Exception) { e.printStackTrace() }
            try { randomAccessFile?.close() } catch (e: Exception) { e.printStackTrace() }
        }
    }

    private fun checkForEncryptedItems(inArchive: IInArchive): Boolean {
        val itemCount = minOf(inArchive.numberOfItems, 10_000)
        for (i in 0 until itemCount) {
            if (Thread.currentThread().isInterrupted) return false
            val isItemEncrypted = inArchive.getProperty(i, PropID.ENCRYPTED) as? Boolean
            if (isItemEncrypted == true) {
                return true
            }
        }
        return false
    }
}
