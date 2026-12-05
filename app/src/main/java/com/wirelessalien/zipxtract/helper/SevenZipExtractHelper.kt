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

import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZipException
import java.io.File

/**
 * Shared validation helpers for 7-Zip-JBinding [net.sf.sevenzipjbinding.IArchiveExtractCallback]
 * implementations across extraction services.
 */
object SevenZipExtractHelper {

    fun isArchiveLink(inArchive: IInArchive, index: Int): Boolean {
        return isLinkPropertySet(inArchive.getProperty(index, PropID.SYM_LINK)) ||
            isLinkPropertySet(inArchive.getProperty(index, PropID.HARD_LINK))
    }

    internal fun isLinkPropertySet(prop: Any?): Boolean {
        return (prop as? Boolean) == true || (prop as? String)?.isNotEmpty() == true
    }

    fun resolveTargetFile(
        rawPath: String?,
        isDir: Boolean,
        dstDir: File,
        dstDirCanonicalPath: String,
        archiveName: String
    ): File {
        val safePath = if (rawPath.isNullOrBlank()) {
            FileUtils.fallbackArchiveEntryName(archiveName)
        } else {
            FileUtils.sanitizeRelativePath(rawPath)
        }

        val targetFile = File(dstDir, safePath)
        val fileCanonical = targetFile.canonicalPath
        val safePrefix = if (dstDirCanonicalPath.endsWith(File.separator)) {
            dstDirCanonicalPath
        } else {
            dstDirCanonicalPath + File.separator
        }
        if (!fileCanonical.startsWith(safePrefix) && fileCanonical != dstDirCanonicalPath) {
            throw SevenZipException("Zip Slip detected: $rawPath")
        }
        if (!isDir && fileCanonical == dstDirCanonicalPath) {
            throw SevenZipException("Invalid archive entry path: $rawPath")
        }
        return targetFile
    }
}
