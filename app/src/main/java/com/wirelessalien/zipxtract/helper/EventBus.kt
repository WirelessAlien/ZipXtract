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

package com.wirelessalien.zipxtract.helper

import com.wirelessalien.zipxtract.service.ExtractConflictPolicy
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed class AppEvent {
    abstract val taskId: Long?

    data class ExtractionProgress(
        val progress: Int,
        override val taskId: Long? = null,
        val currentFile: String? = null
    ) : AppEvent()
    data class ExtractionComplete(val dirPath: String, override val taskId: Long? = null) : AppEvent()
    data class ExtractionError(val errorMessage: String, override val taskId: Long? = null) : AppEvent()
    data class ExtractionCancelled(override val taskId: Long? = null) : AppEvent()
    data class ExtractionLimitExceeded(
        val errorMessage: String,
        val filePath: String,
        val password: String?,
        val destinationPath: String?,
        val itemsToExtract: ArrayList<String>?,
        val isMultipartZip: Boolean,
        val useAppNameDir: Boolean,
        val createSubfolder: Boolean = true,
        val conflictPolicy: ExtractConflictPolicy = ExtractConflictPolicy.ASK,
        override val taskId: Long? = null
    ) : AppEvent()
    data class ExtractionConflict(
        val filePath: String,
        val password: String?,
        val destinationPath: String?,
        val itemsToExtract: ArrayList<String>?,
        val serviceType: String,
        val useAppNameDir: Boolean,
        val createSubfolder: Boolean,
        val bypassZipLimits: Boolean,
        val conflictCount: Int,
        val hasTypeMismatch: Boolean,
        val typeMismatchMessage: String? = null,
        val isTypeMismatchFailure: Boolean = false,
        override val taskId: Long? = null
    ) : AppEvent()
    data class ArchiveProgress(val progress: Int, override val taskId: Long? = null) : AppEvent()
    data class ArchiveComplete(val dirPath: String?, override val taskId: Long? = null) : AppEvent()
    data class ArchiveError(val errorMessage: String?, override val taskId: Long? = null) : AppEvent()
    data class ArchiveCancelled(override val taskId: Long? = null) : AppEvent()
}

object EventBus {
    private val _events = MutableSharedFlow<AppEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: Flow<AppEvent> = _events.asSharedFlow()

    fun emit(event: AppEvent) {
        _events.tryEmit(event)
    }
}
