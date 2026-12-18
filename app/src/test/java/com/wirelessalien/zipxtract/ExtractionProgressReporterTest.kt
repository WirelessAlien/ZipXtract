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

import com.wirelessalien.zipxtract.helper.ExtractionProgressReporter
import com.wirelessalien.zipxtract.helper.TailLogBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionProgressReporterTest {

    @Test
    fun emitsFileUpdatesWhenPercentageStallsOnSmallFiles() {
        var now = 1000L
        val notifications = mutableListOf<Int>()
        val emissions = mutableListOf<Pair<Int, String?>>()

        val reporter = ExtractionProgressReporter(
            notifyIntervalMs = 500L,
            fileLogIntervalMs = 150L,
            clockMs = { now },
            onNotify = { notifications.add(it) },
            onEmit = { p, file -> emissions.add(p to file) }
        )

        reporter.onProgress(82, "big.bin")
        assertEquals(listOf(82), notifications)
        assertEquals(listOf(82 to "big.bin"), emissions)

        // Rapid burst of small files within 150ms should not spam EventBus
        now = 1050L
        reporter.onFileStarted("small/a.txt")
        now = 1100L
        reporter.onFileStarted("small/b.txt")
        assertEquals(1, emissions.size)

        // Once 150ms elapses, the latest file is emitted at the stalled 82% without re-notifying
        now = 1200L
        reporter.onFileStarted("small/c.txt")
        assertEquals(1, notifications.size)
        assertEquals(listOf(82 to "big.bin", 82 to "small/c.txt"), emissions)
    }

    @Test
    fun tailLogBufferCapsLinesAndDeduplicatesConsecutiveEntries() {
        val buffer = TailLogBuffer(maxLines = 3)
        assertTrue(buffer.isEmpty())

        assertFalse(buffer.append("   "))
        assertTrue(buffer.append("\\dir\\a.txt"))
        assertFalse(buffer.append("dir/a.txt"))
        assertTrue(buffer.append("dir/b.txt"))
        assertTrue(buffer.append("dir/c.txt"))
        assertTrue(buffer.append("dir/d.txt"))

        assertEquals("dir/b.txt\ndir/c.txt\ndir/d.txt", buffer.asText())

        buffer.clear()
        assertTrue(buffer.isEmpty())
        assertEquals("", buffer.asText())
    }
}
