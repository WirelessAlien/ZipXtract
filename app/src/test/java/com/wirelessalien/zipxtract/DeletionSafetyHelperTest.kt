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

import com.wirelessalien.zipxtract.helper.DeletionSafetyHelper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class DeletionSafetyHelperTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun isProtectedPath_protectsExactRootsAndSubtrees() {
        val exactRoot = tempFolder.newFolder("exact_root")
        val subtree = tempFolder.newFolder("protected_subtree")
        val insideSubtree = File(subtree, "child.txt").apply { writeText("data") }
        val outside = tempFolder.newFile("normal.txt")

        val exactRoots = setOf(exactRoot.canonicalPath)
        val subtrees = setOf(subtree.canonicalPath)

        assertTrue(DeletionSafetyHelper.isProtectedPath(exactRoot, exactRoots, subtrees))
        assertTrue(DeletionSafetyHelper.isProtectedPath(subtree, exactRoots, subtrees))
        assertTrue(DeletionSafetyHelper.isProtectedPath(insideSubtree, exactRoots, subtrees))
        assertFalse(DeletionSafetyHelper.isProtectedPath(outside, exactRoots, subtrees))
    }

    @Test
    fun isProtectedPath_protectsSymlinkExactRootAndSymlinkInsideSubtree() {
        val targetDir = tempFolder.newFolder("target_dir")
        val rootParent = tempFolder.newFolder("root_parent")
        val subtreeDir = tempFolder.newFolder("protected_data_dir")
        val safeDir = tempFolder.newFolder("user_downloads")

        val symlinkAtRoot = File(rootParent, "sdcard_link")
        val symlinkInsideSubtree = File(subtreeDir, "inner_link")
        val userSymlinkToRoot = File(safeDir, "user_link")

        try {
            Files.createSymbolicLink(symlinkAtRoot.toPath(), targetDir.toPath())
            Files.createSymbolicLink(symlinkInsideSubtree.toPath(), safeDir.toPath())
            Files.createSymbolicLink(userSymlinkToRoot.toPath(), symlinkAtRoot.toPath())
        } catch (e: Exception) {
            assumeNoException("OS/filesystem does not allow creating symlinks in tests", e)
            return
        }

        val exactRoots = setOf(symlinkAtRoot.absoluteFile.normalize().path)
        val subtrees = setOf(subtreeDir.canonicalPath)

        assertTrue(DeletionSafetyHelper.isProtectedPath(symlinkAtRoot, exactRoots, subtrees))
        assertTrue(DeletionSafetyHelper.isProtectedPath(symlinkInsideSubtree, exactRoots, subtrees))
        assertFalse(DeletionSafetyHelper.isProtectedPath(userSymlinkToRoot, exactRoots, subtrees))
    }

    @Test
    fun isProtectedPath_blocksAndroidFoldersAndAllowsInsideDataObbAndMedia() {
        val storageRoot = tempFolder.newFolder("emulated_0")
        val androidDir = File(storageRoot, "Android").apply { mkdirs() }
        val androidData = File(androidDir, "data").apply { mkdirs() }
        val androidObb = File(androidDir, "obb").apply { mkdirs() }
        val androidMedia = File(androidDir, "media").apply { mkdirs() }
        val dataFile = File(androidData, "com.example/cache.bin").apply {
            parentFile?.mkdirs()
            writeText("data")
        }
        val obbFile = File(androidObb, "com.example/main.obb").apply {
            parentFile?.mkdirs()
            writeText("obb")
        }
        val mediaFile = File(androidMedia, "com.example/photo.jpg").apply {
            parentFile?.mkdirs()
            writeText("img")
        }
        val downloads = File(storageRoot, "Download").apply { mkdirs() }

        val exactRoots = setOf(
            storageRoot.canonicalPath,
            androidDir.canonicalPath,
            androidData.canonicalPath,
            androidObb.canonicalPath,
            androidMedia.canonicalPath
        )
        val subtrees = emptySet<String>()

        assertTrue(DeletionSafetyHelper.isProtectedPath(androidDir, exactRoots, subtrees))
        assertTrue(DeletionSafetyHelper.isProtectedPath(androidData, exactRoots, subtrees))
        assertTrue(DeletionSafetyHelper.isProtectedPath(androidObb, exactRoots, subtrees))
        assertTrue(DeletionSafetyHelper.isProtectedPath(androidMedia, exactRoots, subtrees))
        assertFalse(DeletionSafetyHelper.isProtectedPath(dataFile, exactRoots, subtrees))
        assertFalse(DeletionSafetyHelper.isProtectedPath(obbFile, exactRoots, subtrees))
        assertFalse(DeletionSafetyHelper.isProtectedPath(mediaFile, exactRoots, subtrees))
        assertFalse(DeletionSafetyHelper.isProtectedPath(downloads, exactRoots, subtrees))

        val defaultChecker = DeletionSafetyHelper.createProtectedPathChecker(null)
        if (File.separatorChar == '/') {
            assertTrue(defaultChecker(File("/storage/emulated/0/Android")))
            assertTrue(defaultChecker(File("/storage/emulated/0/Android/data")))
            assertTrue(defaultChecker(File("/storage/emulated/0/Android/obb")))
            assertTrue(defaultChecker(File("/storage/emulated/0/Android/media")))
            assertFalse(defaultChecker(File("/storage/emulated/0/Android/data/com.example/cache.bin")))
            assertFalse(defaultChecker(File("/storage/emulated/0/Android/obb/com.example/main.obb")))
            assertFalse(defaultChecker(File("/storage/emulated/0/Android/media/com.example/photo.jpg")))
        }
    }
}
