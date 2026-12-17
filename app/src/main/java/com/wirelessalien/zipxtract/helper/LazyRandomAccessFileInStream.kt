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

package com.wirelessalien.zipxtract.helper

import net.sf.sevenzipjbinding.ISequentialInStream
import net.sf.sevenzipjbinding.SevenZipException
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Lazily opens [file] on the first [read] call and closes the underlying [RandomAccessFile]
 * immediately upon reaching EOF (`read` returning `0`), preventing EMFILE FD exhaustion
 * when archiving or updating large file trees with 7-Zip-JBinding.
 */
class LazyRandomAccessFileInStream(private val file: File) : ISequentialInStream, Closeable {
    private var raf: RandomAccessFile? = null
    private var closed = false

    @Synchronized
    @Throws(SevenZipException::class)
    override fun read(data: ByteArray): Int {
        if (closed) return 0
        if (data.isEmpty()) return 0
        return try {
            val stream = raf ?: RandomAccessFile(file, "r").also { raf = it }
            val bytesRead = stream.read(data)
            if (bytesRead <= 0) {
                close()
                0
            } else {
                bytesRead
            }
        } catch (e: IOException) {
            closeQuietly()
            throw SevenZipException("Error reading file: ${file.name}", e)
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        val stream = raf
        raf = null
        stream?.close()
    }

    private fun closeQuietly() {
        try {
            close()
        } catch (_: Exception) {
        }
    }
}
