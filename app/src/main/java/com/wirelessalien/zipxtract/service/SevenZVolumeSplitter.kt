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

import net.sf.sevenzipjbinding.IOutStream
import net.sf.sevenzipjbinding.ISeekableStream
import net.sf.sevenzipjbinding.SevenZipException
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale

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
        val multiplier = when (match.groupValues[2].lowercase(Locale.ROOT)) {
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

    /** True when any volume file (`archive.name.001`, `.002`, ...) already exists alongside [archive]. */
    fun hasAnyVolume(archive: File): Boolean {
        val dir = archive.parentFile ?: return false
        val pattern = Regex("^" + Regex.escape(archive.name) + "\\.\\d{3}$")
        return dir.listFiles()?.any { it.isFile && pattern.matches(it.name) } == true
    }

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
            if (isCancelled()) throw IOException("Cancelled")
            if (!archive.delete()) throw IOException("Could not delete ${archive.name} after splitting")
        } catch (t: Throwable) {
            volumes.forEach { it.delete() }
            throw t
        }
        return volumes
    }

    /** Returns the [TooManyVolumesException] carried by [t] or one of its causes, or null. */
    fun tooManyVolumesOf(t: Throwable?): TooManyVolumesException? =
        generateSequence(t) { if (it.cause === it) null else it.cause }
            .take(16)
            .filterIsInstance<TooManyVolumesException>()
            .firstOrNull()
}

/**
 * [IOutStream] that writes 7-Zip style split volumes (`name.7z.001`, `name.7z.002`, ...) directly
 * during archive creation without creating a full single-file archive first. Keeps at most one
 * volume file descriptor open at a time and checks [SevenZVolumeSplitter.MAX_VOLUMES] as soon as
 * a volume beyond the limit would be created.
 */
class VolumedOutStream(
    private val baseArchive: File,
    private val volumeSize: Long,
    private val isCancelled: () -> Boolean = { false }
) : IOutStream, Closeable {

    init {
        require(volumeSize > 0) { "Volume size must be positive" }
    }

    private val lock = Any()
    private val volumeFiles = mutableListOf<File>()
    private var position = 0L
    private var logicalSize = 0L
    private var openVolumeIndex = -1
    private var openRaf: RandomAccessFile? = null
    private var closed = false

    val volumes: List<File>
        get() = synchronized(lock) { volumeFiles.toList() }

    override fun seek(offset: Long, seekOrigin: Int): Long = synchronized(lock) {
        if (closed) throw SevenZipException("Stream is closed")
        val newPos = when (seekOrigin) {
            ISeekableStream.SEEK_SET -> offset
            ISeekableStream.SEEK_CUR -> position + offset
            ISeekableStream.SEEK_END -> logicalSize + offset
            else -> throw SevenZipException("Unknown seek origin: $seekOrigin")
        }
        if (newPos < 0L) throw SevenZipException("Negative seek offset: $newPos")
        position = newPos
        return position
    }

    override fun write(data: ByteArray): Int = synchronized(lock) {
        if (closed) throw SevenZipException("Stream is closed")
        if (isCancelled()) throw ExtractionCancelledException()
        if (data.isEmpty()) return 0

        var written = 0
        try {
            while (written < data.size) {
                if (isCancelled()) throw ExtractionCancelledException()
                val volIndexLong = (position / volumeSize) + 1L
                if (volIndexLong > SevenZVolumeSplitter.MAX_VOLUMES) {
                    throw SevenZipException(TooManyVolumesException(volIndexLong, SevenZVolumeSplitter.MAX_VOLUMES))
                }
                val volIndex = volIndexLong.toInt()
                val offsetInVol = position % volumeSize
                val remainingInVol = volumeSize - offsetInVol
                val chunk = minOf((data.size - written).toLong(), remainingInVol).toInt()
                val raf = rafForVolume(volIndex)
                raf.seek(offsetInVol)
                raf.write(data, written, chunk)
                position += chunk
                written += chunk
                if (position > logicalSize) logicalSize = position
            }
        } catch (e: SevenZipException) {
            throw e
        } catch (e: IOException) {
            throw SevenZipException(e)
        }
        return written
    }

    override fun setSize(newSize: Long) = synchronized(lock) {
        if (closed) throw SevenZipException("Stream is closed")
        if (newSize < 0L) throw SevenZipException("Negative size: $newSize")
        val neededVolumesLong = if (newSize == 0L) 0L else SevenZVolumeSplitter.volumeCount(newSize, volumeSize)
        if (neededVolumesLong > SevenZVolumeSplitter.MAX_VOLUMES) {
            throw SevenZipException(TooManyVolumesException(neededVolumesLong, SevenZVolumeSplitter.MAX_VOLUMES))
        }
        val neededVolumes = neededVolumesLong.toInt()
        try {
            if (neededVolumes == 0) {
                closeCurrentRaf()
                while (volumeFiles.isNotEmpty()) {
                    volumeFiles.removeAt(volumeFiles.lastIndex).delete()
                }
            } else {
                if (neededVolumes > volumeFiles.size) {
                    ensureVolumeExists(neededVolumes)
                } else if (neededVolumes < volumeFiles.size) {
                    if (openVolumeIndex > neededVolumes) closeCurrentRaf()
                    while (volumeFiles.size > neededVolumes) {
                        volumeFiles.removeAt(volumeFiles.lastIndex).delete()
                    }
                }
                val tail = newSize % volumeSize
                val lastVolLength = if (tail == 0L) volumeSize else tail
                rafForVolume(neededVolumes).setLength(lastVolLength)
            }
            logicalSize = newSize
        } catch (e: SevenZipException) {
            throw e
        } catch (e: IOException) {
            throw SevenZipException(e)
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            closeCurrentRaf()
        }
    }

    fun deleteVolumes() = synchronized(lock) {
        closed = true
        closeCurrentRaf()
        volumeFiles.forEach { it.delete() }
        volumeFiles.clear()
    }

    private fun closeCurrentRaf() {
        try {
            openRaf?.close()
        } finally {
            openRaf = null
            openVolumeIndex = -1
        }
    }

    private fun ensureVolumeExists(volIndex: Int): File {
        if (volIndex > SevenZVolumeSplitter.MAX_VOLUMES) {
            throw SevenZipException(TooManyVolumesException(volIndex.toLong(), SevenZVolumeSplitter.MAX_VOLUMES))
        }
        while (volumeFiles.size < volIndex) {
            val nextIndex = volumeFiles.size + 1
            if (volumeFiles.isNotEmpty()) {
                val prevIndex = nextIndex - 1
                if (openVolumeIndex == prevIndex && openRaf != null) {
                    if (openRaf!!.length() < volumeSize) openRaf!!.setLength(volumeSize)
                } else {
                    val prevFile = volumeFiles[prevIndex - 1]
                    if (prevFile.length() < volumeSize) {
                        RandomAccessFile(prevFile, "rw").use { it.setLength(volumeSize) }
                    }
                }
            }
            val volFile = SevenZVolumeSplitter.volumeFile(baseArchive, nextIndex)
            if (volFile.exists()) {
                throw SevenZipException(IOException("${volFile.name} already exists"))
            }
            RandomAccessFile(volFile, "rw").close()
            volumeFiles.add(volFile)
        }
        return volumeFiles[volIndex - 1]
    }

    private fun rafForVolume(volIndex: Int): RandomAccessFile {
        if (openVolumeIndex == volIndex && openRaf != null) return openRaf!!
        closeCurrentRaf()
        val file = ensureVolumeExists(volIndex)
        val raf = RandomAccessFile(file, "rw")
        openRaf = raf
        openVolumeIndex = volIndex
        return raf
    }
}
