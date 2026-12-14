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

        val fileName = file.name.lowercase()
        return fileName.matches(Regex(".*\\.z\\d{2}"))
    }

    fun isSequentialMultipartZip(file: File): Boolean {
        val fileName = file.name.lowercase()
        return fileName.matches(Regex(".*\\.zip\\.\\d{3}"))
    }

    fun isMultipart7z(file: File): Boolean {
        val fileName = file.name.lowercase()
        return fileName.matches(Regex(".*\\.7z\\.\\d{3}"))
    }

    fun isMultipartRar(file: File): Boolean {
        val fileName = file.name.lowercase()
        val rarPartRegex = Regex("^(.*)\\.part\\d+\\.rar$")
        val rPartRegex = Regex("^(.*)\\.r\\d{2}$")
        val numPartRegex = Regex("^(.*)\\.\\d{3}$")

        if (fileName.matches(rarPartRegex) || fileName.matches(rPartRegex)) {
            return true
        }


        if (fileName.matches(numPartRegex)) {
            // Check if it is NOT zip or 7z pattern
            if (isMultipartZip(file)) return false
            if (isSequentialMultipartZip(file)) return false
            if (isMultipart7z(file)) return false

            return true
        }

        return false
    }

    //not used
    fun isMultipartArchive(file: File): Boolean {
        return isMultipartZip(file) || isSequentialMultipartZip(file) || isMultipart7z(file) || isMultipartRar(file)
    }

    /**
     * Resolves the first volume of a multipart ZIP archive (`.zip.001` or `.zip`),
     * matching existing siblings case-insensitively to preserve on-disk filename casing.
     */
    fun resolveFirstZipVolume(file: File): File {
        val fileName = file.name
        val zipNumMatch = Regex("^(.*?)(\\.zip\\.)\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)
        if (zipNumMatch != null) {
            val baseName = zipNumMatch.groupValues[1]
            val extPart = zipNumMatch.groupValues[2]
            return findExistingSiblingCaseInsensitive(file.parentFile, "$baseName.zip.001")
                ?: File(file.parentFile, "$baseName${extPart}001")
        }

        val zPartMatch = Regex("^(.*)\\.(z)\\d{2}$", RegexOption.IGNORE_CASE).find(fileName)
        if (zPartMatch != null) {
            val baseName = zPartMatch.groupValues[1]
            val zChar = zPartMatch.groupValues[2]
            val fallbackExt = if (zChar == "Z") ".ZIP" else ".zip"
            return findExistingSiblingCaseInsensitive(file.parentFile, "$baseName.zip")
                ?: File(file.parentFile, "$baseName$fallbackExt")
        }

        return file
    }

    /**
     * Resolves the first volume of a multipart 7z archive (`.7z.001`),
     * matching existing siblings case-insensitively to preserve on-disk filename casing.
     */
    fun resolveFirst7zVolume(file: File): File {
        val fileName = file.name
        val match = Regex("^(.*?)(\\.7z\\.)\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)
        if (match != null) {
            val baseName = match.groupValues[1]
            val extPart = match.groupValues[2]
            return findExistingSiblingCaseInsensitive(file.parentFile, "$baseName.7z.001")
                ?: File(file.parentFile, "$baseName${extPart}001")
        }
        return file
    }

    /**
     * Resolves the first volume of a multipart RAR archive (`.part001.rar`/`.part01.rar`/`.part1.rar`,
     * `.rar`/`.r00`, or `.001`), matching existing siblings case-insensitively to preserve on-disk casing.
     */
    fun resolveFirstRarVolume(file: File): File {
        val fileName = file.name
        val rarPartMatch = Regex("^(.*)\\.part\\d+\\.rar$", RegexOption.IGNORE_CASE).find(fileName)
        if (rarPartMatch != null) {
            val baseName = rarPartMatch.groupValues[1]
            return findExistingSiblingCaseInsensitive(
                file.parentFile,
                "$baseName.part001.rar",
                "$baseName.part01.rar",
                "$baseName.part1.rar"
            ) ?: File(file.parentFile, "$baseName.part1.rar")
        }

        val rPartMatch = Regex("^(.*)\\.r\\d{2}$", RegexOption.IGNORE_CASE).find(fileName)
        if (rPartMatch != null) {
            val baseName = rPartMatch.groupValues[1]
            return findExistingSiblingCaseInsensitive(
                file.parentFile,
                "$baseName.rar",
                "$baseName.r00"
            ) ?: File(file.parentFile, "$baseName.r00")
        }

        val numPartMatch = Regex("^(.*)\\.\\d{3}$", RegexOption.IGNORE_CASE).find(fileName)
        if (numPartMatch != null) {
            val baseName = numPartMatch.groupValues[1]
            return findExistingSiblingCaseInsensitive(file.parentFile, "$baseName.001")
                ?: File(file.parentFile, "$baseName.001")
        }

        return file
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
