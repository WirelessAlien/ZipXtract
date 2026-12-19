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
import java.io.File

object MultipartArchiveHelper {

    fun isMultipartZip(file: File): Boolean {
        // Explicit .zip check for master split file using Zip4j
        if (file.extension.equals("zip", ignoreCase = true)) {
            return try {
                ZipFile(file).use { zipFile ->
                    zipFile.isSplitArchive
                }
            } catch (_: Exception) {
                false
            }
        }

        val fileName = file.name.lowercase(java.util.Locale.ROOT)
        return isNonPkwareMultipartZip(file) ||
                fileName.matches(Regex(".*\\.z\\d{2}"))
    }

    fun isNonPkwareMultipartZip(file: File): Boolean {
        return file.name.lowercase(java.util.Locale.ROOT).matches(Regex(".*\\.zip\\.\\d{3}"))
    }

    fun isMultipart7z(file: File): Boolean {
        val fileName = file.name.lowercase(java.util.Locale.ROOT)
        return fileName.matches(Regex(".*\\.7z\\.\\d{3}"))
    }

    fun isMultipartRar(file: File): Boolean {
        val fileName = file.name.lowercase(java.util.Locale.ROOT)
        val rarPartRegex = Regex("^(.*)\\.part\\d+\\.rar$")
        val rPartRegex = Regex("^(.*)\\.r\\d{2}$")
        val numPartRegex = Regex("^(.*)\\.\\d{3}$")

        if (fileName.matches(rarPartRegex) || fileName.matches(rPartRegex)) {
            return true
        }


        if (fileName.matches(numPartRegex)) {
            // Check if it is NOT zip or 7z pattern
            if (isMultipartZip(file)) return false
            if (isMultipart7z(file)) return false

            return true
        }

        return false
    }

    //not used
    fun isMultipartArchive(file: File): Boolean {
        return isMultipartZip(file) || isMultipart7z(file) || isMultipartRar(file)
    }

    /**
     * Resolves the first volume of a multipart ZIP archive (`.zip.001` or `.zip`),
     * matching existing siblings case-insensitively to preserve on-disk filename casing.
     */
    fun resolveFirstZipVolume(file: File): File {
        val parentDir = file.absoluteFile.parentFile
        val fileName = file.name
        val zipNumMatch = Regex("^(.*?)(\\.zip\\.)\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)
        if (zipNumMatch != null) {
            val baseName = zipNumMatch.groupValues[1]
            val extPart = zipNumMatch.groupValues[2]
            return findExistingSiblingCaseInsensitive(parentDir, "$baseName.zip.001")
                ?: File(parentDir, "$baseName${extPart}001")
        }

        val zPartMatch = Regex("^(.*)\\.(z)\\d{2}$", RegexOption.IGNORE_CASE).find(fileName)
        if (zPartMatch != null) {
            val baseName = zPartMatch.groupValues[1]
            val zChar = zPartMatch.groupValues[2]
            val fallbackExt = if (zChar == "Z") ".ZIP" else ".zip"
            return findExistingSiblingCaseInsensitive(parentDir, "$baseName.zip")
                ?: File(parentDir, "$baseName$fallbackExt")
        }

        return file
    }

    /**
     * Resolves the first volume of a multipart 7z archive (`.7z.001`),
     * matching existing siblings case-insensitively to preserve on-disk filename casing.
     */
    fun resolveFirst7zVolume(file: File): File {
        val parentDir = file.absoluteFile.parentFile
        val fileName = file.name
        val match = Regex("^(.*?)(\\.7z\\.)\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)
        if (match != null) {
            val baseName = match.groupValues[1]
            val extPart = match.groupValues[2]
            return findExistingSiblingCaseInsensitive(parentDir, "$baseName.7z.001")
                ?: File(parentDir, "$baseName${extPart}001")
        }
        return file
    }

    /**
     * Resolves the first volume of a multipart RAR archive (`.part001.rar`/`.part01.rar`/`.part1.rar`,
     * `.rar`/`.r00`, or `.001`), matching existing siblings case-insensitively to preserve on-disk casing.
     */
    fun resolveFirstRarVolume(file: File): File {
        val parentDir = file.absoluteFile.parentFile
        val fileName = file.name
        val rarPartMatch = Regex("^(.*)\\.part\\d+\\.rar$", RegexOption.IGNORE_CASE).find(fileName)
        if (rarPartMatch != null) {
            val baseName = rarPartMatch.groupValues[1]
            return findExistingSiblingCaseInsensitive(
                parentDir,
                "$baseName.part001.rar",
                "$baseName.part01.rar",
                "$baseName.part1.rar"
            ) ?: File(parentDir, "$baseName.part1.rar")
        }

        val rPartMatch = Regex("^(.*)\\.r\\d{2}$", RegexOption.IGNORE_CASE).find(fileName)
        if (rPartMatch != null) {
            val baseName = rPartMatch.groupValues[1]
            return findExistingSiblingCaseInsensitive(
                parentDir,
                "$baseName.rar",
                "$baseName.r00"
            ) ?: File(parentDir, "$baseName.r00")
        }

        val numPartMatch = Regex("^(.*)\\.\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)
        if (numPartMatch != null) {
            val baseName = numPartMatch.groupValues[1]
            return findExistingSiblingCaseInsensitive(parentDir, "$baseName.001")
                ?: File(parentDir, "$baseName.001")
        }

        return file
    }

    /**
     * Collects all on-disk volume files belonging to the same multipart archive set as [file],
     * including [file] itself. Used to protect all source parts from being overwritten or deleted.
     */
    fun resolveAllVolumeFiles(file: File): Set<File> {
        val result = LinkedHashSet<File>()
        result.add(canonicalOrAbsoluteFile(file))
        val parentDir = file.absoluteFile.parentFile ?: return result
        if (!parentDir.isDirectory) return result
        val siblings = parentDir.listFiles() ?: return result

        val fileName = file.name
        val zipNumMatch = Regex("^(.*?)\\.zip\\.\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)
        val zPartMatch = Regex("^(.*)\\.z\\d{2}$", RegexOption.IGNORE_CASE).find(fileName)
        val rarPartMatch = Regex("^(.*)\\.part\\d+\\.rar$", RegexOption.IGNORE_CASE).find(fileName)
        val rPartMatch = Regex("^(.*)\\.r\\d{2}$", RegexOption.IGNORE_CASE).find(fileName)
        val sevenZMatch = Regex("^(.*?)\\.7z\\.\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)
        val numPartMatch = Regex("^(.*)\\.\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)

        when {
            zipNumMatch != null -> {
                val base = Regex.escape(zipNumMatch.groupValues[1])
                val pattern = Regex("^$base\\.zip\\.\\d{3}$", RegexOption.IGNORE_CASE)
                siblings.filter { pattern.matches(it.name) }.forEach { result.add(canonicalOrAbsoluteFile(it)) }
            }
            zPartMatch != null || file.extension.equals("zip", ignoreCase = true) -> {
                val base = if (zPartMatch != null) {
                    zPartMatch.groupValues[1]
                } else {
                    fileName.substringBeforeLast('.')
                }
                val escaped = Regex.escape(base)
                val pattern = Regex("^$escaped\\.(zip|z\\d{2})$", RegexOption.IGNORE_CASE)
                if (zPartMatch != null || isMultipartZip(file)) {
                    siblings.filter { pattern.matches(it.name) }.forEach { result.add(canonicalOrAbsoluteFile(it)) }
                }
            }
            sevenZMatch != null -> {
                val base = Regex.escape(sevenZMatch.groupValues[1])
                val pattern = Regex("^$base\\.7z\\.\\d{3}$", RegexOption.IGNORE_CASE)
                siblings.filter { pattern.matches(it.name) }.forEach { result.add(canonicalOrAbsoluteFile(it)) }
            }
            rarPartMatch != null -> {
                val base = Regex.escape(rarPartMatch.groupValues[1])
                val pattern = Regex("^$base\\.part\\d+\\.rar$", RegexOption.IGNORE_CASE)
                siblings.filter { pattern.matches(it.name) }.forEach { result.add(canonicalOrAbsoluteFile(it)) }
            }
            rPartMatch != null || file.extension.equals("rar", ignoreCase = true) -> {
                val base = if (rPartMatch != null) {
                    rPartMatch.groupValues[1]
                } else {
                    fileName.substringBeforeLast('.')
                }
                val escaped = Regex.escape(base)
                val pattern = Regex("^$escaped\\.(rar|r\\d{2})$", RegexOption.IGNORE_CASE)
                val hasRarParts = rPartMatch != null || siblings.any {
                    Regex("^$escaped\\.r\\d{2}$", RegexOption.IGNORE_CASE).matches(it.name)
                }
                if (hasRarParts) {
                    siblings.filter { pattern.matches(it.name) }.forEach { result.add(canonicalOrAbsoluteFile(it)) }
                }
            }
            numPartMatch != null -> {
                val base = Regex.escape(numPartMatch.groupValues[1])
                val pattern = Regex("^$base\\.\\d{3}$", RegexOption.IGNORE_CASE)
                siblings.filter { pattern.matches(it.name) }.forEach { result.add(canonicalOrAbsoluteFile(it)) }
            }
        }
        return result
    }

    /**
     * Returns canonical paths of all source archive files/volumes associated with [file].
     */
    fun resolveProtectedSourcePaths(file: File): Set<String> =
        resolveAllVolumeFiles(file).mapTo(LinkedHashSet()) { canonicalOrAbsolutePath(it) }

    fun isProtectedSourceFile(targetFile: File, protectedPaths: Set<String>): Boolean {
        if (protectedPaths.isEmpty()) return false
        return protectedPaths.contains(canonicalOrAbsolutePath(targetFile))
    }

    private fun canonicalOrAbsoluteFile(file: File): File = try {
        file.canonicalFile
    } catch (_: Exception) {
        file.absoluteFile
    }

    private fun canonicalOrAbsolutePath(file: File): String = try {
        file.canonicalPath
    } catch (_: Exception) {
        file.absolutePath
    }

    private fun findExistingSiblingCaseInsensitive(
        parentDir: File?,
        vararg candidateNames: String
    ): File? {
        if (parentDir == null || !parentDir.isDirectory) return null
        val files = parentDir.listFiles() ?: return null
        for (candidate in candidateNames) {
            files.firstOrNull { it.name == candidate }?.let { return it }
            files.firstOrNull { it.name.equals(candidate, ignoreCase = true) }?.let { return it }
        }
        return null
    }
}
