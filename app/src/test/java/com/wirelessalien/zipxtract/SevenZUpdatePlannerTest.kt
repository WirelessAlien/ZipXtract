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
import org.junit.Assert.assertEquals
import org.junit.Test

class SevenZUpdatePlannerTest {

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
    fun unknownModeNameFallsBackToAddReplace() {
        assertEquals(SevenZUpdateMode.ADD_REPLACE, SevenZUpdateMode.fromName(null))
        assertEquals(SevenZUpdateMode.FRESHEN, SevenZUpdateMode.fromName("FRESHEN"))
    }
}
