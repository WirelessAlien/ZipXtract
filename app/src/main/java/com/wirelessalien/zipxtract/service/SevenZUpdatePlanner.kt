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

/**
 * Update modes modelled on the 7-Zip "Update mode" option.
 */
enum class SevenZUpdateMode {
    /** Add new files and replace files that have the same path. */
    ADD_REPLACE,
    /** Add new files and replace only files that are older than the source. */
    UPDATE_ADD,
    /** Replace only older files that already exist in the archive. Never adds. */
    FRESHEN,
    /** Update and add, and remove archive files under the added folders that no longer exist in the source. */
    SYNCHRONIZE;

    companion object {
        fun fromName(name: String?): SevenZUpdateMode =
            entries.firstOrNull { it.name == name } ?: ADD_REPLACE
    }
}

/** Existing archive entry. [modified] is in epoch milliseconds, or null if unknown. */
data class SevenZExistingItem(val index: Int, val path: String, val isDir: Boolean, val modified: Long?)

/** File to add. [path] is the path inside the archive. */
data class SevenZSourceEntry(val path: String, val modified: Long)

/** Result: archive indices to drop and indices into the source list to add. */
data class SevenZUpdatePlan(val removeIndices: List<Int>, val addSourceIndices: List<Int>)

object SevenZUpdatePlanner {

    /**
     * @param roots archive paths of the top-level items the user added (used by SYNCHRONIZE)
     * @param sourcePaths every archive path (files and folders) that exists in the source (used by SYNCHRONIZE)
     */
    fun plan(
        mode: SevenZUpdateMode,
        existing: List<SevenZExistingItem>,
        source: List<SevenZSourceEntry>,
        roots: List<String> = emptyList(),
        sourcePaths: Set<String> = emptySet()
    ): SevenZUpdatePlan {
        val byPath = existing.groupBy { normalize(it.path) }
        val remove = sortedSetOf<Int>()
        val add = mutableListOf<Int>()
        source.forEachIndexed { i, entry ->
            val matches = byPath[normalize(entry.path)].orEmpty().filter { !it.isDir }
            if (matches.isEmpty()) {
                if (mode != SevenZUpdateMode.FRESHEN) add.add(i)
                return@forEachIndexed
            }
            val replace = when (mode) {
                SevenZUpdateMode.ADD_REPLACE -> true
                else -> matches.any { isNewer(entry.modified, it.modified) }
            }
            if (replace) {
                matches.forEach { remove.add(it.index) }
                add.add(i)
            }
        }
        if (mode == SevenZUpdateMode.SYNCHRONIZE) {
            val normalizedSource = sourcePaths.map { normalize(it) }.toSet()
            val normalizedRoots = roots.map { normalize(it) }
            for (item in existing) {
                val p = normalize(item.path)
                val underRoot = normalizedRoots.any { p.startsWith("$it/") }
                if (underRoot && p !in normalizedSource) remove.add(item.index)
            }
        }
        return SevenZUpdatePlan(remove.toList(), add)
    }

    // Compare at whole-second resolution, because archive and file system timestamps differ in precision.
    private fun isNewer(source: Long, archived: Long?): Boolean =
        archived == null || source / 1000 > archived / 1000

    private fun normalize(path: String) = path.replace("\\", "/").trim('/')
}
