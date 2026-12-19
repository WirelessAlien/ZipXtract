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


import net.sf.sevenzipjbinding.*
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile

class ArchiveOpenMultipartRarCallback(
    private val parentDir: File,
    private val passwordProvider: (() -> CharArray?)? = null
) : IArchiveOpenVolumeCallback, IArchiveOpenCallback, ICryptoGetTextPassword {
    private val openedRandomAccessFileList = HashMap<String, RandomAccessFile>()
    private var name: String? = null

    override fun cryptoGetTextPassword(): String {
        val chars = passwordProvider?.invoke() ?: return ""
        return String(chars)
    }

    @Throws(SevenZipException::class)
    override fun getProperty(propID: PropID): Any? {
        return if (propID == PropID.NAME) name else null
    }

    private fun resolveSafeVolumeFile(filename: String): File {
        val normalized = filename.replace('\u0000', '_').replace('\\', '/')
        val safeName = File(normalized).name
        if (safeName.isEmpty() || safeName == "." || safeName == "..") {
            throw SevenZipException("Invalid multipart RAR volume name: $filename")
        }
        val parentCanonical = parentDir.canonicalPath
        val safePrefix = if (parentCanonical.endsWith(File.separator)) {
            parentCanonical
        } else {
            parentCanonical + File.separator
        }
        val candidate = File(parentDir, safeName)
        if (!candidate.canonicalPath.startsWith(safePrefix)) {
            throw SevenZipException("Path traversal detected in multipart RAR volume: $filename")
        }
        return candidate
    }

    @Throws(SevenZipException::class)
    override fun getStream(filename: String): IInStream? {
        try {
            val file = resolveSafeVolumeFile(filename)
            val safeKey = file.canonicalPath
            var randomAccessFile = openedRandomAccessFileList[safeKey]
            if (randomAccessFile != null) {
                if (!randomAccessFile.channel.isOpen) {
                    randomAccessFile = RandomAccessFile(file, "r")
                    openedRandomAccessFileList[safeKey] = randomAccessFile
                } else {
                    randomAccessFile.seek(0)
                }
                name = file.name
                return RandomAccessFileInStream(randomAccessFile)
            }

            if (file.exists()) {
                randomAccessFile = RandomAccessFile(file, "r")
                openedRandomAccessFileList[safeKey] = randomAccessFile
                name = file.name
                return RandomAccessFileInStream(randomAccessFile)
            }
            return null
        } catch (e: SevenZipException) {
            throw e
        } catch (e: FileNotFoundException) {
            return null
        } catch (e: Exception) {
            throw SevenZipException("Error opening file", e)
        }
    }

    fun close() {
        for (file in openedRandomAccessFileList.values) {
            try {
                file.close()
            } catch (e: IOException) {
                e.printStackTrace()
            }
        }
        openedRandomAccessFileList.clear()
    }

    @Throws(SevenZipException::class)
    override fun setCompleted(files: Long?, bytes: Long?) {}

    @Throws(SevenZipException::class)
    override fun setTotal(files: Long?, bytes: Long?) {}
}