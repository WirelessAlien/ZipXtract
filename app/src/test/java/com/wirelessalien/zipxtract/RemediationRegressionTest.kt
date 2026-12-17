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

import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.ExtractionGuard
import com.wirelessalien.zipxtract.helper.FileIconHelper
import com.wirelessalien.zipxtract.helper.GuardedInputStream
import com.wirelessalien.zipxtract.helper.MimeTypeHelper
import com.wirelessalien.zipxtract.helper.OngoingTaskManager
import com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore
import com.wirelessalien.zipxtract.helper.RenameHelper
import com.wirelessalien.zipxtract.helper.TaskStatus
import com.wirelessalien.zipxtract.helper.TaskType
import com.wirelessalien.zipxtract.helper.ZipLimitExceededException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class RemediationRegressionTest {

    @After
    fun tearDown() {
        OngoingTaskManager.clearTask()
    }

    @Test
    fun turkishLocaleDoesNotBreakExtensionMatching() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale("tr", "TR"))
            assertTrue(MimeTypeHelper.isArchive(File("ARCHIVE.ZIP")))
            assertTrue(MimeTypeHelper.isArchive(File("IMAGE.ISO")))
            assertTrue(MimeTypeHelper.isVideo(File("CLIP.AVI")))
            assertEquals(
                FileIconHelper.FileCategory.ARCHIVE,
                FileIconHelper.getFileCategory("BACKUP.ZIP", isDirectory = false)
            )
            assertEquals("ZIP", FileIconHelper.getDisplayExtension("archive.zip"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun renameHelperRejectsFatIllegalCharsAndOver255Bytes() {
        assertEquals(
            RenameHelper.NameValidationResult.INVALID_CHARS,
            RenameHelper.validateFileName("bad:name.txt")
        )
        assertEquals(
            RenameHelper.NameValidationResult.INVALID_CHARS,
            RenameHelper.validateFileName("bad*name?.txt")
        )
        val longName = "a".repeat(256)
        assertEquals(
            RenameHelper.NameValidationResult.INVALID_CHARS,
            RenameHelper.validateFileName(longName)
        )
        assertEquals(
            RenameHelper.NameValidationResult.VALID,
            RenameHelper.validateFileName("valid_name_123.txt")
        )
    }

    @Test
    fun pendingRetryPasswordStoreIsSingleUseAndClears() {
        val token = PendingRetryPasswordStore.store("s3cr3t!")
        assertNotNull(token)
        assertEquals("s3cr3t!", PendingRetryPasswordStore.consume(token))
        assertNull(PendingRetryPasswordStore.consume(token))
    }

    @Test
    fun eventBusUpdatesOngoingTaskManagerSynchronously() {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.EXTRACTION, "test.zip", "/tmp")
        assertNotNull(taskId)
        assertTrue(OngoingTaskManager.isTaskRunning)

        EventBus.emit(AppEvent.ExtractionComplete("/tmp", taskId))
        assertFalse(OngoingTaskManager.isTaskRunning)
        assertEquals(TaskStatus.COMPLETED, OngoingTaskManager.currentTask.value?.status)
    }

    @Test
    fun guardedInputStreamSkipEnforcesExtractionGuardLimits() {
        val guard = ExtractionGuard(
            totalInputBytes = 100L,
            initialAvailableBytes = null,
            maxTotalUncompressedSize = 1024L,
            maxCompressionRatio = 100.0,
            ratioCheckMinBytes = Long.MAX_VALUE
        )
        val stream = GuardedInputStream(ByteArrayInputStream(ByteArray(2048)), guard)
        assertEquals(512L, stream.skip(512L))
        assertEquals(512L, guard.bytesWritten)

        try {
            stream.skip(600L)
            fail("Expected ZipLimitExceededException when skipping past maxTotalUncompressedSize")
        } catch (_: ZipLimitExceededException) {
            // expected
        }
    }

    @Test
    fun pendingRetryPasswordStoreEvictsOldestWhenCapExceeded() {
        val tokens = (0 until 33).map { index ->
            PendingRetryPasswordStore.store("pw-$index")
        }
        assertNull(PendingRetryPasswordStore.consume(tokens.first()))
        assertEquals("pw-32", PendingRetryPasswordStore.consume(tokens.last()))
        for (i in 1 until 32) {
            PendingRetryPasswordStore.consume(tokens[i])
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun pendingRetryPasswordStorePrunesExpiredOnConsume() {
        val expiredToken = PendingRetryPasswordStore.store("expired-pw")
        val freshToken = PendingRetryPasswordStore.store("fresh-pw")

        val entriesField = PendingRetryPasswordStore::class.java.getDeclaredField("entries")
        entriesField.isAccessible = true
        val entries = entriesField.get(PendingRetryPasswordStore) as ConcurrentHashMap<String, Any>

        val expiredEntry = entries[expiredToken]!!
        val createdAtField = expiredEntry.javaClass.getDeclaredField("createdAtNanos")
        createdAtField.isAccessible = true
        createdAtField.setLong(expiredEntry, System.nanoTime() - TimeUnit.MINUTES.toNanos(16))

        assertEquals("fresh-pw", PendingRetryPasswordStore.consume(freshToken))
        assertFalse(entries.containsKey(expiredToken))
        assertNull(PendingRetryPasswordStore.consume(expiredToken))
    }
}
