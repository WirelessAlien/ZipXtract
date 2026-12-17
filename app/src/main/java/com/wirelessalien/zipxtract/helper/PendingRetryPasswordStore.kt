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
import java.util.concurrent.TimeUnit

/**
 * Stores retry passwords in-process keyed by a single-use random UUID token so
 * plaintext passwords are never placed into notification PendingIntents.
 */
object PendingRetryPasswordStore {
    private val TTL_NANOS = TimeUnit.MINUTES.toNanos(15)
    private const val MAX_ENTRIES = 32

    private class Entry(val password: CharArray, val createdAtNanos: Long) {
        fun zero() {
            password.fill('\u0000')
        }
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    @Synchronized
    fun store(password: String): String {
        val now = System.nanoTime()
        pruneExpired(now)
        while (entries.size >= MAX_ENTRIES) {
            val oldestKey = entries.entries.maxByOrNull { now - it.value.createdAtNanos }?.key ?: break
            entries.remove(oldestKey)?.zero()
        }
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(password.toCharArray(), now)
        return token
    }

    @Synchronized
    fun consume(token: String?): String? {
        val now = System.nanoTime()
        pruneExpired(now)
        if (token.isNullOrEmpty()) return null
        val entry = entries.remove(token) ?: return null
        return try {
            if (now - entry.createdAtNanos > TTL_NANOS) {
                null
            } else {
                String(entry.password)
            }
        } finally {
            entry.zero()
        }
    }

    private fun pruneExpired(now: Long = System.nanoTime()) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val mapEntry = iterator.next()
            if (now - mapEntry.value.createdAtNanos > TTL_NANOS) {
                iterator.remove()
                mapEntry.value.zero()
            }
        }
    }
}
