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

import android.content.Context
import android.content.Intent
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.service.ExtractArchiveService
import com.wirelessalien.zipxtract.service.ExtractMultipartZipService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Displays a confirmation dialog when ZIP extraction is blocked by configurable resource limits,
 * allowing the user to retry extraction with [ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS] enabled.
 */
object ZipLimitOverrideHelper {

    fun showOverrideDialog(
        context: Context,
        fileOperationsDao: FileOperationsDao,
        event: AppEvent.ExtractionLimitExceeded,
        onRetryStarted: () -> Unit = {}
    ) {
        MaterialAlertDialogBuilder(context, R.style.MaterialDialog)
            .setTitle(R.string.zip_limit_exceeded_title)
            .setMessage(context.getString(R.string.zip_limit_exceeded_message, event.errorMessage))
            .setPositiveButton(R.string.extract_anyway) { _, _ ->
                val taskId = OngoingTaskManager.startTaskWithId(
                    TaskType.EXTRACTION,
                    File(event.filePath).name,
                    event.destinationPath
                ) ?: return@setPositiveButton
                val appContext = context.applicationContext
                CoroutineScope(Dispatchers.IO).launch {
                    var jobId: String? = null
                    var started = false
                    try {
                        jobId = fileOperationsDao.addFilesForJob(listOf(event.filePath))
                        val targetService = event.targetServiceClass ?: if (event.isMultipartZip) {
                            ExtractMultipartZipService::class.java
                        } else {
                            ExtractArchiveService::class.java
                        }
                        val intent = Intent(appContext, targetService).apply {
                            putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                            putExtra(ServiceConstants.EXTRA_PASSWORD, event.password)
                            putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, event.destinationPath)
                            putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, event.useAppNameDir)
                            putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, event.createSubfolder)
                            putExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, true)
                            putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
                            if (!event.itemsToExtract.isNullOrEmpty() && !event.isMultipartZip) {
                                putStringArrayListExtra(ServiceConstants.EXTRA_ITEMS_TO_EXTRACT, event.itemsToExtract)
                            }
                        }
                        withContext(Dispatchers.Main) {
                            started = ServiceStartHelper.startForegroundServiceSafely(appContext, intent)
                            if (started) {
                                onRetryStarted()
                            }
                        }
                    } finally {
                        if (!started) {
                            val failedJobId = jobId
                            if (failedJobId != null) {
                                try {
                                    fileOperationsDao.deleteFilesForJob(failedJobId)
                                } catch (_: Exception) {
                                }
                            }
                            OngoingTaskManager.clearTask()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
