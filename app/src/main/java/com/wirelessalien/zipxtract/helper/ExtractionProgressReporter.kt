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

/**
 * Throttles notification updates and file-level EventBus progress emissions so archives
 * with thousands of small files still report live activity without flooding the UI.
 */
class ExtractionProgressReporter(
    private val notifyIntervalMs: Long = 500L,
    private val fileLogIntervalMs: Long = 150L,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onNotify: (progress: Int) -> Unit,
    private val onEmit: (progress: Int, currentFile: String?) -> Unit
) {
    private var lastNotifyTime = 0L
    private var lastEventEmitTime = 0L
    private var lastProgress = 0
    private var latestFileName: String? = null
    private var lastEmittedFileName: String? = null

    @Synchronized
    fun onFileStarted(filePath: String?) {
        val normalized = normalizeEntryPath(filePath) ?: return
        latestFileName = normalized
        val now = clockMs()
        if (normalized != lastEmittedFileName && now - lastEventEmitTime >= fileLogIntervalMs) {
            lastEventEmitTime = now
            lastEmittedFileName = normalized
            onEmit(lastProgress, normalized)
        }
    }

    @Synchronized
    fun onProgress(progress: Int, filePath: String? = null) {
        val clamped = progress.coerceIn(0, 100)
        lastProgress = clamped
        normalizeEntryPath(filePath)?.let { latestFileName = it }

        val now = clockMs()
        val shouldNotify = clamped == 0 || clamped == 100 || (now - lastNotifyTime >= notifyIntervalMs)
        if (shouldNotify) {
            lastNotifyTime = now
            lastEventEmitTime = now
            lastEmittedFileName = latestFileName
            onNotify(clamped)
            onEmit(clamped, latestFileName)
        } else if (
            latestFileName != null &&
            latestFileName != lastEmittedFileName &&
            now - lastEventEmitTime >= fileLogIntervalMs
        ) {
            lastEventEmitTime = now
            lastEmittedFileName = latestFileName
            onEmit(clamped, latestFileName)
        }
    }

    @Synchronized
    fun reset() {
        lastNotifyTime = 0L
        lastEventEmitTime = 0L
        lastProgress = 0
        latestFileName = null
        lastEmittedFileName = null
    }

    companion object {
        fun normalizeEntryPath(rawPath: String?): String? {
            val trimmed = rawPath?.trim()?.replace('\\', '/')?.trim('/')
            return trimmed?.takeIf { it.isNotEmpty() }
        }
    }
}

/**
 * Bounded tail-following buffer of recently extracted file paths for UI log display.
 */
class TailLogBuffer(private val maxLines: Int = 100) {
    private val lines = ArrayDeque<String>(maxLines)

    fun append(entry: String?): Boolean {
        val normalized = ExtractionProgressReporter.normalizeEntryPath(entry) ?: return false
        if (lines.lastOrNull() == normalized) return false
        if (lines.size >= maxLines) {
            lines.removeFirst()
        }
        lines.addLast(normalized)
        return true
    }

    fun clear() {
        lines.clear()
    }

    fun isEmpty(): Boolean = lines.isEmpty()

    fun asText(): String = lines.joinToString(separator = "\n")
}
