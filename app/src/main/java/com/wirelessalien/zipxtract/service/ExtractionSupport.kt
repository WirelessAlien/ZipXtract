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

import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.ZipLimitExceededException
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.SevenZipException
import java.io.File
import java.io.IOException

/** Thrown from 7-Zip-JBinding callbacks when the user cancelled. 7-Zip-JBinding wraps it, so look for it with [ExtractionSupport.isCancelled]. */
class ExtractionCancelledException : SevenZipException("Cancelled")

/** Thrown from 7-Zip-JBinding callbacks when an item of an encrypted archive failed to decrypt. */
class WrongPasswordException : SevenZipException("Wrong password")

/** Thrown from 7-Zip-JBinding callbacks on a CRC or data error of an item that is not encrypted. */
class DamagedArchiveException : SevenZipException("Damaged archive")

/** UNREADABLE_HEADER: a 7z file that cannot be opened. With encrypted file names this is what a wrong password looks like. */
enum class ExtractFailure { WRONG_PASSWORD, DAMAGED, UNREADABLE_HEADER }

enum class ExtractConflictPolicy {
    ASK, REPLACE, SKIP, KEEP_BOTH;

    companion object {
        fun fromString(value: String?): ExtractConflictPolicy =
            entries.firstOrNull { it.name == value } ?: ASK
    }
}

class TypeMismatchException(val entryPath: String) :
    IOException("Cannot replace existing item at \"$entryPath\" because one is a file and the other is a folder")

data class ConflictScanResult(
    val conflictCount: Int,
    val hasTypeMismatch: Boolean,
    val firstMismatchPath: String?
)

object ExtractionSupport {

    /**
     * 7-Zip-JBinding 16.02 never reports WRONG_PASSWORD. A wrong password shows up as DATAERROR or
     * CRCERROR on an encrypted item, so those results count as a wrong password only for encrypted items.
     * Returns null for results that are not a data failure (OK, UNSUPPORTEDMETHOD).
     */
    fun classify(result: ExtractOperationResult?, encrypted: Boolean): ExtractFailure? = when (result) {
        ExtractOperationResult.WRONG_PASSWORD -> ExtractFailure.WRONG_PASSWORD
        ExtractOperationResult.DATAERROR, ExtractOperationResult.CRCERROR ->
            if (encrypted) ExtractFailure.WRONG_PASSWORD else ExtractFailure.DAMAGED
        ExtractOperationResult.UNAVAILABLE, ExtractOperationResult.HEADERS_ERROR,
        ExtractOperationResult.UNEXPECTED_END -> ExtractFailure.DAMAGED
        else -> null
    }

    /** The exception to throw out of a callback for [failure]. */
    fun exceptionFor(failure: ExtractFailure): SevenZipException = when (failure) {
        ExtractFailure.WRONG_PASSWORD -> WrongPasswordException()
        ExtractFailure.DAMAGED, ExtractFailure.UNREADABLE_HEADER -> DamagedArchiveException()
    }

    /**
     * 7-Zip-JBinding cannot tell a wrong password for encrypted file names from "not an archive"
     * (both: "can't be opened with any of the registered codecs"). The 7z signature tells them apart.
     */
    fun hasSevenZipSignature(file: File): Boolean = try {
        file.inputStream().use { input ->
            val head = ByteArray(6)
            var n = 0
            while (n < head.size) {
                val r = input.read(head, n, head.size - n)
                if (r < 0) break
                n += r
            }
            n == head.size && head.contentEquals(SEVEN_Z_SIGNATURE)
        }
    } catch (e: java.io.IOException) {
        false
    }

    private val SEVEN_Z_SIGNATURE = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)

    fun isCancelled(t: Throwable?): Boolean = causeChain(t).any { it is ExtractionCancelledException }

    fun typeMismatchOf(t: Throwable?): TypeMismatchException? =
        causeChain(t).filterIsInstance<TypeMismatchException>().firstOrNull()

    fun zipLimitExceededOf(t: Throwable?): ZipLimitExceededException? =
        causeChain(t).filterIsInstance<ZipLimitExceededException>().firstOrNull()

    /** Failure carried by [t] or one of its causes, or null. */
    fun failureOf(t: Throwable?): ExtractFailure? = causeChain(t).firstNotNullOfOrNull {
        when (it) {
            is WrongPasswordException -> ExtractFailure.WRONG_PASSWORD
            is DamagedArchiveException -> ExtractFailure.DAMAGED
            else -> null
        }
    }

    private fun causeChain(t: Throwable?): Sequence<Throwable> =
        generateSequence(t) { if (it.cause === it) null else it.cause }.take(16)

    /**
     * Resolves the destination directory for an extraction run.
     * When [createSubfolder] is true, picks a unique child directory named after [baseName].
     * When [createSubfolder] is false, extracts directly into [parentDir].
     */
    fun resolveDestinationDir(parentDir: File, baseName: String, createSubfolder: Boolean): File {
        if (!createSubfolder) {
            if (!parentDir.exists()) {
                parentDir.mkdirs()
            }
            return parentDir
        }
        val safeBaseName = baseName.ifEmpty { "extracted" }
        var newFileName = safeBaseName
        var destinationDir = File(parentDir, newFileName)
        var counter = 1
        while (destinationDir.exists()) {
            newFileName = "$safeBaseName ($counter)"
            destinationDir = File(parentDir, newFileName)
            counter++
        }
        return destinationDir
    }

    /**
     * Removes the output directory of a failed or cancelled run. Only deletes when [createSubfolder]
     * is true (the run created [dir] itself); never deletes an existing parent directory.
     */
    fun discard(dir: File?, createSubfolder: Boolean = true) {
        if (createSubfolder && dir != null && dir.exists()) dir.deleteRecursively()
    }

    private fun hasFileAncestor(destinationDir: File, target: File): Boolean {
        var current = target.parentFile
        while (current != null && current != destinationDir) {
            if (current.exists() && current.isFile) return true
            current = current.parentFile
        }
        return false
    }

    /**
     * Returns true if [dir] is an existing directory containing at least one entry.
     * Used to short-circuit conflict scans when extracting into an empty or new directory.
     */
    fun hasExistingEntries(dir: File): Boolean =
        dir.isDirectory && (dir.list()?.isNotEmpty() == true)

    private class DirListing(
        val dir: File,
        val exact: HashMap<String, File>,
        val lower: HashMap<String, File>
    ) {
        private val isDirCache = HashMap<String, Boolean>()

        fun resolve(name: String): File? {
            exact[name]?.let { return it }
            val lowerMatch = lower[name.lowercase()] ?: return null
            // Verify with OS so case-insensitive FUSE matches while case-sensitive FS does not.
            val candidate = File(dir, name)
            return if (candidate.exists()) {
                exact[name] = candidate
                isDirCache[name] = candidate.isDirectory
                candidate
            } else {
                null
            }
        }

        fun isDirectory(name: String, file: File): Boolean =
            isDirCache.getOrPut(name) { file.isDirectory }
    }

    private class CachedDirTree(private val destinationDir: File) {
        private val dirCache = HashMap<String, DirListing?>()
        private var dstCanonical: String = ""
        private var safeDstPrefix: String = ""
        val isEmptyRoot: Boolean

        init {
            val rootFiles = destinationDir.listFiles()
            if (rootFiles == null || rootFiles.isEmpty()) {
                isEmptyRoot = true
            } else {
                isEmptyRoot = false
                dstCanonical = destinationDir.canonicalPath
                safeDstPrefix = if (dstCanonical.endsWith(File.separator)) dstCanonical else dstCanonical + File.separator
                dirCache[""] = buildListing(destinationDir, rootFiles)
            }
        }

        private fun buildListing(dir: File, files: Array<File>): DirListing {
            val exact = HashMap<String, File>(files.size * 2)
            val lower = HashMap<String, File>(files.size * 2)
            for (f in files) {
                val n = f.name
                exact[n] = f
                lower.putIfAbsent(n.lowercase(), f)
            }
            return DirListing(dir, exact, lower)
        }

        fun getListing(relDir: String, dirFile: File): DirListing? {
            if (dirCache.containsKey(relDir)) {
                return dirCache[relDir]
            }
            val canonical = try {
                dirFile.canonicalPath
            } catch (_: IOException) {
                dirCache[relDir] = null
                return null
            }
            if (!canonical.startsWith(safeDstPrefix) && canonical != dstCanonical) {
                dirCache[relDir] = null
                return null
            }
            val files = dirFile.listFiles()
            val listing = if (files != null && files.isNotEmpty()) buildListing(dirFile, files) else null
            dirCache[relDir] = listing
            return listing
        }

        /**
         * Looks up [cleanPath] in the cached directory tree.
         * Returns `null` if [cleanPath] has no existing target and no file ancestor.
         * Returns `(isAncestorMismatch, existingIsDir)` when a file ancestor or existing leaf is found.
         */
        fun probe(cleanPath: String): Pair<Boolean, Boolean>? {
            if (isEmptyRoot) return null
            var parentRel = ""
            var parentFile = destinationDir
            var start = 0
            val len = cleanPath.length
            while (start < len) {
                val slash = cleanPath.indexOf('/', start)
                val end = if (slash == -1) len else slash
                val seg = cleanPath.substring(start, end)
                val isLeaf = slash == -1

                val listing = getListing(parentRel, parentFile) ?: return null
                val existing = listing.resolve(seg) ?: return null
                val existingIsDir = listing.isDirectory(seg, existing)

                if (!isLeaf) {
                    if (!existingIsDir) {
                        return true to false
                    }
                    parentRel = if (parentRel.isEmpty()) seg else "$parentRel/$seg"
                    parentFile = existing
                    start = end + 1
                } else {
                    return false to existingIsDir
                }
            }
            return null
        }
    }

    /**
     * Scans archive entries against [destinationDir] before writing any files.
     * Detects both file collisions and file-vs-directory type mismatches.
     * Uses a lazy per-directory listing cache so non-existent subtrees require zero filesystem syscalls.
     */
    fun scanEntryConflicts(
        destinationDir: File,
        entries: Sequence<Pair<String, Boolean>>,
        archiveName: String? = null
    ): ConflictScanResult {
        val tree = CachedDirTree(destinationDir)
        if (tree.isEmptyRoot) {
            return ConflictScanResult(0, false, null)
        }

        var conflictCount = 0
        var hasTypeMismatch = false
        var firstMismatchPath: String? = null

        for ((rawPath, isDir) in entries) {
            val cleanPath = try {
                if (rawPath.isBlank()) {
                    if (archiveName != null && !isDir) FileUtils.fallbackArchiveEntryName(archiveName) else ""
                } else {
                    FileUtils.sanitizeRelativePath(rawPath).replace('\\', '/')
                }
            } catch (_: SecurityException) {
                continue
            }
            if (cleanPath.isEmpty()) continue

            val hit = tree.probe(cleanPath) ?: continue
            val (isAncestorMismatch, existingIsDir) = hit
            if (isAncestorMismatch) {
                conflictCount++
                hasTypeMismatch = true
                if (firstMismatchPath == null) firstMismatchPath = cleanPath
            } else if (!isDir) {
                conflictCount++
                if (existingIsDir) {
                    hasTypeMismatch = true
                    if (firstMismatchPath == null) firstMismatchPath = cleanPath
                }
            } else if (!existingIsDir) {
                conflictCount++
                hasTypeMismatch = true
                if (firstMismatchPath == null) firstMismatchPath = cleanPath
            }
        }
        return ConflictScanResult(conflictCount, hasTypeMismatch, firstMismatchPath)
    }

    /**
     * Batch-friendly target resolver backed by a lazy directory-listing cache.
     * Matches [resolveEntryTarget] semantics without per-entry filesystem syscalls on non-existent paths.
     */
    class CachedEntryResolver(
        private val destinationDir: File,
        private val policy: ExtractConflictPolicy
    ) {
        private val tree = CachedDirTree(destinationDir)
        val renamedDirs = mutableMapOf<String, String>()

        fun resolve(rawRelativePath: String, isDir: Boolean): File? {
            val cleanPath = try {
                FileUtils.sanitizeRelativePath(rawRelativePath).replace('\\', '/')
            } catch (_: SecurityException) {
                return null
            }
            if (cleanPath.isEmpty()) {
                return if (isDir) destinationDir else null
            }

            val effectivePath = rewriteWithRenamedDirs(cleanPath, renamedDirs)
            val hit = tree.probe(effectivePath)
            if (hit == null) {
                return File(destinationDir, effectivePath)
            }

            val (ancestorMismatch, existingIsDir) = hit
            var target = File(destinationDir, effectivePath)
            if (ancestorMismatch) {
                when (policy) {
                    ExtractConflictPolicy.REPLACE, ExtractConflictPolicy.ASK -> throw TypeMismatchException(cleanPath)
                    ExtractConflictPolicy.SKIP -> return null
                    ExtractConflictPolicy.KEEP_BOTH -> {
                        val remapped = remapBlockedAncestor(destinationDir, cleanPath, effectivePath, renamedDirs)
                        target = File(destinationDir, remapped)
                        return if (!target.exists()) target else {
                            if (isDir) {
                                if (target.isFile) {
                                    val parent = target.parentFile ?: destinationDir
                                    val uniqueDir = FileUtils.getUniqueDestinationFile(parent, target.name, isDirectory = true)
                                    renamedDirs[cleanPath] = uniqueDir.relativeTo(destinationDir).path.replace('\\', '/')
                                    uniqueDir
                                } else target
                            } else {
                                FileUtils.getUniqueDestinationFile(target.parentFile ?: destinationDir, target.name, isDirectory = false)
                            }
                        }
                    }
                }
            }

            return when (policy) {
                ExtractConflictPolicy.REPLACE, ExtractConflictPolicy.ASK -> {
                    if (existingIsDir != isDir) throw TypeMismatchException(cleanPath)
                    target
                }
                ExtractConflictPolicy.SKIP -> {
                    if (isDir) {
                        if (!existingIsDir) null else target
                    } else {
                        null
                    }
                }
                ExtractConflictPolicy.KEEP_BOTH -> {
                    if (isDir) {
                        if (!existingIsDir) {
                            val parent = target.parentFile ?: destinationDir
                            val uniqueDir = FileUtils.getUniqueDestinationFile(parent, target.name, isDirectory = true)
                            renamedDirs[cleanPath] = uniqueDir.relativeTo(destinationDir).path.replace('\\', '/')
                            uniqueDir
                        } else {
                            target
                        }
                    } else {
                        val parent = target.parentFile ?: destinationDir
                        FileUtils.getUniqueDestinationFile(parent, target.name, isDirectory = false)
                    }
                }
            }
        }
    }

    /**
     * Resolves the output [File] for an archive entry under [policy], or returns null if the entry
     * should be skipped. Throws [TypeMismatchException] if [policy] is [ExtractConflictPolicy.REPLACE]
     * and a file-vs-directory type mismatch is encountered.
     */
    fun resolveEntryTarget(
        destinationDir: File,
        rawRelativePath: String,
        isDir: Boolean,
        policy: ExtractConflictPolicy,
        renamedDirs: MutableMap<String, String> = mutableMapOf()
    ): File? {
        val cleanPath = try {
            FileUtils.sanitizeRelativePath(rawRelativePath).replace('\\', '/')
        } catch (_: SecurityException) {
            return null
        }
        if (cleanPath.isEmpty()) {
            return if (isDir) destinationDir else null
        }

        val effectivePath = rewriteWithRenamedDirs(cleanPath, renamedDirs)
        var target = File(destinationDir, effectivePath)

        // Check if any ancestor directory is blocked by an existing file
        val ancestorMismatch = hasFileAncestor(destinationDir, target)
        if (ancestorMismatch) {
            when (policy) {
                ExtractConflictPolicy.REPLACE, ExtractConflictPolicy.ASK -> throw TypeMismatchException(cleanPath)
                ExtractConflictPolicy.SKIP -> return null
                ExtractConflictPolicy.KEEP_BOTH -> {
                    val remapped = remapBlockedAncestor(destinationDir, cleanPath, effectivePath, renamedDirs)
                    target = File(destinationDir, remapped)
                }
            }
        }

        return when (policy) {
            ExtractConflictPolicy.REPLACE, ExtractConflictPolicy.ASK -> {
                if (target.exists() && target.isDirectory != isDir) {
                    throw TypeMismatchException(cleanPath)
                }
                target
            }
            ExtractConflictPolicy.SKIP -> {
                if (isDir) {
                    if (target.exists() && target.isFile) null else target
                } else {
                    if (target.exists()) null else target
                }
            }
            ExtractConflictPolicy.KEEP_BOTH -> {
                if (isDir) {
                    if (target.exists() && target.isFile) {
                        val parent = target.parentFile ?: destinationDir
                        val uniqueDir = FileUtils.getUniqueDestinationFile(parent, target.name, isDirectory = true)
                        val uniqueRel = uniqueDir.relativeTo(destinationDir).path.replace('\\', '/')
                        renamedDirs[cleanPath] = uniqueRel
                        uniqueDir
                    } else {
                        target
                    }
                } else {
                    if (target.exists()) {
                        val parent = target.parentFile ?: destinationDir
                        FileUtils.getUniqueDestinationFile(parent, target.name, isDirectory = false)
                    } else {
                        target
                    }
                }
            }
        }
    }

    private fun rewriteWithRenamedDirs(cleanPath: String, renamedDirs: Map<String, String>): String {
        if (renamedDirs.isEmpty()) return cleanPath
        var bestPrefix: String? = null
        for (prefix in renamedDirs.keys) {
            if (cleanPath == prefix || cleanPath.startsWith("$prefix/")) {
                if (bestPrefix == null || prefix.length > bestPrefix.length) {
                    bestPrefix = prefix
                }
            }
        }
        if (bestPrefix == null) return cleanPath
        val mappedPrefix = renamedDirs.getValue(bestPrefix)
        return if (cleanPath == bestPrefix) mappedPrefix else mappedPrefix + cleanPath.substring(bestPrefix.length)
    }

    private fun remapBlockedAncestor(
        destinationDir: File,
        cleanPath: String,
        effectivePath: String,
        renamedDirs: MutableMap<String, String>
    ): String {
        val cleanSegments = cleanPath.split('/').filter { it.isNotEmpty() }
        val segments = effectivePath.split('/').filter { it.isNotEmpty() }
        var currentDir = destinationDir
        var currentRel = ""
        for (i in 0 until segments.size - 1) {
            val seg = segments[i]
            val candidate = File(currentDir, seg)
            val origPrefix = if (i < cleanSegments.size) {
                cleanSegments.take(i + 1).joinToString("/")
            } else {
                segments.take(i + 1).joinToString("/")
            }
            if (candidate.exists() && candidate.isFile) {
                val uniqueDir = FileUtils.getUniqueDestinationFile(currentDir, seg, isDirectory = true)
                val uniqueRel = uniqueDir.relativeTo(destinationDir).path.replace('\\', '/')
                renamedDirs[origPrefix] = uniqueRel
                currentDir = uniqueDir
                currentRel = uniqueRel
            } else {
                currentDir = candidate
                currentRel = if (currentRel.isEmpty()) seg else "$currentRel/$seg"
            }
        }
        val leaf = segments.last()
        return if (currentRel.isEmpty()) leaf else "$currentRel/$leaf"
    }
}

