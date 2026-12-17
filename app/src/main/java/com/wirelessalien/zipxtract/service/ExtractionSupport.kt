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

import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.SevenZipException
import java.io.File

/** Thrown from 7-Zip-JBinding callbacks when the user cancelled. 7-Zip-JBinding wraps it, so look for it with [ExtractionSupport.isCancelled]. */
class ExtractionCancelledException : SevenZipException("Cancelled")

/** Thrown from 7-Zip-JBinding callbacks when an item of an encrypted archive failed to decrypt. */
class WrongPasswordException : SevenZipException("Wrong password")

/** Thrown from 7-Zip-JBinding callbacks on a CRC or data error of an item that is not encrypted. */
class DamagedArchiveException : SevenZipException("Damaged archive")

/** UNREADABLE_HEADER: a 7z file that cannot be opened. With encrypted file names this is what a wrong password looks like. */
enum class ExtractFailure { WRONG_PASSWORD, DAMAGED, UNREADABLE_HEADER }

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
     * Removes the output directory of a failed or cancelled run. Only call this for a directory the run
     * created itself (the services pick a destination name that does not exist yet).
     */
    fun discard(dir: File?) {
        if (dir != null && dir.exists()) {
            com.wirelessalien.zipxtract.helper.FileUtils.deleteRecursivelySafe(dir)
        }
    }

    /**
     * Resolves the extraction output directory inside [parentDir].
     * When [createSubfolder] is true, picks a unique non-existent subfolder named after [archiveFile]
     * and creates it. When false, returns [parentDir] directly without creating a subfolder.
     */
    fun resolveExtractionDestination(
        parentDir: File,
        archiveFile: File,
        createSubfolder: Boolean
    ): ExtractionDestination {
        if (!parentDir.exists()) {
            parentDir.mkdirs()
        }
        if (!createSubfolder) {
            return ExtractionDestination(parentDir, isSubfolderCreated = false)
        }
        val baseFileName = archiveFile.nameWithoutExtension.ifEmpty { archiveFile.name }
        var newFile = File(parentDir, baseFileName)
        var counter = 1
        while (newFile.exists()) {
            newFile = File(parentDir, "$baseFileName ($counter)")
            counter++
        }
        newFile.mkdirs()
        return ExtractionDestination(newFile, isSubfolderCreated = true)
    }

    /**
     * Checks whether [dir] exists (or can be created) and is writable.
     */
    fun isWritableDirectory(dir: File?): Boolean {
        if (dir == null) return false
        if (!dir.exists() && !dir.mkdirs()) return false
        return dir.isDirectory && dir.canWrite()
    }
}

data class ExtractionDestination(
    val outputDir: File,
    val isSubfolderCreated: Boolean
)

/**
 * Tracks newly created files and directories during an extraction run so that failures,
 * cancellations, or retries never recursively delete a shared parent directory, pre-existing
 * files, or protected source archive parts.
 */
class TrackedExtractionSession(
    val destinationDir: File,
    val isSharedParent: Boolean,
    private val protectedSourcePaths: Set<String> = emptySet()
) {
    private val createdFiles = LinkedHashSet<File>()
    private val createdDirs = LinkedHashSet<File>()
    private val destinationCanonical: String = canonicalOrAbsolutePath(destinationDir)

    @Synchronized
    fun ensureParentDirs(dir: File?): Boolean {
        if (dir == null) return true
        val dirCanonical = canonicalOrAbsolutePath(dir)
        if (dirCanonical == destinationCanonical) {
            return destinationDir.exists() || destinationDir.mkdirs()
        }
        if (dir.exists()) return dir.isDirectory

        val missingAncestors = ArrayList<File>()
        var cursor: File? = dir
        while (cursor != null && canonicalOrAbsolutePath(cursor) != destinationCanonical && !cursor.exists()) {
            missingAncestors.add(cursor)
            cursor = cursor.parentFile
        }
        if (!dir.mkdirs() && !dir.isDirectory) return false
        for (i in missingAncestors.indices.reversed()) {
            createdDirs.add(missingAncestors[i])
        }
        return true
    }

    @Synchronized
    fun recordCreatedDir(dir: File) {
        if (canonicalOrAbsolutePath(dir) != destinationCanonical) {
            createdDirs.add(dir)
        }
    }

    @Synchronized
    fun recordCreatedFile(file: File) {
        if (!protectedSourcePaths.contains(canonicalOrAbsolutePath(file))) {
            createdFiles.add(file)
        }
    }

    @Synchronized
    fun discardOnFailure() {
        if (!isSharedParent) {
            val containsProtected = protectedSourcePaths.any { path ->
                path == destinationCanonical || path.startsWith(destinationCanonical + File.separator)
            }
            if (!containsProtected) {
                ExtractionSupport.discard(destinationDir)
                return
            }
        }
        for (file in createdFiles) {
            val path = canonicalOrAbsolutePath(file)
            if (!protectedSourcePaths.contains(path) && file.isFile) {
                file.delete()
            }
        }
        val dirsBottomUp = createdDirs.toList().reversed()
        for (dir in dirsBottomUp) {
            val path = canonicalOrAbsolutePath(dir)
            if (path != destinationCanonical && dir.isDirectory && dir.listFiles()?.isEmpty() == true) {
                dir.delete()
            }
        }
        createdFiles.clear()
        createdDirs.clear()
    }

    private fun canonicalOrAbsolutePath(file: File): String = try {
        file.canonicalPath
    } catch (_: Exception) {
        file.absolutePath
    }
}

