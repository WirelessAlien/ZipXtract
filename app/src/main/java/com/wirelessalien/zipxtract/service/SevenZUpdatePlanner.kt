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

/** File or directory to add. [path] is the path inside the archive. */
data class SevenZSourceEntry(val path: String, val modified: Long, val isDir: Boolean = false)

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
        val normalizedExisting = existing.map { it to normalize(it.path) }
        val byPath = normalizedExisting.groupBy({ it.second }, { it.first })
        val existingPrefixes = HashSet<String>()
        for ((_, normPath) in normalizedExisting) {
            var slash = normPath.indexOf('/')
            while (slash > 0) {
                existingPrefixes.add(normPath.substring(0, slash))
                slash = normPath.indexOf('/', slash + 1)
            }
        }
        val remove = sortedSetOf<Int>()
        val add = mutableListOf<Int>()

        fun removeDescendants(dirPath: String) {
            if (dirPath !in existingPrefixes) return
            val prefix = "$dirPath/"
            for ((item, normPath) in normalizedExisting) {
                if (normPath.startsWith(prefix)) remove.add(item.index)
            }
        }

        fun removeConflictingFileAncestors(path: String) {
            var slash = path.indexOf('/')
            while (slash > 0) {
                val ancestor = path.substring(0, slash)
                byPath[ancestor].orEmpty().filter { !it.isDir }.forEach { remove.add(it.index) }
                slash = path.indexOf('/', slash + 1)
            }
        }

        source.forEachIndexed { i, entry ->
            val p = normalize(entry.path)
            if (p.isEmpty()) return@forEachIndexed
            val exactMatches = byPath[p].orEmpty()
            val sameTypeMatches = exactMatches.filter { it.isDir == entry.isDir }
            val conflictingTypeMatches = exactMatches.filter { it.isDir != entry.isDir }

            if (sameTypeMatches.isEmpty()) {
                if (mode == SevenZUpdateMode.FRESHEN) return@forEachIndexed
                conflictingTypeMatches.forEach { remove.add(it.index) }
                if (!entry.isDir) removeDescendants(p)
                removeConflictingFileAncestors(p)
                add.add(i)
                return@forEachIndexed
            }

            val replace = when (mode) {
                SevenZUpdateMode.ADD_REPLACE -> true
                else -> sameTypeMatches.any { isNewer(entry.modified, it.modified) }
            }
            if (replace) {
                exactMatches.forEach { remove.add(it.index) }
                if (!entry.isDir) removeDescendants(p)
                removeConflictingFileAncestors(p)
                add.add(i)
            }
        }
        if (mode == SevenZUpdateMode.SYNCHRONIZE) {
            val normalizedSource = sourcePaths.map { normalize(it) }.toSet()
            val normalizedRoots = roots.map { normalize(it) }
            for ((item, p) in normalizedExisting) {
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
