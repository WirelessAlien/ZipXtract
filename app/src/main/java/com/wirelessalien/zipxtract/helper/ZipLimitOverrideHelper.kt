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

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.service.ExtractArchiveService
import com.wirelessalien.zipxtract.service.ExtractMultipartZipService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
                val lifecycleOwner = context.findLifecycleOwner()
                val hostActivity = context.findActivity()
                val launchScope = lifecycleOwner?.lifecycleScope ?: CoroutineScope(Dispatchers.IO)
                launchScope.launch {
                    var jobId: String? = null
                    var started = false
                    try {
                        jobId = withContext(Dispatchers.IO) {
                            fileOperationsDao.addFilesForJob(listOf(event.filePath))
                        }
                        val targetService = event.targetServiceClass ?: if (event.isMultipartZip) {
                            ExtractMultipartZipService::class.java
                        } else {
                            ExtractArchiveService::class.java
                        }
                        val intent = Intent(appContext, targetService).apply {
                            putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                            event.passwordToken?.takeIf { it.isNotEmpty() }?.let {
                                putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, it)
                            }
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
                            val hostAlive = (lifecycleOwner == null || lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) &&
                                (hostActivity == null || (!hostActivity.isFinishing && !hostActivity.isDestroyed))
                            if (started && hostAlive) {
                                onRetryStarted()
                            }
                        }
                    } finally {
                        if (!started) {
                            event.passwordToken?.let { PendingRetryPasswordStore.consume(it) }
                            val failedJobId = jobId
                            if (failedJobId != null) {
                                withContext(Dispatchers.IO + NonCancellable) {
                                    try {
                                        fileOperationsDao.deleteFilesForJob(failedJobId)
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                            OngoingTaskManager.clearTask(taskId)
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private tailrec fun Context.findLifecycleOwner(): LifecycleOwner? = when (this) {
        is LifecycleOwner -> this
        is ContextWrapper -> baseContext.findLifecycleOwner()
        else -> null
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
}
