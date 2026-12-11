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

package com.wirelessalien.zipxtract

import com.wirelessalien.zipxtract.helper.UriPathResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UriPathResolverTest {

    @Test
    fun resolveExternalStorageDocPath_primaryVolume() {
        val resolved = UriPathResolver.resolveExternalStorageDocPath(
            "primary:Download/MyFolder/archive.zip",
            "/storage/emulated/0"
        )
        assertEquals("/storage/emulated/0/Download/MyFolder/archive.zip", resolved)
    }

    @Test
    fun resolveExternalStorageDocPath_primaryRoot() {
        val resolved = UriPathResolver.resolveExternalStorageDocPath(
            "primary:",
            "/storage/emulated/0"
        )
        assertEquals("/storage/emulated/0", resolved)
    }

    @Test
    fun resolveExternalStorageDocPath_sdCardVolume() {
        val resolved = UriPathResolver.resolveExternalStorageDocPath(
            "1234-5678:Backups/test.7z",
            "/storage/emulated/0"
        )
        assertEquals("/storage/1234-5678/Backups/test.7z", resolved)
    }

    @Test
    fun resolveExternalStorageDocPath_invalidIdReturnsNull() {
        assertNull(
            UriPathResolver.resolveExternalStorageDocPath(
                "invalid_doc_id",
                "/storage/emulated/0"
            )
        )
    }

    @Test
    fun extractStoragePathFromUriPath_extractsEmbeddedStoragePath() {
        val extracted = UriPathResolver.extractStoragePathFromUriPath(
            "/external_files/storage/emulated/0/Download/sample.zip"
        )
        assertEquals("/storage/emulated/0/Download/sample.zip", extracted)
    }

    @Test
    fun extractStoragePathFromUriPath_returnsNullWhenAbsent() {
        assertNull(
            UriPathResolver.extractStoragePathFromUriPath("/my_files/Download/sample.zip")
        )
    }

    @Test
    fun resolveExternalStorageDocPath_rejectsPathTraversalInPrimary() {
        assertNull(
            UriPathResolver.resolveExternalStorageDocPath(
                "primary:Download/../../Android/data/evil",
                "/storage/emulated/0"
            )
        )
        assertNull(
            UriPathResolver.resolveExternalStorageDocPath(
                "primary:../0/Download/archive.zip",
                "/storage/emulated/0"
            )
        )
    }

    @Test
    fun resolveExternalStorageDocPath_rejectsPathTraversalInRemovableAndType() {
        assertNull(
            UriPathResolver.resolveExternalStorageDocPath(
                "1234-5678:Backups/../../emulated/0",
                "/storage/emulated/0"
            )
        )
        assertNull(
            UriPathResolver.resolveExternalStorageDocPath(
                "../../data:local/tmp",
                "/storage/emulated/0"
            )
        )
        assertNull(
            UriPathResolver.resolveExternalStorageDocPath(
                "..:Download/archive.zip",
                "/storage/emulated/0"
            )
        )
    }

    @Test
    fun resolveExternalStorageDocPath_rejectsBackslashes() {
        assertNull(
            UriPathResolver.resolveExternalStorageDocPath(
                "primary:Download\\..\\archive.zip",
                "/storage/emulated/0"
            )
        )
    }
}
