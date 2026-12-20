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

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.wirelessalien.zipxtract.model.DirectoryInfo
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

object FileUtils {

    @SuppressLint("NewApi")
    fun isSymbolicLink(file: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
            return try {
                Files.isSymbolicLink(file.toPath())
            } catch (_: Throwable) {
                false
            }
        }
        return try {
            val stat = Os.lstat(file.absolutePath)
            OsConstants.S_ISLNK(stat.st_mode)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Deletes [file] recursively without descending into symbolic links.
     * Symbolic links are unlinked directly via [File.delete].
     */
    fun deleteRecursivelySafe(file: File): Boolean {
        if (isSymbolicLink(file)) {
            return file.delete()
        }
        if (file.isDirectory) {
            var allDeleted = true
            file.listFiles()?.forEach { child ->
                if (!deleteRecursivelySafe(child)) {
                    allDeleted = false
                }
            }
            return file.delete() && allDeleted
        }
        return if (file.exists()) file.delete() else true
    }

    /**
     * Returns true if [file]'s canonical path is equal to or inside [context.dataDir]
     * (falling back to [context.filesDir.parentFile] if needed).
     */
    fun isInsideDataDir(context: Context, file: File): Boolean {
        val dataDirFile = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.dataDir
        } else {
            context.filesDir.parentFile ?: context.filesDir
        }
        val canonicalFile = try {
            file.canonicalPath
        } catch (_: Exception) {
            return true // fail closed
        }
        val canonicalDataDir = try {
            dataDirFile.canonicalPath
        } catch (_: Exception) {
            return true // fail closed
        }
        return canonicalFile == canonicalDataDir ||
            canonicalFile.startsWith(canonicalDataDir + File.separator)
    }

    fun isInternalPath(context: Context, path: String): Boolean {
        val canonicalPath = try {
            File(path).canonicalPath
        } catch (_: Exception) {
            File(path).absolutePath
        }
        val filesDir = try {
            context.filesDir.canonicalPath
        } catch (_: Exception) {
            context.filesDir.absolutePath
        }
        val cacheDir = try {
            context.cacheDir.canonicalPath
        } catch (_: Exception) {
            context.cacheDir.absolutePath
        }
        return canonicalPath == filesDir ||
            canonicalPath.startsWith(filesDir + File.separator) ||
            canonicalPath == cacheDir ||
            canonicalPath.startsWith(cacheDir + File.separator)
    }

    fun deleteInternalFileIfNeeded(context: Context, file: File) {
        if (isInternalPath(context, file.absolutePath) && file.exists()) {
            val parent = file.parentFile
            file.delete()
            // Clean up empty per-URI staging directory created under cacheDir/open_with_staging/<uuid>/
            try {
                val stagingRoot = File(context.cacheDir, "open_with_staging")
                if (parent != null && parent.parentFile?.canonicalPath == stagingRoot.canonicalPath) {
                    if (parent.list().isNullOrEmpty()) {
                        parent.delete()
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Returns true if [destination] is the same as [source] or inside [source] (for directories),
     * which would cause infinite recursion or data loss during copy/move.
     */
    fun isSelfOrSubdirectory(source: File, destination: File): Boolean {
        return try {
            val srcCanonical = source.canonicalPath
            val dstCanonical = destination.canonicalPath
            dstCanonical == srcCanonical || dstCanonical.startsWith(srcCanonical + File.separator)
        } catch (_: Exception) {
            val srcAbs = source.absolutePath
            val dstAbs = destination.absolutePath
            dstAbs == srcAbs || dstAbs.startsWith(srcAbs + File.separator)
        }
    }

    fun setLastModifiedTime(directories: List<DirectoryInfo>) {
        val sortedDirectories = directories.sortedByDescending { it.path.length }

        for (directory in sortedDirectories) {
            try {
                val file = File(directory.path)
                if (file.exists() && file.isDirectory) {
                    file.setLastModified(directory.lastModified)
                }
            } catch (e: Exception) {
                Log.e("FileUtils", "Failed to set last modified time for ${directory.path}", e)
            }
        }
    }

    /**
     * Moves a file or directory to a destination.
     * Tries to use renameTo first (fast move), and falls back to copy-delete (slow move).
     * Never deletes an existing destination before verifying the source is valid.
     */
    fun smartMove(
        source: File,
        destination: File,
        overwrite: Boolean = false,
        progressCallback: (Int) -> Unit,
        scanCallback: ((File, File) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (isCancelled()) return false
        if (!source.exists() || isSymbolicLink(source)) {
            return false
        }
        if (isSelfOrSubdirectory(source, destination)) {
            return false
        }
        val destExists = destination.exists() || isSymbolicLink(destination)
        if (destExists && !overwrite) {
            return false
        }

        // For regular files, try renameTo first (atomic replace on POSIX when same filesystem).
        if (!source.isDirectory) {
            val destIsDir = !isSymbolicLink(destination) && destination.isDirectory
            if (!destIsDir && source.renameTo(destination)) {
                progressCallback(1)
                scanCallback?.invoke(source, destination)
                return true
            }
            return moveRecursively(source, destination, overwrite, progressCallback, scanCallback, isCancelled)
        }

        // For directories, only attempt fast rename when destination does not already exist
        // so we never delete an existing directory before verifying the move can succeed.
        if (!destExists && source.renameTo(destination)) {
            walkDirectoryAfterMove(source, destination, destination, progressCallback, scanCallback)
            return true
        }

        // Fallback to copy + verify + delete
        return moveRecursively(source, destination, overwrite, progressCallback, scanCallback, isCancelled)
    }

    /**
     * Copies a file or directory recursively using a larger buffer.
     * Validates source before touching destination and writes files atomically via a temp sibling.
     */
    fun copyRecursively(
        source: File,
        destination: File,
        overwrite: Boolean = false,
        progressCallback: (Int) -> Unit,
        scanCallback: ((File) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (isCancelled()) return false
        if (!source.exists() || isSymbolicLink(source)) {
            return false
        }
        if (isSelfOrSubdirectory(source, destination)) {
            return false
        }
        if (source.isDirectory) {
            if (!source.canRead()) {
                return false
            }
            val children = source.listFiles() ?: return false
            if ((destination.exists() || isSymbolicLink(destination)) && (!destination.isDirectory || isSymbolicLink(destination))) {
                if (!overwrite) return false
                deleteRecursivelySafe(destination)
            }
            if (!destination.exists() && !destination.mkdirs()) {
                return false
            }
            var success = true
            children.forEach { child ->
                if (isCancelled()) return false
                val destChild = File(destination, child.name)
                if (!copyRecursively(child, destChild, overwrite, progressCallback, scanCallback, isCancelled)) {
                    success = false
                }
            }
            return success
        } else {
            return try {
                if (!copyFileSafely(source, destination, overwrite, isCancelled)) {
                    return false
                }
                scanCallback?.invoke(destination)
                progressCallback(1)
                true
            } catch (e: Exception) {
                Log.e("FileUtils", "Copy failed", e)
                false
            }
        }
    }

    private fun copyFileSafely(
        source: File,
        destination: File,
        overwrite: Boolean,
        isCancelled: () -> Boolean
    ): Boolean {
        if (isCancelled() || !source.exists() || !source.isFile || isSymbolicLink(source) || !source.canRead()) {
            return false
        }
        val destExists = destination.exists() || isSymbolicLink(destination)
        if (destExists && !overwrite) {
            return false
        }
        val parent = destination.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) {
            return false
        }
        val tempFile = File(parent, ".zipxtract_tmp_${java.util.UUID.randomUUID().toString().replace("-", "").take(16)}")
        try {
            val copiedBytes = fastCopy(source, tempFile, isCancelled)
            if (isCancelled() || copiedBytes != source.length()) {
                tempFile.delete()
                return false
            }
            if (!isSymbolicLink(destination) && destination.isDirectory) {
                if (!overwrite) {
                    tempFile.delete()
                    return false
                }
                deleteRecursivelySafe(destination)
            }
            if (overwrite) {
                if (!tempFile.renameTo(destination)) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        java.nio.file.Files.move(
                            tempFile.toPath(),
                            destination.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING
                        )
                    } else {
                        if (destination.exists() || isSymbolicLink(destination)) {
                            destination.delete()
                        }
                        if (!tempFile.renameTo(destination)) {
                            tempFile.delete()
                            return false
                        }
                    }
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try {
                        java.nio.file.Files.move(tempFile.toPath(), destination.toPath())
                    } catch (_: java.nio.file.FileAlreadyExistsException) {
                        tempFile.delete()
                        return false
                    }
                } else {
                    if (destination.exists() || isSymbolicLink(destination) || !tempFile.renameTo(destination)) {
                        tempFile.delete()
                        return false
                    }
                }
            }
            return true
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    private fun walkDirectoryAfterMove(
        originalSource: File,
        destRoot: File,
        currentFile: File,
        progressCallback: (Int) -> Unit,
        scanCallback: ((File, File) -> Unit)?
    ) {
        if (isSymbolicLink(currentFile)) {
            return
        }
        if (currentFile.isDirectory) {
            currentFile.listFiles()?.forEach { child ->
                walkDirectoryAfterMove(originalSource, destRoot, child, progressCallback, scanCallback)
            }
        } else {
            progressCallback(1)
            if (scanCallback != null) {
                val relativePath = currentFile.toRelativeString(destRoot)
                val sourceFile = File(originalSource, relativePath)
                scanCallback(sourceFile, currentFile)
            }
        }
    }

    private fun moveRecursively(
        source: File,
        destination: File,
        overwrite: Boolean,
        progressCallback: (Int) -> Unit,
        scanCallback: ((File, File) -> Unit)?,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        if (isCancelled()) return false
        if (!source.exists() || isSymbolicLink(source)) {
            return false
        }
        if (isSelfOrSubdirectory(source, destination)) {
            return false
        }
        if (source.isDirectory) {
            if (!source.canRead()) {
                return false
            }
            val children = source.listFiles() ?: return false
            if ((destination.exists() || isSymbolicLink(destination)) && (!destination.isDirectory || isSymbolicLink(destination))) {
                if (!overwrite) return false
                deleteRecursivelySafe(destination)
            }
            if (!destination.exists() && !destination.mkdirs()) {
                return false
            }
            var success = true
            children.forEach { child ->
                if (isCancelled()) return false
                val destChild = File(destination, child.name)
                if (!moveRecursively(child, destChild, overwrite, progressCallback, scanCallback, isCancelled)) {
                    success = false
                }
            }
            if (success && !isCancelled()) {
                source.delete()
            }
            return success
        } else {
            return try {
                if (!copyFileSafely(source, destination, overwrite, isCancelled)) {
                    return false
                }
                if (destination.length() != source.length()) {
                    return false
                }
                if (!source.delete()) {
                    Log.w("FileUtils", "Copied destination successfully but failed to delete source: ${source.absolutePath}")
                    return false
                }
                scanCallback?.invoke(source, destination)
                progressCallback(1)
                true
            } catch (e: Exception) {
                Log.e("FileUtils", "Move failed", e)
                false
            }
        }
    }

    fun fastCopy(source: File, destination: File, isCancelled: () -> Boolean = { false }): Long {
        source.inputStream().use { input ->
            destination.outputStream().use { output ->
                return copyStream(input, output, isCancelled)
            }
        }
    }

    fun copyStream(input: InputStream, output: OutputStream, isCancelled: () -> Boolean = { false }): Long {
        val buffer = ByteArray(64 * 1024)
        var totalBytes = 0L
        while (true) {
            if (isCancelled()) {
                throw java.io.InterruptedIOException("Copy cancelled")
            }
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            totalBytes += read
        }
        return totalBytes
    }

    fun countTotalFiles(file: File): Int {
        if (isSymbolicLink(file)) return 0
        if (file.isDirectory) {
            var count = 0
            file.listFiles()?.forEach { count += countTotalFiles(it) }
            return count
        }
        return 1
    }

    fun getAllFiles(files: List<File>): List<File> {
        val allFiles = ArrayList<File>()
        fun collectSafe(current: File) {
            if (isSymbolicLink(current)) {
                return
            }
            if (current.isDirectory) {
                allFiles.add(current)
                current.listFiles()?.forEach { collectSafe(it) }
            } else if (current.exists()) {
                allFiles.add(current)
            }
        }
        files.forEach { file ->
            collectSafe(file)
        }
        return allFiles.distinct()
    }

    /**
     * Computes the longest common parent directory path across [files], or "" if none exists.
     */
    fun computeCommonParentDirectory(files: List<File>): String {
        if (files.isEmpty()) return ""
        val parentPaths = files.mapNotNull { file ->
            val parent = file.parentFile
            try {
                parent?.canonicalPath
            } catch (_: Exception) {
                parent?.absolutePath
            }
        }
        if (parentPaths.isEmpty()) return ""
        var commonSegments = parentPaths.first().split(File.separatorChar).filter { it.isNotEmpty() }
        for (i in 1 until parentPaths.size) {
            val segments = parentPaths[i].split(File.separatorChar).filter { it.isNotEmpty() }
            val minLen = minOf(commonSegments.size, segments.size)
            var matchLen = 0
            while (matchLen < minLen && commonSegments[matchLen] == segments[matchLen]) {
                matchLen++
            }
            commonSegments = commonSegments.take(matchLen)
            if (commonSegments.isEmpty()) return ""
        }
        return if (commonSegments.isEmpty()) "" else File.separator + commonSegments.joinToString(File.separator)
    }

    /**
     * Converts [file] into a relative archive entry path stripped against [baseDirectory]
     * on a directory separator boundary, falling back to the filename if outside [baseDirectory].
     */
    fun toSafeRelativeArchivePath(file: File, baseDirectory: String): String {
        if (baseDirectory.isEmpty()) return file.name
        val candidate = try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
        val prefix = if (baseDirectory.endsWith(File.separator)) baseDirectory else baseDirectory + File.separator
        val rel = if (candidate.startsWith(prefix)) {
            candidate.substring(prefix.length)
        } else {
            file.name
        }
        return rel.replace('\\', '/').trimStart('/').ifEmpty { file.name }
    }

    fun scanFiles(context: Context, paths: Collection<String>) {
        paths.chunked(500).forEach { chunk ->
            MediaScannerConnection.scanFile(context, chunk.toTypedArray(), null, null)
        }
    }

    fun fallbackArchiveEntryName(archiveName: String): String {
        val lower = archiveName.lowercase(java.util.Locale.ROOT)
        for (shorthand in arrayOf(".tgz", ".tpz", ".tbz", ".tbz2", ".txz", ".tlz", ".taz")) {
            if (lower.endsWith(shorthand)) {
                return archiveName.substring(0, archiveName.length - shorthand.length) + ".tar"
            }
        }
        val dot = archiveName.lastIndexOf('.')
        return if (dot > 0) archiveName.substring(0, dot) else "$archiveName~"
    }

    fun sanitizeRelativePath(rawPath: String): String {
        val parts = rawPath.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        for (part in parts) {
            if (part == "..") {
                throw SecurityException("Path traversal ('..') detected: $rawPath")
            }
        }
        return parts.joinToString(File.separator)
    }

    /**
     * Resolves a safe [File] inside [targetDir] for an untrusted [rawName] (such as a content
     * provider's `DISPLAY_NAME`), stripping any directory components and verifying the canonical
     * path remains strictly within [targetDir]. Falls back to a generated name if [rawName] is
     * null, blank, or resolves to `.` or `..`.
     */
    fun resolveSafeFileInDir(targetDir: File, rawName: String?): File {
        val baseName = rawName
            ?.replace('\u0000', '_')
            ?.replace('\\', '/')
            ?.let { File(it).name }
            ?.trim()

        val safeName = if (baseName.isNullOrEmpty() || baseName == "." || baseName == "..") {
            "shared_file_${java.util.UUID.randomUUID()}"
        } else {
            baseName
        }

        val targetCanonicalPath = targetDir.canonicalPath
        val prefix = if (targetCanonicalPath.endsWith(File.separator)) {
            targetCanonicalPath
        } else {
            targetCanonicalPath + File.separator
        }
        var candidate = File(targetDir, safeName)
        if (!candidate.canonicalPath.startsWith(prefix)) {
            candidate = File(targetDir, "shared_file_${java.util.UUID.randomUUID()}")
            if (!candidate.canonicalPath.startsWith(prefix)) {
                throw SecurityException("Resolved path escapes target directory: ${candidate.canonicalPath}")
            }
        }
        return candidate
    }

    fun sanitizeArchiveName(rawName: String?, fallback: String = "archive"): String {
        val cleaned = rawName
            ?.replace('\u0000', '_')
            ?.replace('\\', '/')
            ?.let { File(it).name }
            ?.trim()
        return if (cleaned.isNullOrEmpty() || cleaned == "." || cleaned == "..") {
            fallback
        } else {
            cleaned
        }
    }

    fun getUniqueDestinationFile(
        destinationDir: File,
        originalName: String,
        reservedNames: Set<String> = emptySet(),
        isDirectory: Boolean? = null
    ): File {
        var candidate = File(destinationDir, originalName)
        if (!candidate.exists() && !reservedNames.contains(candidate.name)) return candidate
        val dotIndex = originalName.lastIndexOf('.')
        val isDir = isDirectory ?: candidate.isDirectory
        val (nameWithoutExt, ext) = if (!isDir && dotIndex > 0) {
            originalName.substring(0, dotIndex) to originalName.substring(dotIndex)
        } else {
            originalName to ""
        }
        var counter = 1
        while (candidate.exists() || reservedNames.contains(candidate.name)) {
            candidate = File(destinationDir, "$nameWithoutExt ($counter)$ext")
            counter++
        }
        return candidate
    }
}
