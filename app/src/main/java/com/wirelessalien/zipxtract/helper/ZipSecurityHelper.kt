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

import android.os.StatFs
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.FileHeader
import net.lingala.zip4j.model.UnzipParameters
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.PropID
import java.io.File

/**
 * Exception thrown when a ZIP archive exceeds configurable resource limits
 * (entry count, uncompressed size, compression ratio, or available storage),
 * allowing the user to optionally override and proceed at their own discretion.
 */
class ZipLimitExceededException(message: String) : ZipException(message)

/**
 * Security validation and safe extraction parameters for zip4j operations.
 * Mitigates Zip Slip, symlink-then-write, and ZIP bomb resource exhaustion.
 */
object ZipSecurityHelper {

    const val DEFAULT_MAX_ENTRY_COUNT = 50_000
    const val DEFAULT_MAX_TOTAL_UNCOMPRESSED_SIZE = 10L * 1024 * 1024 * 1024 // 10 GB
    const val DEFAULT_MAX_COMPRESSION_RATIO = 100.0
    const val RATIO_CHECK_MIN_UNCOMPRESSED_SIZE = 10L * 1024 * 1024 // 10 MB

    /**
     * Returns [UnzipParameters] with symbolic link extraction disabled.
     */
    fun createSafeUnzipParameters(): UnzipParameters {
        return UnzipParameters().apply {
            isExtractSymbolicLinks = false
        }
    }

    /**
     * Returns available bytes on the filesystem containing [dir], or null if unavailable
     * (e.g. in JVM unit tests where [StatFs] is not mocked).
     */
    fun getAvailableBytes(dir: File): Long? {
        return try {
            val target = generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() } ?: dir
            val stat = StatFs(target.absolutePath)
            if (stat.totalBytes <= 0L) null else stat.availableBytes
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Checks whether a ZIP [FileHeader] represents a Unix symbolic link (POSIX S_IFLNK = 0xA000).
     */
    fun isSymbolicLink(header: FileHeader): Boolean {
        val attrs = header.externalFileAttributes ?: return false
        if (attrs.size < 4) return false
        return (attrs[3].toInt() and 0xF0) == 0xA0
    }

    /**
     * Validates [headers] against Zip Slip path traversal, symbolic links, and (unless [bypassLimits]
     * is true) entry count, compression ratio, and uncompressed size / available storage limits.
     */
    fun validateZipEntries(
        headers: List<FileHeader>,
        destinationDir: File,
        maxEntryCount: Int = DEFAULT_MAX_ENTRY_COUNT,
        maxTotalUncompressedSize: Long = DEFAULT_MAX_TOTAL_UNCOMPRESSED_SIZE,
        maxCompressionRatio: Double = DEFAULT_MAX_COMPRESSION_RATIO,
        availableBytes: Long? = getAvailableBytes(destinationDir),
        bypassLimits: Boolean = false
    ) {
        if (!bypassLimits && headers.size > maxEntryCount) {
            throw ZipLimitExceededException("ZIP archive exceeds maximum allowed entry count (${headers.size} > $maxEntryCount)")
        }

        val canonicalDstPath = destinationDir.canonicalPath
        val safeDstPath = if (canonicalDstPath.endsWith(File.separator)) {
            canonicalDstPath
        } else {
            canonicalDstPath + File.separator
        }

        var totalUncompressedSize = 0L

        for (header in headers) {
            val normalizedName = header.fileName.replace('\\', '/')
            val destFile = File(destinationDir, normalizedName)
            val canonicalTarget = destFile.canonicalPath
            if (!canonicalTarget.startsWith(safeDstPath) && canonicalTarget != canonicalDstPath) {
                throw ZipException("Zip Slip detected: ${header.fileName}")
            }

            if (isSymbolicLink(header)) {
                throw ZipException("Symbolic links are not allowed in ZIP archives: ${header.fileName}")
            }

            if (!bypassLimits) {
                val entryUncompressedSize = header.uncompressedSize
                if (entryUncompressedSize > 0) {
                    if (totalUncompressedSize > maxTotalUncompressedSize - entryUncompressedSize) {
                        throw ZipLimitExceededException("ZIP archive exceeds maximum allowed uncompressed size ($maxTotalUncompressedSize bytes)")
                    }
                    totalUncompressedSize += entryUncompressedSize

                    if (entryUncompressedSize >= RATIO_CHECK_MIN_UNCOMPRESSED_SIZE) {
                        if (header.compressedSize <= 0) {
                            throw ZipLimitExceededException("Suspicious compression ratio detected for ${header.fileName} (0 compressed bytes)")
                        }
                        val ratio = entryUncompressedSize.toDouble() / header.compressedSize.toDouble()
                        if (ratio > maxCompressionRatio) {
                            throw ZipLimitExceededException("Suspicious compression ratio detected for ${header.fileName} (${ratio.toInt()}:1)")
                        }
                    }
                }
            }
        }

        if (!bypassLimits && availableBytes != null) {
            val maxAllowedForStorage = (availableBytes * 0.9).toLong()
            if (totalUncompressedSize > maxAllowedForStorage) {
                throw ZipLimitExceededException("Insufficient storage space: archive requires $totalUncompressedSize bytes, available $availableBytes bytes")
            }
        }
    }

    /**
     * Checks whether a 7-Zip-JBinding [IInArchive] item represents a symbolic or hard link,
     * via `PropID.SYM_LINK`, `PropID.HARD_LINK`, or POSIX S_IFLNK mode bits in `PropID.POSIX_ATTRIB` / `PropID.ATTRIBUTES`.
     */
    fun isSevenZipSymbolicLink(inArchive: IInArchive, index: Int): Boolean {
        if (SevenZipExtractHelper.isArchiveLink(inArchive, index)) return true
        val posixAttrib = (inArchive.getProperty(index, PropID.POSIX_ATTRIB) as? Number)?.toInt()
        if (posixAttrib != null && (posixAttrib and 0xF000) == 0xA000) return true
        val winAttrib = (inArchive.getProperty(index, PropID.ATTRIBUTES) as? Number)?.toInt()
        if (winAttrib != null && ((winAttrib ushr 16) and 0xF000) == 0xA000) return true
        return false
    }

    /**
     * Validates a 7-Zip-JBinding [IInArchive] (e.g. ZIP) against Zip Slip path traversal, symbolic links,
     * and (unless [bypassLimits] is true) entry count, per-entry compression ratio via `PropID.SIZE` / `PropID.PACKED_SIZE`,
     * and total uncompressed size / available storage limits.
     */
    fun validateSevenZipArchive(
        inArchive: IInArchive,
        destinationDir: File,
        bypassLimits: Boolean = false,
        selectedIndices: IntArray? = null,
        maxEntryCount: Int = DEFAULT_MAX_ENTRY_COUNT,
        maxTotalUncompressedSize: Long = DEFAULT_MAX_TOTAL_UNCOMPRESSED_SIZE,
        maxCompressionRatio: Double = DEFAULT_MAX_COMPRESSION_RATIO,
        availableBytes: Long? = getAvailableBytes(destinationDir)
    ) {
        val totalItems = selectedIndices?.size ?: inArchive.numberOfItems
        if (!bypassLimits && totalItems > maxEntryCount) {
            throw ZipLimitExceededException("ZIP archive exceeds maximum allowed entry count ($totalItems > $maxEntryCount)")
        }

        val canonicalDstPath = destinationDir.canonicalPath
        val safeDstPath = if (canonicalDstPath.endsWith(File.separator)) {
            canonicalDstPath
        } else {
            canonicalDstPath + File.separator
        }

        var totalUncompressedSize = 0L
        val indices = selectedIndices?.asSequence() ?: (0 until inArchive.numberOfItems).asSequence()

        for (index in indices) {
            val rawPath = inArchive.getProperty(index, PropID.PATH) as? String
            val entryName = rawPath ?: "#$index"

            if (!rawPath.isNullOrBlank()) {
                val normalizedName = rawPath.replace('\\', '/')
                val destFile = File(destinationDir, normalizedName)
                val canonicalTarget = destFile.canonicalPath
                if (!canonicalTarget.startsWith(safeDstPath) && canonicalTarget != canonicalDstPath) {
                    throw ZipException("Zip Slip detected: $rawPath")
                }
            }

            if (isSevenZipSymbolicLink(inArchive, index)) {
                throw ZipException("Symbolic links are not allowed in ZIP archives: $entryName")
            }

            if (!bypassLimits) {
                val entryUncompressedSize = (inArchive.getProperty(index, PropID.SIZE) as? Number)?.toLong() ?: -1L
                if (entryUncompressedSize > 0) {
                    if (totalUncompressedSize > maxTotalUncompressedSize - entryUncompressedSize) {
                        throw ZipLimitExceededException("ZIP archive exceeds maximum allowed uncompressed size ($maxTotalUncompressedSize bytes)")
                    }
                    totalUncompressedSize += entryUncompressedSize

                    if (entryUncompressedSize >= RATIO_CHECK_MIN_UNCOMPRESSED_SIZE) {
                        val packedSize = (inArchive.getProperty(index, PropID.PACKED_SIZE) as? Number)?.toLong() ?: -1L
                        if (packedSize <= 0L) {
                            throw ZipLimitExceededException("Suspicious compression ratio detected for $entryName (0 compressed bytes)")
                        }
                        val ratio = entryUncompressedSize.toDouble() / packedSize.toDouble()
                        if (ratio > maxCompressionRatio) {
                            throw ZipLimitExceededException("Suspicious compression ratio detected for $entryName (${ratio.toInt()}:1)")
                        }
                    }
                }
            }
        }

        if (!bypassLimits && availableBytes != null) {
            val maxAllowedForStorage = (availableBytes * 0.9).toLong()
            if (totalUncompressedSize > maxAllowedForStorage) {
                throw ZipLimitExceededException("Insufficient storage space: archive requires $totalUncompressedSize bytes, available $availableBytes bytes")
            }
        }
    }

    /**
     * Checks whether runtime extraction progress has exceeded safe size or storage bounds.
     * Returns an error message if a limit was breached, or null if within bounds (or if [bypassLimits] is true).
     */
    fun checkRuntimeLimits(
        bytesWritten: Long,
        destinationDir: File,
        maxTotalUncompressedSize: Long = DEFAULT_MAX_TOTAL_UNCOMPRESSED_SIZE,
        initialAvailableBytes: Long? = null,
        bypassLimits: Boolean = false
    ): String? {
        if (bypassLimits) return null
        if (bytesWritten > maxTotalUncompressedSize) {
            return "Extraction aborted: output exceeded maximum allowed size ($maxTotalUncompressedSize bytes)"
        }
        val currentAvailable = getAvailableBytes(destinationDir)
        if (currentAvailable != null && currentAvailable < 10L * 1024 * 1024) {
            return "Extraction aborted: device storage critically low"
        }
        if (initialAvailableBytes != null && bytesWritten > (initialAvailableBytes * 0.95).toLong()) {
            return "Extraction aborted: output exceeded available storage"
        }
        return null
    }
}
