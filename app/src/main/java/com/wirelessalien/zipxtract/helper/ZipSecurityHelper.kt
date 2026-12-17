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
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream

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
    const val DEFAULT_MAX_TOTAL_UNCOMPRESSED_SIZE = 50L * 1024 * 1024 * 1024 // 50 GB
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
        var totalCompressedSize = 0L

        for (header in headers) {
            val normalizedName = header.fileName.replace('\\', '/')
            val destFile = File(destinationDir, normalizedName)
            val canonicalTarget = destFile.canonicalPath
            val isAtRoot = canonicalTarget == canonicalDstPath
            if ((!isAtRoot && !canonicalTarget.startsWith(safeDstPath)) || (isAtRoot && !header.isDirectory)) {
                throw ZipException("Zip Slip detected: ${header.fileName}")
            }

            if (isSymbolicLink(header)) {
                throw ZipException("Symbolic links are not allowed in ZIP archives: ${header.fileName}")
            }

            if (!bypassLimits) {
                if (header.compressedSize > 0) {
                    totalCompressedSize += header.compressedSize
                }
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

        if (!bypassLimits && totalUncompressedSize >= RATIO_CHECK_MIN_UNCOMPRESSED_SIZE) {
            if (totalCompressedSize <= 0L) {
                throw ZipLimitExceededException("Suspicious archive-wide compression ratio detected (0 compressed bytes)")
            }
            val archiveRatio = totalUncompressedSize.toDouble() / totalCompressedSize.toDouble()
            if (archiveRatio > maxCompressionRatio) {
                throw ZipLimitExceededException("Suspicious archive-wide compression ratio detected (${archiveRatio.toInt()}:1)")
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
        bypassLimits: Boolean = false,
        totalInputBytes: Long? = null,
        maxCompressionRatio: Double = DEFAULT_MAX_COMPRESSION_RATIO
    ): String? {
        if (bypassLimits) return null
        if (bytesWritten > maxTotalUncompressedSize) {
            return "Extraction aborted: output exceeded maximum allowed size ($maxTotalUncompressedSize bytes)"
        }
        if (totalInputBytes != null && bytesWritten >= RATIO_CHECK_MIN_UNCOMPRESSED_SIZE) {
            val effectiveInput = if (totalInputBytes > 0L) totalInputBytes else 1L
            val ratio = bytesWritten.toDouble() / effectiveInput.toDouble()
            if (ratio > maxCompressionRatio) {
                return "Suspicious compression ratio detected (${ratio.toInt()}:1)"
            }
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

    /**
     * Computes total compressed input size on disk for single or multipart archives.
     */
    fun computeInputSize(file: File): Long {
        val volumes = MultipartArchiveHelper.resolveAllVolumeFiles(file)
        return if (volumes.isEmpty()) file.length() else volumes.sumOf { it.length() }
    }

    /**
     * Unwraps a [Throwable] cause chain to find a [ZipLimitExceededException], if any.
     */
    fun findLimitExceeded(t: Throwable?): ZipLimitExceededException? {
        var cur = t
        val seen = HashSet<Throwable>()
        while (cur != null && seen.add(cur)) {
            if (cur is ZipLimitExceededException) return cur
            cur = cur.cause
        }
        return null
    }
}

/**
 * Lightweight universal runtime extraction guard that enforces entry count,
 * uncompressed size, dynamic compression ratio (vs. input archive size),
 * and available storage bounds across all archive extraction engines.
 */
class ExtractionGuard(
    private val totalInputBytes: Long,
    private val initialAvailableBytes: Long?,
    private val bypassLimits: Boolean = false,
    private val maxEntryCount: Int = ZipSecurityHelper.DEFAULT_MAX_ENTRY_COUNT,
    private val maxTotalUncompressedSize: Long = ZipSecurityHelper.DEFAULT_MAX_TOTAL_UNCOMPRESSED_SIZE,
    private val maxCompressionRatio: Double = ZipSecurityHelper.DEFAULT_MAX_COMPRESSION_RATIO,
    private val ratioCheckMinBytes: Long = ZipSecurityHelper.RATIO_CHECK_MIN_UNCOMPRESSED_SIZE,
    private val checkIntervalBytes: Long = 4L * 1024 * 1024,
    private val destinationDir: File? = null
) {
    var entryCount: Int = 0
        private set
    var bytesWritten: Long = 0L
        private set
    private val effectiveCheckInterval: Long =
        minOf(checkIntervalBytes, maxTotalUncompressedSize.coerceAtLeast(1L)).coerceAtLeast(1L)
    private var nextCheckBytes: Long = effectiveCheckInterval

    fun onEntryStarted() {
        if (bypassLimits) return
        entryCount++
        if (entryCount > maxEntryCount) {
            throw ZipLimitExceededException(
                "Archive exceeds maximum allowed entry count ($entryCount > $maxEntryCount)"
            )
        }
    }

    fun onBytesWritten(count: Int) {
        if (bypassLimits || count <= 0) return
        bytesWritten += count
        checkImmediateLimits()
        if (bytesWritten >= nextCheckBytes) {
            nextCheckBytes = bytesWritten + effectiveCheckInterval
            checkLiveStorage()
        }
    }

    private fun checkImmediateLimits() {
        if (bytesWritten > maxTotalUncompressedSize) {
            throw ZipLimitExceededException(
                "Extraction aborted: output exceeded maximum allowed size ($maxTotalUncompressedSize bytes)"
            )
        }
        if (initialAvailableBytes != null && bytesWritten > (initialAvailableBytes * 0.9).toLong()) {
            throw ZipLimitExceededException(
                "Insufficient storage space: extracted $bytesWritten bytes, available $initialAvailableBytes bytes"
            )
        }
        if (bytesWritten >= ratioCheckMinBytes) {
            val effectiveInputBytes = if (totalInputBytes > 0L) totalInputBytes else 1L
            val ratio = bytesWritten.toDouble() / effectiveInputBytes.toDouble()
            if (ratio > maxCompressionRatio) {
                throw ZipLimitExceededException(
                    "Suspicious compression ratio detected (${ratio.toInt()}:1)"
                )
            }
        }
    }

    private fun checkLiveStorage() {
        val dir = destinationDir ?: return
        val currentAvailable = ZipSecurityHelper.getAvailableBytes(dir)
        if (currentAvailable != null && currentAvailable < 10L * 1024 * 1024) {
            throw ZipLimitExceededException(
                "Extraction aborted: device storage critically low"
            )
        }
    }
}

/**
 * Counting [FilterInputStream] that enforces [ExtractionGuard] byte limits as data is read.
 */
class GuardedInputStream(
    delegate: InputStream,
    private val guard: ExtractionGuard
) : FilterInputStream(delegate) {

    override fun read(): Int {
        val b = super.read()
        if (b != -1) {
            guard.onBytesWritten(1)
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) {
            guard.onBytesWritten(n)
        }
        return n
    }

    override fun skip(n: Long): Long {
        if (n <= 0L) return 0L
        var remaining = n
        var totalSkipped = 0L
        while (remaining > 0L) {
            val chunk = minOf(remaining, Int.MAX_VALUE.toLong())
            val skipped = super.skip(chunk)
            if (skipped <= 0L) break
            var toReport = skipped
            while (toReport > 0L) {
                val reportChunk = minOf(toReport, Int.MAX_VALUE.toLong()).toInt()
                guard.onBytesWritten(reportChunk)
                toReport -= reportChunk
            }
            totalSkipped += skipped
            remaining -= skipped
        }
        return totalSkipped
    }
}
