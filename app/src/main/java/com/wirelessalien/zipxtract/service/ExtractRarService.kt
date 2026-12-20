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

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.pm.ServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.activity.MainActivity
import com.wirelessalien.zipxtract.constant.BroadcastConstants.ACTION_CANCEL_OPERATION
import com.wirelessalien.zipxtract.constant.BroadcastConstants.EXTRA_TARGET_NOTIFICATION_ID
import com.wirelessalien.zipxtract.constant.BroadcastConstants.EXTRACTION_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_EXTRACT_DIR_PATH
import com.wirelessalien.zipxtract.constant.NotificationIds
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.ArchiveOpenMultipartRarCallback
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.ExtractionConflictAction
import com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
import com.wirelessalien.zipxtract.helper.ExtractionConflictDecision
import com.wirelessalien.zipxtract.helper.ExtractionConflictState
import com.wirelessalien.zipxtract.helper.ExtractionGuard
import com.wirelessalien.zipxtract.helper.ExtractionProgressReporter
import com.wirelessalien.zipxtract.helper.SevenZipExtractHelper
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import com.wirelessalien.zipxtract.helper.OngoingTaskManager
import com.wirelessalien.zipxtract.helper.TaskType
import com.wirelessalien.zipxtract.helper.ZipLimitExceededException
import com.wirelessalien.zipxtract.helper.ZipSecurityHelper
import com.wirelessalien.zipxtract.model.DirectoryInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.sf.sevenzipjbinding.ArchiveFormat
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.IInStream
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Date

class ExtractRarService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("ExtractRarService", "Unhandled coroutine exception", throwable)
    })

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = NotificationIds.EXTRACT_RAR_BASE
    }

    private val jobLock = Any()
    @Volatile
    private var extractionJob: Job? = null
    private var archiveFormat: ArchiveFormat? = null
    @Volatile
    private var currentTaskId: Long? = null
    @Volatile
    private var conflictTaskId: Long = 0L
    @Volatile
    private var isForeground = false
    private val progressReporter = ExtractionProgressReporter(
        onNotify = { progress ->
            val notification = createNotification(progress)
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID, notification)
        },
        onEmit = { progress, currentFile ->
            EventBus.emit(AppEvent.ExtractionProgress(progress, currentTaskId, currentFile))
        }
    )

    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CANCEL_OPERATION) {
                val targetId = intent.getIntExtra(EXTRA_TARGET_NOTIFICATION_ID, -1)
                if (targetId != -1 && targetId != NOTIFICATION_ID) return
                if (conflictTaskId != 0L) {
                    ExtractionConflictBridge.cancelPendingForTask(conflictTaskId)
                }
                extractionJob?.cancel()
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        fileOperationsDao = FileOperationsDao(this)
        createNotificationChannel()
        ContextCompat.registerReceiver(this, cancelReceiver, IntentFilter(ACTION_CANCEL_OPERATION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, createNotification(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, createNotification(0))
            }
            isForeground = true
            true
        } catch (e: Exception) {
            val isNotAllowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            if (isNotAllowed || e is SecurityException) {
                android.util.Log.w("ExtractRarService", "Failed to start foreground service", e)
                isForeground = false
                false
            } else {
                throw e
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val jobId = intent?.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        synchronized(jobLock) {
            if (extractionJob?.isCompleted == false) {
                if (!isForeground) {
                    startForegroundCompat()
                }
                if (!jobId.isNullOrEmpty()) {
                    serviceScope.launch {
                        try {
                            fileOperationsDao.deleteFilesForJob(jobId)
                        } catch (_: Exception) {
                        }
                    }
                }
                return START_NOT_STICKY
            }
        }
        val directFilePath = intent?.getStringExtra(ServiceConstants.EXTRA_FILE_PATH)
        val useAppNameDir = intent?.getBooleanExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, false) ?: false
        val passwordToken = intent?.getStringExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN)
        val destinationPath = intent?.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)
        val bypassZipLimits = intent?.getBooleanExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, false) ?: false
        val createSubfolder = intent?.getBooleanExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, true) ?: true
        val taskIdExtra = intent?.getLongExtra(ServiceConstants.EXTRA_TASK_ID, -1L) ?: -1L
        var resolvedTaskId: Long? = if (taskIdExtra > 0L) taskIdExtra else null

        if (jobId.isNullOrEmpty() && directFilePath.isNullOrEmpty()) {
            if (startForegroundCompat()) {
                stopForegroundService()
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (resolvedTaskId == null && bypassZipLimits && !directFilePath.isNullOrEmpty()) {
            val retryTaskId = OngoingTaskManager.startTaskWithId(
                TaskType.EXTRACTION,
                File(directFilePath).name,
                destinationPath
            )
            if (retryTaskId == null) {
                if (startForegroundCompat()) {
                    stopForegroundService()
                }
                stopSelf(startId)
                return START_NOT_STICKY
            }
            resolvedTaskId = retryTaskId
        }

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.cancel(NOTIFICATION_ID + 2)

        val rawPassword = if (!passwordToken.isNullOrBlank()) {
            PendingRetryPasswordStore.consume(passwordToken) ?: run {
                val errorMsg = getString(R.string.general_error_msg)
                if (startForegroundCompat()) {
                    showErrorNotification(errorMsg)
                    EventBus.emit(AppEvent.ExtractionError(errorMsg, resolvedTaskId))
                    stopForegroundService()
                } else {
                    EventBus.emit(AppEvent.ExtractionError(errorMsg, resolvedTaskId))
                }
                stopSelf(startId)
                return START_NOT_STICKY
            }
        } else {
            null
        }
        val localPassword = rawPassword?.toCharArray()

        currentTaskId = resolvedTaskId
        conflictTaskId = ExtractionConflictBridge.resolveConflictTaskId(resolvedTaskId)
        progressReporter.reset()
        if (!startForegroundCompat()) {
            localPassword?.fill('\u0000')
            EventBus.emit(AppEvent.ExtractionError(getString(R.string.fgs_start_not_allowed), resolvedTaskId))
            stopSelf(startId)
            return START_NOT_STICKY
        }

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:ExtractRarWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToExtract = if (!jobId.isNullOrEmpty()) {
                    fileOperationsDao.getFileForJob(jobId)
                } else {
                    directFilePath
                }
                if (filesToExtract.isNullOrEmpty()) {
                    EventBus.emit(AppEvent.ExtractionError(getString(R.string.no_file_selected), resolvedTaskId))
                    return@launch
                }

                val modifiedFilePath = getModifiedFilePath(filesToExtract)
                extractArchive(modifiedFilePath, useAppNameDir, destinationPath, bypassZipLimits, createSubfolder, localPassword)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("ExtractRarService", "Error extracting rar archive", e)
                val msg = e.message ?: getString(R.string.general_error_msg)
                showErrorNotification(msg)
                EventBus.emit(AppEvent.ExtractionError(msg, resolvedTaskId))
            } finally {
                localPassword?.fill('\u0000')
                if (!jobId.isNullOrEmpty()) {
                    try {
                        fileOperationsDao.deleteFilesForJob(jobId)
                    } catch (_: Exception) {
                    }
                }
                if (wakeLock.isHeld) wakeLock.release()
                val shouldStop = synchronized(jobLock) {
                    if (extractionJob === launchedJob) {
                        extractionJob = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldStop) {
                    stopForegroundService()
                    stopSelf(startId)
                }
            }
        }
        synchronized(jobLock) {
            extractionJob = launchedJob
        }
        launchedJob.start()

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        if (conflictTaskId != 0L) {
            ExtractionConflictBridge.cancelPendingForTask(conflictTaskId)
        }
        extractionJob?.cancel()
        serviceScope.coroutineContext.cancelChildren()
        EventBus.emit(AppEvent.ExtractionError(getString(R.string.general_error_msg), currentTaskId))
        stopForegroundService()
        stopSelf()
    }

    private fun getModifiedFilePath(filePath: String): String {
        return MultipartArchiveHelper.resolveFirstRarVolume(File(filePath)).path
    }

    override fun onDestroy() {
        super.onDestroy()
        if (conflictTaskId != 0L) {
            ExtractionConflictBridge.cancelPendingForTask(conflictTaskId)
        }
        if (extractionJob?.isActive == true) {
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
        }
        serviceScope.cancel()
        extractionJob?.cancel()
        try {
            unregisterReceiver(cancelReceiver)
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                EXTRACTION_NOTIFICATION_CHANNEL_ID,
                getString(R.string.extract_archive_notification_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(progress: Int): Notification {
        val cancelIntent = Intent(ACTION_CANCEL_OPERATION)
            .setPackage(packageName)
            .putExtra(EXTRA_TARGET_NOTIFICATION_ID, NOTIFICATION_ID)
        val cancelPendingIntent = PendingIntent.getBroadcast(
            this,
            NOTIFICATION_ID,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, EXTRACTION_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.extraction_ongoing))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setProgress(100, progress, progress == 0)
            .setOngoing(true)
            .addAction(R.drawable.ic_close, getString(R.string.cancel), cancelPendingIntent)

        return builder.build()
    }

    private fun extractArchive(
        filePath: String,
        useAppNameDir: Boolean,
        destinationPath: String?,
        bypassZipLimits: Boolean = false,
        createSubfolder: Boolean = true,
        password: CharArray? = null
    ) {

        if (filePath.isEmpty()) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        val file = File(filePath)
        val inputDir = file.parentFile ?: File(Environment.getExternalStorageDirectory().absolutePath)
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        val extractPath = sharedPreferences.getString(PREFERENCE_EXTRACT_DIR_PATH, null)
        val parentDir: File

        if (!destinationPath.isNullOrBlank()) {
            parentDir = File(destinationPath)
        } else if (!extractPath.isNullOrEmpty()) {
            parentDir = if (File(extractPath).isAbsolute) {
                File(extractPath)
            } else {
                File(Environment.getExternalStorageDirectory(), extractPath)
            }
            if (!parentDir.exists()) {
                parentDir.mkdirs()
            }
        } else {
            parentDir = if (useAppNameDir) {
                val rootDir = File(Environment.getExternalStorageDirectory().absolutePath)
                File(rootDir, getString(R.string.app_name)).apply {
                    if (!exists()) {
                        mkdirs()
                    }
                }
            } else {
                val isInternalDir = file.absolutePath.startsWith(filesDir.absolutePath)
                if (isInternalDir) {
                    Environment.getExternalStorageDirectory()
                } else {
                    file.parentFile ?: File(Environment.getExternalStorageDirectory().absolutePath)
                }
            }
        }

        if (!ExtractionSupport.isWritableDirectory(parentDir) || FileUtils.isInsideDataDir(this, parentDir)) {
            val errorMessage = getString(R.string.destination_not_writable)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        val resolvedDest = ExtractionSupport.resolveExtractionDestination(parentDir, file, createSubfolder)
        val destinationDir = resolvedDest.outputDir
        val protectedSourcePaths = MultipartArchiveHelper.resolveProtectedSourcePaths(file)
        val session = TrackedExtractionSession(
            destinationDir = destinationDir,
            isSharedParent = !resolvedDest.isSubfolderCreated,
            protectedSourcePaths = protectedSourcePaths
        )
        val conflictState = ExtractionConflictState(
            createSubfolder = resolvedDest.isSubfolderCreated,
            protectedSourcePaths = protectedSourcePaths
        ) { entryName, targetFile, isDirectory, isProtected ->
            ExtractionConflictBridge.awaitResolution(
                context = this@ExtractRarService,
                taskId = conflictTaskId,
                entryName = entryName,
                targetFile = targetFile,
                isDirectory = isDirectory,
                isProtectedSource = isProtected
            )
        }

        var limitExceeded = false
        try {
            val guard = ExtractionGuard(
                totalInputBytes = ZipSecurityHelper.computeInputSize(file),
                initialAvailableBytes = ZipSecurityHelper.getAvailableBytes(destinationDir),
                bypassLimits = bypassZipLimits,
                destinationDir = destinationDir
            )
            val archiveOpenVolumeCallback = ArchiveOpenMultipartRarCallback(inputDir) { password }
            var inArchive: IInArchive? = null
            try {
                val inStream: IInStream? = archiveOpenVolumeCallback.getStream(file.name)
                if (inStream == null) {
                    session.discardOnFailure()
                    val errorMessage = getString(R.string.general_error_msg)
                    showErrorNotification(errorMessage)
                    EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                    return
                }
                inArchive = SevenZip.openInArchive(archiveFormat, inStream, archiveOpenVolumeCallback)

                val extractCallback = ExtractCallback(
                    inArchive,
                    destinationDir,
                    file.name,
                    session,
                    conflictState,
                    protectedSourcePaths,
                    guard,
                    password
                )
                try {
                    inArchive.extract(null, false, extractCallback)

                    if (extractCallback.hasError) {
                        // Error already handled in callback
                        session.discardOnFailure()
                    } else {
                        FileUtils.setLastModifiedTime(extractCallback.directories)
                        scanForNewFiles(destinationDir)
                        showCompletionNotification(destinationDir)
                        EventBus.emit(AppEvent.ExtractionComplete(destinationDir.path, currentTaskId))
                    }
                } catch (e: SevenZipException) {
                    extractCallback.closeStream()
                    session.discardOnFailure()
                    val limitError = ZipSecurityHelper.findLimitExceeded(e)
                    if (limitError != null) {
                        limitExceeded = true
                        val errorMessage = limitError.message ?: getString(R.string.general_error_msg)
                        val event = AppEvent.ExtractionLimitExceeded(
                            errorMessage = errorMessage,
                            filePath = filePath,
                            passwordToken = password?.takeIf { it.isNotEmpty() }?.let { PendingRetryPasswordStore.store(String(it)) },
                            destinationPath = destinationPath,
                            itemsToExtract = null,
                            isMultipartZip = false,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            taskId = currentTaskId,
                            targetServiceClass = ExtractRarService::class.java
                        )
                        showLimitExceededNotification(event, password?.let { String(it) })
                        EventBus.emit(event)
                    } else if (ExtractionSupport.isCancelled(e) || extractionJob?.isActive == false) {
                        EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                        stopForegroundService()
                    } else if (ExtractionSupport.failureOf(e) == ExtractFailure.WRONG_PASSWORD) {
                        showErrorNotification(getString(R.string.wrong_password))
                        EventBus.emit(AppEvent.ExtractionError(getString(R.string.wrong_password), currentTaskId))
                    } else if (ExtractionSupport.failureOf(e) == ExtractFailure.DAMAGED) {
                        showErrorNotification(getString(R.string.archive_damaged))
                        EventBus.emit(AppEvent.ExtractionError(getString(R.string.archive_damaged), currentTaskId))
                    } else {
                        e.printStackTrace()
                        showErrorNotification(e.message ?: getString(R.string.general_error_msg))
                        EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
                    }
                } finally {
                    extractCallback.closeStream()
                }
            } finally {
                try { inArchive?.close() } catch (_: Exception) {}
                try { archiveOpenVolumeCallback.close() } catch (_: Exception) {}
                if (!limitExceeded) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
            }
        } catch (e: SevenZipException) {
            session.discardOnFailure()
            e.printStackTrace()
            val errorMsg = when (ExtractionSupport.failureOf(e)) {
                ExtractFailure.WRONG_PASSWORD -> getString(R.string.wrong_password)
                ExtractFailure.DAMAGED -> getString(R.string.archive_damaged)
                else -> e.message ?: if (password == null || password.isEmpty()) {
                    getString(R.string.archive_open_failed_encrypted)
                } else {
                    getString(R.string.general_error_msg)
                }
            }
            showErrorNotification(errorMsg)
            EventBus.emit(AppEvent.ExtractionError(errorMsg, currentTaskId))
        } catch (e: IOException) {
            session.discardOnFailure()
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        }
    }

    private inner class ExtractCallback(
        private val inArchive: IInArchive,
        private val dstDir: File,
        private val archiveName: String,
        private val session: TrackedExtractionSession,
        private val conflictState: ExtractionConflictState,
        private val protectedSourcePaths: Set<String>,
        private val guard: ExtractionGuard? = null,
        private val password: CharArray? = null
    ) : IArchiveExtractCallback, ICryptoGetTextPassword {
        private var uos: BufferedOutputStream? = null
        private var totalSize: Long = 0
        private var extractedSize: Long = 0
        private var currentFileIndex: Int = -1
        private var currentUnpackedFile: File? = null
        private var currentItemFailed: Boolean = false
        private var currentEncrypted = false
        val directories = mutableListOf<DirectoryInfo>()
        private val dstDirCanonicalPath: String
        var hasError = false

        init {
            totalSize = 0L
            dstDirCanonicalPath = dstDir.canonicalPath
        }

        private var errorBroadcasted = false

        override fun setOperationResult(p0: ExtractOperationResult?) {
            try {
                uos?.close()
            } catch (e: IOException) {
                currentItemFailed = true
                hasError = true
            } finally {
                uos = null
            }

            when (p0) {
                ExtractOperationResult.WRONG_PASSWORD, ExtractOperationResult.DATAERROR, ExtractOperationResult.CRCERROR, ExtractOperationResult.UNAVAILABLE, ExtractOperationResult.HEADERS_ERROR, ExtractOperationResult.UNEXPECTED_END -> {
                    // Stop at the first failed item so that no further garbage is written. The catch block deletes the output.
                    hasError = true
                    cleanupCurrentFile()
                    val failure = ExtractionSupport.classify(p0, currentEncrypted) ?: ExtractFailure.DAMAGED
                    throw ExtractionSupport.exceptionFor(failure)
                }
                ExtractOperationResult.UNSUPPORTEDMETHOD, ExtractOperationResult.UNKNOWN_OPERATION_RESULT -> {
                    hasError = true
                    cleanupCurrentFile()
                    if (!errorBroadcasted) {
                        showErrorNotification(getString(R.string.general_error_msg))
                        EventBus.emit(AppEvent.ExtractionError(getString(R.string.general_error_msg), currentTaskId))
                        errorBroadcasted = true
                    }
                }
                ExtractOperationResult.OK -> {
                    if (currentItemFailed) {
                        hasError = true
                        cleanupCurrentFile()
                        if (!errorBroadcasted) {
                            showErrorNotification(getString(R.string.general_error_msg))
                            EventBus.emit(AppEvent.ExtractionError(getString(R.string.general_error_msg), currentTaskId))
                            errorBroadcasted = true
                        }
                    } else {
                        val file = this.currentUnpackedFile
                        if (file != null && file.exists() && this.currentFileIndex >= 0) {
                            try {
                                val modTime = inArchive.getProperty(
                                    this.currentFileIndex,
                                    PropID.LAST_MODIFICATION_TIME
                                ) as? Date
                                if (modTime != null && modTime.time > 0) {
                                    file.setLastModified(modTime.time)
                                }
                            } catch (e: Exception) {
                                // Ignore timestamp setting failure
                            }
                        }
                        extractedSize++
                    }
                    this.currentUnpackedFile = null
                    this.currentFileIndex = -1
                }
                else -> {
                    hasError = true
                    cleanupCurrentFile()
                    if (!errorBroadcasted) {
                        showErrorNotification(getString(R.string.general_error_msg))
                        EventBus.emit(AppEvent.ExtractionError(getString(R.string.general_error_msg), currentTaskId))
                        errorBroadcasted = true
                    }
                }
            }
        }

        fun closeStream() {
            try {
                uos?.flush()
                uos?.close()
            } catch (_: IOException) {
            } finally {
                uos = null
            }
        }

        private fun cleanupCurrentFile() {
            try {
                val file = currentUnpackedFile
                if (file != null && file.exists() && file.isFile &&
                    !MultipartArchiveHelper.isProtectedSourceFile(file, protectedSourcePaths)
                ) {
                    file.delete()
                }
            } catch (e: Exception) {
                // Ignore delete error
            } finally {
                currentUnpackedFile = null
                currentFileIndex = -1
            }
        }

        override fun getStream(p0: Int, p1: ExtractAskMode?): ISequentialOutStream {
            this.currentFileIndex = p0
            this.currentItemFailed = false
            this.currentEncrypted = inArchive.getProperty(p0, PropID.ENCRYPTED) == true

            if (p1 != null && p1 != ExtractAskMode.EXTRACT) {
                return ISequentialOutStream { data -> data.size }
            }

            if (SevenZipExtractHelper.isArchiveLink(inArchive, p0)) {
                return ISequentialOutStream { data -> data.size }
            }

            val rawPath: String? = inArchive.getStringProperty(p0, PropID.PATH)
            val isDir: Boolean = java.lang.Boolean.TRUE == inArchive.getProperty(p0, PropID.IS_FOLDER)
            progressReporter.onFileStarted(rawPath)

            val sanitized = FileUtils.sanitizeRelativePath(rawPath ?: "").let {
                if (it.isEmpty() && !isDir) FileUtils.fallbackArchiveEntryName(archiveName) else it
            }
            val targetFile = runBlocking {
                conflictState.resolveTarget(
                    destinationDir = dstDir,
                    destinationCanonical = dstDirCanonicalPath,
                    relativePath = sanitized,
                    isDirectory = isDir,
                    session = session
                )
            }
            if (targetFile == null) {
                this.currentUnpackedFile = null
                return ISequentialOutStream { data -> data.size }
            }
            guard?.onEntryStarted()
            this.currentUnpackedFile = targetFile

            if (isDir) {
                val modTime = (inArchive.getProperty(p0, PropID.LAST_MODIFICATION_TIME) as? Date)?.time
                val lastModified = if (modTime != null && modTime > 0) modTime else System.currentTimeMillis()
                directories.add(DirectoryInfo(targetFile.path, lastModified))
            } else {
                try {
                    val existedBefore = targetFile.exists()
                    if (!existedBefore) {
                        session.recordCreatedFile(targetFile)
                    }
                    targetFile.createNewFile()
                    closeStream()
                    uos = BufferedOutputStream(FileOutputStream(targetFile), 64 * 1024)
                } catch (e: IOException) {
                    currentItemFailed = true
                    hasError = true
                    throw SevenZipException("Failed to create file: ${targetFile.path}", e)
                }
            }

            return ISequentialOutStream { data: ByteArray ->
                if (!isDir) {
                    val out = uos ?: throw SevenZipException("OutputStream was not initialized for file: ${targetFile.path}")
                    try {
                        out.write(data)
                        guard?.onBytesWritten(data.size)
                    } catch (e: IOException) {
                        currentItemFailed = true
                        hasError = true
                        throw SevenZipException("Failed to write to file: ${targetFile.path}", e)
                    }
                }
                data.size
            }
        }

        override fun prepareOperation(p0: ExtractAskMode?) {}
        private var lastProgress = -1

        override fun setCompleted(complete: Long) {
            if (extractionJob?.isActive == false) {
                throw ExtractionCancelledException()
            }
            if (hasError) return
            val progress = if (totalSize > 0) ((complete.toDouble() / totalSize) * 100).toInt().coerceIn(0, 100) else 0
            if (progress > lastProgress) {
                lastProgress = progress
                updateProgress(progress)
            }
        }

        override fun setTotal(p0: Long) {
            totalSize = p0
        }

        override fun cryptoGetTextPassword(): String {
            return String(password ?: CharArray(0))
        }
    }

    private fun updateProgress(progress: Int) {
        progressReporter.onProgress(progress)
    }

    private fun showCompletionNotification(destination: File) {
        stopForegroundService()

        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_DIRECTORY
            putExtra(MainActivity.EXTRA_DIRECTORY_PATH, destination.absolutePath)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            MainActivity.attachInternalNonce(this@ExtractRarService, this)
        }
        val pendingIntent = PendingIntent.getActivity(this, NOTIFICATION_ID + 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)


        val notification = NotificationCompat.Builder(this, EXTRACTION_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.extraction_completed))
            .setContentText(destination.name)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${destination.name} - ${destination.path}"))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID + 1, notification)
    }

    private fun showLimitExceededNotification(event: AppEvent.ExtractionLimitExceeded, password: String?) {
        stopForegroundService()
        val passwordToken = password?.takeIf { it.isNotEmpty() }?.let { PendingRetryPasswordStore.store(it) }
        val retryIntent = Intent(this, ExtractRarService::class.java).apply {
            putExtra(ServiceConstants.EXTRA_FILE_PATH, event.filePath)
            if (passwordToken != null) {
                putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, passwordToken)
            }
            putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, event.destinationPath)
            putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, event.useAppNameDir)
            putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, event.createSubfolder)
            putExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, true)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val retryPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 103, retryIntent, flags)
        } else {
            PendingIntent.getService(this, 103, retryIntent, flags)
        }

        val notification = NotificationCompat.Builder(this, EXTRACTION_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.zip_limit_exceeded_title))
            .setContentText(event.errorMessage)
            .setStyle(NotificationCompat.BigTextStyle().bigText(event.errorMessage))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .addAction(0, getString(R.string.extract_anyway), retryPendingIntent)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID + 2, notification)
    }

    private fun showErrorNotification(error: String) {
        stopForegroundService()
        val notification = NotificationCompat.Builder(this, EXTRACTION_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.error))
            .setContentText(error)
            .setStyle(NotificationCompat.BigTextStyle().bigText(error))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID + 2, notification)
    }

    private fun stopForegroundService() {
        synchronized(this) {
            if (!isForeground) return
            isForeground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.cancel(NOTIFICATION_ID)
        }
    }

    private fun scanForNewFiles(directory: File) {
        val files = directory.listFiles()
        if (files != null) {
            val paths = files.map { it.absolutePath }
            FileUtils.scanFiles(this, paths)
        }
    }
}