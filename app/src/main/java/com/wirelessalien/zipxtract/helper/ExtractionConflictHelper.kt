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

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.activity.MainActivity
import com.wirelessalien.zipxtract.constant.BroadcastConstants.EXTRACTION_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.service.ExtractArchiveService
import com.wirelessalien.zipxtract.service.ExtractConflictPolicy
import com.wirelessalien.zipxtract.service.ExtractCsArchiveService
import com.wirelessalien.zipxtract.service.ExtractMultipart7zService
import com.wirelessalien.zipxtract.service.ExtractMultipartZipService
import com.wirelessalien.zipxtract.service.ExtractRarService
import java.io.File

/**
 * Displays a conflict resolution dialog when extracting without a subfolder encounters existing
 * files or file-vs-directory type mismatches, allowing the user to retry with a chosen policy.
 */
object ExtractionConflictHelper {

    const val SERVICE_ARCHIVE = "archive"
    const val SERVICE_CS = "cs"
    const val SERVICE_RAR = "rar"
    const val SERVICE_MULTIPART_7Z = "multipart_7z"
    const val SERVICE_MULTIPART_ZIP = "multipart_zip"

    const val ACTION_RESOLVE_EXTRACTION_CONFLICT = "com.wirelessalien.zipxtract.ACTION_RESOLVE_EXTRACTION_CONFLICT"
    private const val CONFLICT_NOTIFICATION_ID = 1099
    private const val EXTRA_CONFLICT_SERVICE_TYPE = "conflict_service_type"
    private const val EXTRA_CONFLICT_COUNT = "conflict_count"
    private const val EXTRA_CONFLICT_HAS_MISMATCH = "conflict_has_mismatch"
    private const val EXTRA_CONFLICT_MISMATCH_MSG = "conflict_mismatch_msg"
    private const val EXTRA_CONFLICT_IS_MISMATCH_FAIL = "conflict_is_mismatch_fail"

    fun showConflictNotification(context: Context, event: AppEvent.ExtractionConflict) {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_RESOLVE_EXTRACTION_CONFLICT
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ServiceConstants.EXTRA_FILE_PATH, event.filePath)
            putExtra(ServiceConstants.EXTRA_PASSWORD, event.password)
            putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, event.destinationPath)
            putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, event.useAppNameDir)
            putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, event.createSubfolder)
            putExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, event.bypassZipLimits)
            putExtra(EXTRA_CONFLICT_SERVICE_TYPE, event.serviceType)
            putExtra(EXTRA_CONFLICT_COUNT, event.conflictCount)
            putExtra(EXTRA_CONFLICT_HAS_MISMATCH, event.hasTypeMismatch)
            putExtra(EXTRA_CONFLICT_MISMATCH_MSG, event.typeMismatchMessage)
            putExtra(EXTRA_CONFLICT_IS_MISMATCH_FAIL, event.isTypeMismatchFailure)
            if (!event.itemsToExtract.isNullOrEmpty()) {
                putStringArrayListExtra(ServiceConstants.EXTRA_ITEMS_TO_EXTRACT, event.itemsToExtract)
            }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(context, CONFLICT_NOTIFICATION_ID, intent, flags)

        val title = if (event.isTypeMismatchFailure) {
            context.getString(R.string.extract_type_mismatch_title)
        } else {
            context.getString(R.string.extract_conflict_title)
        }
        val message = if (event.isTypeMismatchFailure) {
            event.typeMismatchMessage ?: context.getString(R.string.extract_type_mismatch_message, "")
        } else {
            context.getString(R.string.extract_conflict_message, event.conflictCount)
        }

        val notification = NotificationCompat.Builder(context, EXTRACTION_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        notificationManager?.notify(CONFLICT_NOTIFICATION_ID, notification)
    }

    fun parseConflictEvent(intent: Intent): AppEvent.ExtractionConflict? {
        if (intent.action != ACTION_RESOLVE_EXTRACTION_CONFLICT) return null
        val filePath = intent.getStringExtra(ServiceConstants.EXTRA_FILE_PATH) ?: return null
        return AppEvent.ExtractionConflict(
            filePath = filePath,
            password = intent.getStringExtra(ServiceConstants.EXTRA_PASSWORD),
            destinationPath = intent.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH),
            itemsToExtract = intent.getStringArrayListExtra(ServiceConstants.EXTRA_ITEMS_TO_EXTRACT),
            serviceType = intent.getStringExtra(EXTRA_CONFLICT_SERVICE_TYPE) ?: SERVICE_ARCHIVE,
            useAppNameDir = intent.getBooleanExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, false),
            createSubfolder = intent.getBooleanExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, true),
            bypassZipLimits = intent.getBooleanExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, false),
            conflictCount = intent.getIntExtra(EXTRA_CONFLICT_COUNT, 1),
            hasTypeMismatch = intent.getBooleanExtra(EXTRA_CONFLICT_HAS_MISMATCH, false),
            typeMismatchMessage = intent.getStringExtra(EXTRA_CONFLICT_MISMATCH_MSG),
            isTypeMismatchFailure = intent.getBooleanExtra(EXTRA_CONFLICT_IS_MISMATCH_FAIL, false)
        )
    }

    fun showConflictDialog(
        context: Context,
        fileOperationsDao: FileOperationsDao,
        event: AppEvent.ExtractionConflict,
        onRetryStarted: () -> Unit = {}
    ) {
        context.getSystemService(NotificationManager::class.java)?.cancel(CONFLICT_NOTIFICATION_ID)
        if (event.isTypeMismatchFailure) {
            val message = event.typeMismatchMessage
                ?: context.getString(R.string.extract_type_mismatch_message, "")
            MaterialAlertDialogBuilder(context, R.style.MaterialDialog)
                .setTitle(R.string.extract_type_mismatch_title)
                .setMessage(message)
                .setPositiveButton(R.string.rename_keep_both) { _, _ ->
                    restartWithPolicy(context, fileOperationsDao, event, ExtractConflictPolicy.KEEP_BOTH, onRetryStarted)
                }
                .setNeutralButton(R.string.conflict_skip) { _, _ ->
                    restartWithPolicy(context, fileOperationsDao, event, ExtractConflictPolicy.SKIP, onRetryStarted)
                }
                .setNegativeButton(R.string.cancel) { _, _ ->
                    cleanupInternalFileIfNeeded(context, event)
                }
                .setOnCancelListener {
                    cleanupInternalFileIfNeeded(context, event)
                }
                .show()
            return
        }

        val baseMessage = context.getString(R.string.extract_conflict_message, event.conflictCount)
        val message = if (event.hasTypeMismatch) {
            baseMessage + context.getString(R.string.extract_conflict_type_mismatch_note)
        } else {
            baseMessage
        }

        val options = arrayOf(
            context.getString(R.string.conflict_replace),
            context.getString(R.string.conflict_skip),
            context.getString(R.string.conflict_keep_both)
        )
        var selectedIndex = if (event.hasTypeMismatch) 2 else 0

        MaterialAlertDialogBuilder(context, R.style.MaterialDialog)
            .setTitle(R.string.extract_conflict_title)
            .setMessage(message)
            .setSingleChoiceItems(options, selectedIndex) { _, which ->
                selectedIndex = which
            }
            .setPositiveButton(R.string.ok) { _, _ ->
                val policy = when (selectedIndex) {
                    0 -> ExtractConflictPolicy.REPLACE
                    1 -> ExtractConflictPolicy.SKIP
                    else -> ExtractConflictPolicy.KEEP_BOTH
                }
                restartWithPolicy(context, fileOperationsDao, event, policy, onRetryStarted)
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                cleanupInternalFileIfNeeded(context, event)
            }
            .setOnCancelListener {
                cleanupInternalFileIfNeeded(context, event)
            }
            .show()
    }

    private fun cleanupInternalFileIfNeeded(context: Context, event: AppEvent.ExtractionConflict) {
        if (event.useAppNameDir) {
            FileUtils.deleteInternalFileIfNeeded(context, File(event.filePath))
        }
    }

    private fun restartWithPolicy(
        context: Context,
        fileOperationsDao: FileOperationsDao,
        event: AppEvent.ExtractionConflict,
        policy: ExtractConflictPolicy,
        onRetryStarted: () -> Unit
    ) {
        val taskId = OngoingTaskManager.startTaskWithId(
            TaskType.EXTRACTION,
            File(event.filePath).name,
            event.destinationPath
        )
        if (taskId == null) {
            Toast.makeText(context, R.string.another_task_in_progress, Toast.LENGTH_SHORT).show()
            cleanupInternalFileIfNeeded(context, event)
            return
        }
        onRetryStarted()
        val jobId = fileOperationsDao.addFilesForJob(listOf(event.filePath))
        val targetService = when (event.serviceType) {
            SERVICE_CS -> ExtractCsArchiveService::class.java
            SERVICE_RAR -> ExtractRarService::class.java
            SERVICE_MULTIPART_7Z -> ExtractMultipart7zService::class.java
            SERVICE_MULTIPART_ZIP -> ExtractMultipartZipService::class.java
            else -> ExtractArchiveService::class.java
        }
        val intent = Intent(context, targetService).apply {
            putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
            putExtra(ServiceConstants.EXTRA_PASSWORD, event.password)
            putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, event.destinationPath)
            putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, event.useAppNameDir)
            putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, event.createSubfolder)
            putExtra(ServiceConstants.EXTRA_CONFLICT_POLICY, policy.name)
            putExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, event.bypassZipLimits)
            putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            if (!event.itemsToExtract.isNullOrEmpty() && event.serviceType == SERVICE_ARCHIVE) {
                putStringArrayListExtra(ServiceConstants.EXTRA_ITEMS_TO_EXTRACT, event.itemsToExtract)
            }
        }
        ContextCompat.startForegroundService(context, intent)
    }
}
