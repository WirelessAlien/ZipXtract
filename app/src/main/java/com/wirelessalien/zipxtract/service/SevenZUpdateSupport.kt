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

    /**
     * Extracts the first encrypted file to nowhere and returns true when 7-Zip reports OK, which
     * means [password] is correct. Updating with a wrong password would corrupt the archive.
     */
    fun verifyPassword(inArchive: IInArchive, password: String?): Boolean {
        val index = (0 until inArchive.numberOfItems).firstOrNull {
            inArchive.getProperty(it, PropID.ENCRYPTED) == true && inArchive.getProperty(it, PropID.IS_FOLDER) != true
        } ?: return true
        var result: ExtractOperationResult? = null
        val callback = object : IArchiveExtractCallback, ICryptoGetTextPassword {
            override fun getStream(i: Int, mode: ExtractAskMode?): ISequentialOutStream? =
                if (mode == ExtractAskMode.EXTRACT) ISequentialOutStream { data -> data.size } else null
            override fun prepareOperation(mode: ExtractAskMode?) {}
            override fun setOperationResult(r: ExtractOperationResult?) { result = r }
            override fun setTotal(total: Long) {}
            override fun setCompleted(complete: Long) {}
            override fun cryptoGetTextPassword(): String? = password
        }
        return try {
            inArchive.extract(intArrayOf(index), false, callback)
            result == ExtractOperationResult.OK
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Replaces [original] with [updated] without ever leaving [original] truncated. The content is first
     * copied to a temporary file next to the original, then moved over it in one step. On any failure the
     * original is left as it was and the temporary file is removed.
     */
    @Throws(IOException::class)
    fun replaceSafely(updated: File, original: File) {
        val dir = original.absoluteFile.parentFile
        val sibling = File(dir, original.name + ".updating.tmp")
        val backup = File(dir, original.name + ".backup.tmp")
        try {
            updated.inputStream().use { input -> sibling.outputStream().use { output -> input.copyTo(output) } }
            if (sibling.length() != updated.length()) throw IOException("Copy of the updated archive is incomplete")
            // rename replaces the target in one step on Android (POSIX); some systems refuse, so fall back to a backup swap.
            if (sibling.renameTo(original)) return
            backup.delete()
            if (!original.renameTo(backup)) throw IOException("Could not move the original archive aside")
            if (!sibling.renameTo(original)) {
                if (!backup.renameTo(original)) throw IOException("Could not restore the original archive from ${backup.name}")
                throw IOException("Could not replace the archive")
            }
            backup.delete()
        } finally {
            sibling.delete()
        }
    }
}
