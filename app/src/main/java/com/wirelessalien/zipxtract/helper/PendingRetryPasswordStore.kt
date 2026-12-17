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

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Stores retry passwords in-process keyed by a single-use random UUID token so
 * plaintext passwords are never placed into notification PendingIntents.
 */
object PendingRetryPasswordStore {
    private const val TTL_MS = 15 * 60 * 1000L

    private data class Entry(val password: String, val createdAtMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    fun store(password: String): String {
        pruneExpired()
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(password, System.currentTimeMillis())
        return token
    }

    fun consume(token: String?): String? {
        if (token.isNullOrEmpty()) return null
        val entry = entries.remove(token) ?: return null
        if (System.currentTimeMillis() - entry.createdAtMs > TTL_MS) {
            return null
        }
        return entry.password
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        entries.entries.removeIf { now - it.value.createdAtMs > TTL_MS }
    }
}
