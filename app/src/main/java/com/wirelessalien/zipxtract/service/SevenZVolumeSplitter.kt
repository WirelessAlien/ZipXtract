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
package com.wirelessalien.zipxtract.service

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** Thrown when the requested volume size would need more than [SevenZVolumeSplitter.MAX_VOLUMES] volumes. */
class TooManyVolumesException(val count: Long, val limit: Int) :
    IOException("Too many volumes ($count). The limit is $limit; use a larger volume size")

/**
 * Splits a finished 7z archive into 7-Zip style volumes (name.7z.001, name.7z.002, ...).
 * A 7-Zip volume set is the plain archive cut into byte ranges, so this is compatible
 * with 7-Zip's own "Split to volumes" output.
 */
object SevenZVolumeSplitter {

    const val MAX_VOLUMES = 999
    private const val COPY_BUFFER_SIZE = 64 * 1024

    /**
     * Parses a volume size the way 7-Zip does: digits with an optional unit
     * b, k, m or g (case-insensitive). No unit means bytes.
     * Returns null for empty, malformed, zero or overflowing input.
     */
    fun parseSize(input: String?): Long? {
        val match = Regex("^\\s*(\\d+)\\s*([bBkKmMgG])?\\s*$").matchEntire(input ?: return null) ?: return null
        val number = match.groupValues[1].toLongOrNull() ?: return null
        val multiplier = when (match.groupValues[2].lowercase()) {
            "k" -> 1L shl 10
            "m" -> 1L shl 20
            "g" -> 1L shl 30
            else -> 1L
        }
        val size = try {
            Math.multiplyExact(number, multiplier)
        } catch (e: ArithmeticException) {
            return null
        }
        return if (size > 0) size else null
    }

    /** Number of volumes needed for [length] bytes, at least one. */
    fun volumeCount(length: Long, volumeSize: Long): Long =
        maxOf(1L, (length / volumeSize) + if (length % volumeSize != 0L) 1L else 0L)

    fun volumeFile(archive: File, index: Int): File =
        File(archive.parentFile, archive.name + "." + index.toString().padStart(3, '0'))

    /**
     * Copies [archive] into volumes of at most [volumeSize] bytes using a fixed-size buffer.
     * On success the original is deleted and the volume files are returned. On any failure
     * the partial volumes are removed and the original is left untouched.
     */
    fun split(archive: File, volumeSize: Long, isCancelled: () -> Boolean = { false }): List<File> {
        require(volumeSize > 0) { "Volume size must be positive" }
        val length = archive.length()
        val count = volumeCount(length, volumeSize)
        if (count > MAX_VOLUMES) throw TooManyVolumesException(count, MAX_VOLUMES)
        val volumes = mutableListOf<File>()
        try {
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            FileInputStream(archive).use { input ->
                for (index in 1..count.toInt()) {
                    val volume = volumeFile(archive, index)
                    if (volume.exists()) throw IOException("${volume.name} already exists")
                    volumes.add(volume)
                    var remaining = volumeSize
                    FileOutputStream(volume).use { output ->
                        while (remaining > 0) {
                            if (isCancelled()) throw IOException("Cancelled")
                            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            remaining -= read
                        }
                    }
                }
            }
            if (volumes.sumOf { it.length() } != length) throw IOException("Volume sizes do not add up to the archive size")
        } catch (e: Exception) {
            volumes.forEach { it.delete() }
            throw e
        }
        if (!archive.delete()) throw IOException("Could not delete ${archive.name} after splitting")
        return volumes
    }
}
