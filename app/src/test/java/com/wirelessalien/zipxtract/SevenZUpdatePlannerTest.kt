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

package com.wirelessalien.zipxtract

import com.wirelessalien.zipxtract.service.SevenZExistingItem
import com.wirelessalien.zipxtract.service.SevenZSourceEntry
import com.wirelessalien.zipxtract.service.SevenZUpdateMode
import com.wirelessalien.zipxtract.service.SevenZUpdatePlanner
import com.wirelessalien.zipxtract.service.SevenZUpdateSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SevenZUpdatePlannerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val existing = listOf(
        SevenZExistingItem(0, "a.txt", false, 10_000),
        SevenZExistingItem(1, "dir", true, 10_000),
        SevenZExistingItem(2, "dir/b.txt", false, 10_000),
        SevenZExistingItem(3, "dir/old.txt", false, 10_000)
    )
    private val source = listOf(
        SevenZSourceEntry("a.txt", 5_000),      // older than archive
        SevenZSourceEntry("dir/b.txt", 20_000), // newer than archive
        SevenZSourceEntry("c.txt", 1_000)       // new
    )

    @Test
    fun addReplaceReplacesAllMatchesAndAddsNew() {
        val plan = SevenZUpdatePlanner.plan(SevenZUpdateMode.ADD_REPLACE, existing, source)
        assertEquals(listOf(0, 2), plan.removeIndices)
        assertEquals(listOf(0, 1, 2), plan.addSourceIndices)
    }

    @Test
    fun updateAddReplacesOnlyNewerAndAddsNew() {
        val plan = SevenZUpdatePlanner.plan(SevenZUpdateMode.UPDATE_ADD, existing, source)
        assertEquals(listOf(2), plan.removeIndices)
        assertEquals(listOf(1, 2), plan.addSourceIndices)
    }

    @Test
    fun freshenNeverAdds() {
        val plan = SevenZUpdatePlanner.plan(SevenZUpdateMode.FRESHEN, existing, source)
        assertEquals(listOf(2), plan.removeIndices)
        assertEquals(listOf(1), plan.addSourceIndices)
    }

    @Test
    fun synchronizeRemovesMissingItemsUnderRoots() {
        val plan = SevenZUpdatePlanner.plan(
            SevenZUpdateMode.SYNCHRONIZE, existing, source,
            roots = listOf("dir"), sourcePaths = setOf("dir", "dir/b.txt", "a.txt", "c.txt")
        )
        assertEquals(listOf(2, 3), plan.removeIndices)
        assertEquals(listOf(1, 2), plan.addSourceIndices)
    }

    @Test
    fun fileReplacingDirectoryRemovesDirectoryAndDescendants() {
        val sourceFileOverDir = listOf(SevenZSourceEntry("dir", 5_000, isDir = false))
        for (mode in listOf(SevenZUpdateMode.ADD_REPLACE, SevenZUpdateMode.UPDATE_ADD, SevenZUpdateMode.SYNCHRONIZE)) {
            val plan = SevenZUpdatePlanner.plan(mode, existing, sourceFileOverDir)
            assertEquals("mode=$mode", listOf(1, 2, 3), plan.removeIndices)
            assertEquals("mode=$mode", listOf(0), plan.addSourceIndices)
        }
        val freshenPlan = SevenZUpdatePlanner.plan(SevenZUpdateMode.FRESHEN, existing, sourceFileOverDir)
        assertTrue(freshenPlan.removeIndices.isEmpty())
        assertTrue(freshenPlan.addSourceIndices.isEmpty())
    }

    @Test
    fun directoryReplacingFileRemovesConflictingFile() {
        val sourceDirOverFile = listOf(
            SevenZSourceEntry("a.txt", 5_000, isDir = true),
            SevenZSourceEntry("a.txt/inside.txt", 5_000, isDir = false)
        )
        val plan = SevenZUpdatePlanner.plan(SevenZUpdateMode.UPDATE_ADD, existing, sourceDirOverFile)
        assertEquals(listOf(0), plan.removeIndices)
        assertEquals(listOf(0, 1), plan.addSourceIndices)

        val freshenPlan = SevenZUpdatePlanner.plan(SevenZUpdateMode.FRESHEN, existing, sourceDirOverFile)
        assertTrue(freshenPlan.removeIndices.isEmpty())
        assertTrue(freshenPlan.addSourceIndices.isEmpty())
    }

    @Test
    fun nestedFileRemovesConflictingFileAncestor() {
        val nestedOnly = listOf(SevenZSourceEntry("a.txt/child.txt", 5_000, isDir = false))
        val plan = SevenZUpdatePlanner.plan(SevenZUpdateMode.UPDATE_ADD, existing, nestedOnly)
        assertEquals(listOf(0), plan.removeIndices)
        assertEquals(listOf(0), plan.addSourceIndices)
    }

    @Test
    fun collectFilesToAddIncludesEmptyDirectoriesAndSynchronizePreservesThem() {
        val rootDir = tempFolder.newFolder("folder")
        val emptySub = File(rootDir, "emptySub").apply { mkdirs() }
        val nonEmptySub = File(rootDir, "sub").apply { mkdirs() }
        val fileInSub = File(nonEmptySub, "keep.txt").apply { writeText("ok") }

        val collected = SevenZUpdateSupport.collectFilesToAdd(listOf(rootDir.absolutePath to "folder"))
        val paths = collected.map { it.second }.toSet()
        assertEquals(setOf("folder", "folder/emptySub", "folder/sub", "folder/sub/keep.txt"), paths)
        assertTrue(collected.first { it.second == "folder/emptySub" }.first.isDirectory)
        assertEquals(fileInSub.absolutePath, collected.first { it.second == "folder/sub/keep.txt" }.first.absolutePath)
        assertTrue(emptySub.isDirectory)

        val archivedWithoutExplicitEmptyDir = listOf(
            SevenZExistingItem(0, "folder/emptySub/old.txt", false, 10_000),
            SevenZExistingItem(1, "folder/sub/keep.txt", false, fileInSub.lastModified())
        )
        val sourceEntries = collected.map { SevenZSourceEntry(it.second, it.first.lastModified(), it.first.isDirectory) }
        val plan = SevenZUpdatePlanner.plan(
            SevenZUpdateMode.SYNCHRONIZE,
            archivedWithoutExplicitEmptyDir,
            sourceEntries,
            roots = listOf("folder"),
            sourcePaths = paths
        )
        // old.txt is removed, and emptySub (plus folder, sub) is added as a directory entry
        assertEquals(listOf(0), plan.removeIndices)
        val addedPaths = plan.addSourceIndices.map { sourceEntries[it].path }.toSet()
        assertTrue("folder/emptySub" in addedPaths)
    }

    @Test
    fun unknownModeNameFallsBackToAddReplace() {
        assertEquals(SevenZUpdateMode.ADD_REPLACE, SevenZUpdateMode.fromName(null))
        assertEquals(SevenZUpdateMode.FRESHEN, SevenZUpdateMode.fromName("FRESHEN"))
    }
}
