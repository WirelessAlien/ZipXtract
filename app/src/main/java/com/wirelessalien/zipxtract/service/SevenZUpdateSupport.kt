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

import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import java.io.File
import java.io.IOException

/** Thrown when an encrypted archive update is attempted without a password. */
class MissingPasswordException : IOException("Password required to update this archive")

/**
 * Thrown when replacing the original archive fails and restoring it back to the original path also
 * fails, leaving the untouched original safely stored at [backupFile].
 */
class ArchiveBackupPreservedException(val backupFile: File, message: String) : IOException(message)

/** Helpers for Update7zService that do not depend on Android, so they can be unit tested. */
object SevenZUpdateSupport {
    /**
     * The password the update may use. A remembered password must not encrypt the new items of a plain archive,
     * so it is used only when the source had encrypted data or encrypted headers.
     */
    fun effectivePassword(password: String?, hasEncryptedItems: Boolean, headerEncrypted: Boolean): String? =
        if (hasEncryptedItems || headerEncrypted) password else null

    /** True when at least one item of [inArchive] has encrypted data. */
    fun hasEncryptedItems(inArchive: IInArchive): Boolean =
        (0 until inArchive.numberOfItems).any { inArchive.getProperty(it, PropID.ENCRYPTED) == true }

    /** True when at least one non-folder item of [inArchive] has encrypted data and non-zero size. */
    fun hasNonZeroEncryptedItem(inArchive: IInArchive): Boolean =
        (0 until inArchive.numberOfItems).any {
            inArchive.getProperty(it, PropID.ENCRYPTED) == true &&
                inArchive.getProperty(it, PropID.IS_FOLDER) != true &&
                ((inArchive.getProperty(it, PropID.SIZE) as? Number)?.toLong() ?: 0L) > 0L
        }

    /**
     * Tests the cheapest non-zero encrypted file (smallest standalone file or earliest file in the
     * smallest solid block) and returns true when 7-Zip reports OK, which means [password] is
     * correct. Fails closed (returns false) when encrypted items exist without any non-zero
     * encrypted file to decrypt. Updating with a wrong password would corrupt the archive.
     */
    fun verifyPassword(inArchive: IInArchive, password: String?): Boolean {
        if (!hasEncryptedItems(inArchive)) return true
        val encryptedFiles = (0 until inArchive.numberOfItems).filter {
            inArchive.getProperty(it, PropID.ENCRYPTED) == true && inArchive.getProperty(it, PropID.IS_FOLDER) != true
        }
        val index = pickVerificationIndex(inArchive, encryptedFiles) ?: return false
        var targetResult: ExtractOperationResult? = null
        var anyFailure = false
        var currentItem = -1
        val callback = object : IArchiveExtractCallback, ICryptoGetTextPassword {
            override fun getStream(i: Int, mode: ExtractAskMode?): ISequentialOutStream? {
                currentItem = i
                return if (i == index && (mode == ExtractAskMode.EXTRACT || mode == ExtractAskMode.TEST)) {
                    ISequentialOutStream { data -> data.size }
                } else {
                    null
                }
            }
            override fun prepareOperation(mode: ExtractAskMode?) {}
            override fun setOperationResult(r: ExtractOperationResult?) {
                if (r != ExtractOperationResult.OK) anyFailure = true
                if (currentItem == index) targetResult = r
            }
            override fun setTotal(total: Long) {}
            override fun setCompleted(complete: Long) {}
            override fun cryptoGetTextPassword(): String? = password
        }
        return try {
            inArchive.extract(intArrayOf(index), true, callback)
            !anyFailure && targetResult == ExtractOperationResult.OK
        } catch (e: Exception) {
            false
        }
    }

    internal fun pickVerificationIndex(inArchive: IInArchive, encryptedFiles: List<Int>): Int? {
        val nonZeroSet = encryptedFiles.filter {
            ((inArchive.getProperty(it, PropID.SIZE) as? Number)?.toLong() ?: 0L) > 0L
        }.toHashSet()
        if (nonZeroSet.isEmpty()) return null

        val blockUnpackedCost = HashMap<Any, Long>()
        var bestIndex = encryptedFiles.first { it in nonZeroSet }
        var bestCost = Long.MAX_VALUE
        for (i in 0 until inArchive.numberOfItems) {
            if (inArchive.getProperty(i, PropID.IS_FOLDER) == true) continue
            val size = ((inArchive.getProperty(i, PropID.SIZE) as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
            val block = inArchive.getProperty(i, PropID.BLOCK)
            val cost = if (block != null) {
                val updated = (blockUnpackedCost[block] ?: 0L) + size
                blockUnpackedCost[block] = updated
                updated
            } else {
                size
            }
            if (i in nonZeroSet && cost < bestCost) {
                bestCost = cost
                bestIndex = i
            }
        }
        return bestIndex
    }

    /**
     * Collects all files and directories (including empty directories) from [itemsToAdd] as
     * pairs of `(diskFile, archivePath)`.
     */
    fun collectFilesToAdd(itemsToAdd: List<Pair<String, String?>>): List<Pair<File, String>> {
        val fileList = mutableListOf<Pair<File, String>>()
        for ((path, name) in itemsToAdd) {
            if (name == null) continue
            val baseName = name.replace("\\", "/").trim('/')
            if (baseName.isEmpty()) continue
            val file = File(path)
            if (!file.exists() || com.wirelessalien.zipxtract.helper.FileUtils.isSymbolicLink(file)) continue
            if (file.isDirectory) {
                val rootPathLen = file.absolutePath.length
                val stack = ArrayDeque<File>()
                stack.addLast(file)
                while (stack.isNotEmpty()) {
                    val entry = stack.removeLast()
                    if (com.wirelessalien.zipxtract.helper.FileUtils.isSymbolicLink(entry)) continue
                    val relativePath = entry.absolutePath.substring(rootPathLen)
                        .removePrefix(File.separator)
                        .replace("\\", "/")
                    val archivePath = if (relativePath.isEmpty()) baseName else "$baseName/$relativePath"
                    fileList.add(Pair(entry, archivePath))
                    if (entry.isDirectory) {
                        val children = entry.listFiles() ?: continue
                        for (i in children.indices.reversed()) {
                            stack.addLast(children[i])
                        }
                    }
                }
            } else {
                fileList.add(Pair(file, baseName))
            }
        }
        return fileList
    }

    /**
     * Replaces [original] with [updated] without ever leaving [original] truncated. The content is first
     * copied to a temporary file next to the original, then moved over it in one step. On any failure the
     * original is preserved or restored (by rename or copy-back); if restoration also fails, the intact
     * backup file is retained on disk and reported via [ArchiveBackupPreservedException].
     */
    @Throws(IOException::class)
    fun replaceSafely(updated: File, original: File) {
        replaceSafely(updated, original) { src, dst -> src.renameTo(dst) }
    }

    @Throws(IOException::class)
    internal fun replaceSafely(updated: File, original: File, rename: (File, File) -> Boolean) {
        val dir = original.absoluteFile.parentFile
            ?: throw IOException("Original archive has no parent directory")
        val tempPrefix = if (original.name.length >= 2) "${original.name}." else "tmp_${original.name}."
        val sibling = File.createTempFile(tempPrefix, ".updating.tmp", dir)
        val backup = uniqueSiblingPath(dir, original.name, ".backup.tmp")
        try {
            copyAndVerifyLength(updated, sibling, "Copy of the updated archive is incomplete")
            // rename replaces the target in one step on Android (POSIX); some systems refuse, so fall back to a backup swap.
            if (rename(sibling, original)) return
            if (!rename(original, backup)) throw IOException("Could not move the original archive aside")
            if (rename(sibling, original)) {
                backup.delete()
                return
            }
            if (restoreFromBackup(backup, original, rename)) {
                throw IOException("Could not replace the archive")
            }
            throw ArchiveBackupPreservedException(
                backup,
                "Could not restore the original archive; backup preserved at ${backup.absolutePath}"
            )
        } finally {
            sibling.delete()
        }
    }

    private fun uniqueSiblingPath(dir: File, baseName: String, suffix: String): File {
        var candidate = File(dir, "$baseName$suffix")
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$baseName.$counter$suffix")
            counter++
        }
        return candidate
    }

    private fun copyAndVerifyLength(source: File, target: File, incompleteMessage: String) {
        source.inputStream().use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
                output.flush()
            }
        }
        if (target.length() != source.length()) throw IOException(incompleteMessage)
    }

    private fun restoreFromBackup(backup: File, original: File, rename: (File, File) -> Boolean): Boolean {
        if (rename(backup, original)) return true
        if (original.exists()) return false
        var copySucceeded = false
        return try {
            copyAndVerifyLength(backup, original, "Copy-back restore is incomplete")
            copySucceeded = true
            backup.delete()
            true
        } catch (e: IOException) {
            if (!copySucceeded && original.exists()) {
                original.delete()
            }
            false
        }
    }
}
