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
import com.wirelessalien.zipxtract.constant.BroadcastConstants.EXTRACTION_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_EXTRACT_DIR_PATH
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.ArchiveOpenMultipartRarCallback
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.ExtractionConflictHelper
import com.wirelessalien.zipxtract.helper.ExtractionProgressReporter
import com.wirelessalien.zipxtract.helper.SevenZipExtractHelper
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import com.wirelessalien.zipxtract.model.DirectoryInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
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

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = 22
    }

    private var password: CharArray? = null
    private var extractionJob: Job? = null
    private var archiveFormat: ArchiveFormat? = null
    private var currentTaskId: Long? = null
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
                extractionJob?.cancel()
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                stopForegroundService()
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val jobId = intent?.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        val useAppNameDir = intent?.getBooleanExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, false) ?: false
        val createSubfolder = intent?.getBooleanExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, true) ?: true
        val conflictPolicy = ExtractConflictPolicy.fromString(intent?.getStringExtra(ServiceConstants.EXTRA_CONFLICT_POLICY))
        val password = intent?.getStringExtra(ServiceConstants.EXTRA_PASSWORD)
        val destinationPath = intent?.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)
        val taskIdExtra = intent?.getLongExtra(ServiceConstants.EXTRA_TASK_ID, -1L) ?: -1L
        currentTaskId = if (taskIdExtra > 0L) taskIdExtra else null
        progressReporter.reset()
        this.password = password?.toCharArray()

        if (jobId.isNullOrEmpty()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, createNotification(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, createNotification(0))
        }

        extractionJob = serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:ExtractRarWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToExtract = fileOperationsDao.getFileForJob(jobId)
                if (filesToExtract?.isEmpty() == true) {
                    fileOperationsDao.deleteFilesForJob(jobId)
                    return@launch
                }

                val modifiedFilePath = getModifiedFilePath(filesToExtract ?: "")
                extractArchive(modifiedFilePath, useAppNameDir, destinationPath, createSubfolder, conflictPolicy)
                fileOperationsDao.deleteFilesForJob(jobId)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    private fun getModifiedFilePath(filePath: String): String {
        return MultipartArchiveHelper.resolveFirstRarVolume(File(filePath)).path
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        extractionJob?.cancel()
        unregisterReceiver(cancelReceiver)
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
        val cancelPendingIntent = PendingIntent.getBroadcast(
            this,
            0,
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
        createSubfolder: Boolean = true,
        conflictPolicy: ExtractConflictPolicy = ExtractConflictPolicy.ASK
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

        val baseFileName = file.nameWithoutExtension
        val destinationDir = ExtractionSupport.resolveDestinationDir(parentDir, baseFileName, createSubfolder)

        try {
            val archiveOpenVolumeCallback = ArchiveOpenMultipartRarCallback(inputDir)
            val inStream: IInStream? = archiveOpenVolumeCallback.getStream(file.name)
            if (inStream != null) {
                val inArchive: IInArchive = SevenZip.openInArchive(archiveFormat, inStream, archiveOpenVolumeCallback)

                var conflictEmitted = false
                try {
                    destinationDir.mkdirs()
                    if (!createSubfolder && (conflictPolicy == ExtractConflictPolicy.ASK || conflictPolicy == ExtractConflictPolicy.REPLACE) && ExtractionSupport.hasExistingEntries(destinationDir)) {
                        val scan = ExtractionSupport.scanEntryConflicts(
                            destinationDir,
                            (0 until inArchive.numberOfItems).asSequence().mapNotNull { idx ->
                                if (SevenZipExtractHelper.isArchiveLink(inArchive, idx)) return@mapNotNull null
                                val rawPath = inArchive.getStringProperty(idx, PropID.PATH) ?: return@mapNotNull null
                                val isDir = java.lang.Boolean.TRUE == inArchive.getProperty(idx, PropID.IS_FOLDER)
                                rawPath to isDir
                            },
                            file.name
                        )
                        if (conflictPolicy == ExtractConflictPolicy.ASK && scan.conflictCount > 0) {
                            conflictEmitted = true
                            val event = AppEvent.ExtractionConflict(
                                filePath = filePath,
                                password = password?.let { String(it) },
                                destinationPath = destinationPath,
                                itemsToExtract = null,
                                serviceType = ExtractionConflictHelper.SERVICE_RAR,
                                useAppNameDir = useAppNameDir,
                                createSubfolder = createSubfolder,
                                bypassZipLimits = false,
                                conflictCount = scan.conflictCount,
                                hasTypeMismatch = scan.hasTypeMismatch,
                                taskId = currentTaskId
                            )
                            ExtractionConflictHelper.showConflictNotification(this, event)
                            EventBus.emit(event)
                            return
                        } else if (conflictPolicy == ExtractConflictPolicy.REPLACE && scan.hasTypeMismatch) {
                            conflictEmitted = true
                            val event = AppEvent.ExtractionConflict(
                                filePath = filePath,
                                password = password?.let { String(it) },
                                destinationPath = destinationPath,
                                itemsToExtract = null,
                                serviceType = ExtractionConflictHelper.SERVICE_RAR,
                                useAppNameDir = useAppNameDir,
                                createSubfolder = createSubfolder,
                                bypassZipLimits = false,
                                conflictCount = 1,
                                hasTypeMismatch = true,
                                typeMismatchMessage = getString(R.string.extract_type_mismatch_message, scan.firstMismatchPath ?: ""),
                                isTypeMismatchFailure = true,
                                taskId = currentTaskId
                            )
                            ExtractionConflictHelper.showConflictNotification(this, event)
                            EventBus.emit(event)
                            return
                        }
                    }
                    val extractCallback = ExtractCallback(inArchive, destinationDir, file.name, createSubfolder, conflictPolicy)
                    inArchive.extract(null, false, extractCallback)

                    if (extractCallback.hasError) {
                        // Error already handled in callback
                        ExtractionSupport.discard(destinationDir, createSubfolder)
                    } else {
                        FileUtils.setLastModifiedTime(extractCallback.directories)
                        scanForNewFiles(destinationDir)
                        showCompletionNotification(destinationDir)
                        EventBus.emit(AppEvent.ExtractionComplete(destinationDir.path, currentTaskId))
                    }
                } catch (e: SevenZipException) {
                    ExtractionSupport.discard(destinationDir, createSubfolder)
                    val mismatch = ExtractionSupport.typeMismatchOf(e)
                    if (mismatch != null) {
                        conflictEmitted = true
                        val event = AppEvent.ExtractionConflict(
                            filePath = filePath,
                            password = password?.let { String(it) },
                            destinationPath = destinationPath,
                            itemsToExtract = null,
                            serviceType = ExtractionConflictHelper.SERVICE_RAR,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            bypassZipLimits = false,
                            conflictCount = 1,
                            hasTypeMismatch = true,
                            typeMismatchMessage = getString(R.string.extract_type_mismatch_message, mismatch.entryPath),
                            isTypeMismatchFailure = true,
                            taskId = currentTaskId
                        )
                        ExtractionConflictHelper.showConflictNotification(this, event)
                        EventBus.emit(event)
                    } else if (ExtractionSupport.isCancelled(e) || extractionJob?.isActive == false) {
                        EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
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
                    inArchive.close()
                    archiveOpenVolumeCallback.close()
                    if (useAppNameDir && !conflictEmitted) {
                        FileUtils.deleteInternalFileIfNeeded(this, file)
                    }
                }
            }
        } catch (e: SevenZipException) {
            ExtractionSupport.discard(destinationDir, createSubfolder)
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        } catch (e: IOException) {
            ExtractionSupport.discard(destinationDir, createSubfolder)
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        }
    }

    private inner class ExtractCallback(
        private val inArchive: IInArchive,
        private val dstDir: File,
        private val archiveName: String,
        private val createSubfolder: Boolean = true,
        private val conflictPolicy: ExtractConflictPolicy = ExtractConflictPolicy.ASK
    ) : IArchiveExtractCallback, ICryptoGetTextPassword {
        private val renamedDirs = mutableMapOf<String, String>()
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

        private fun cleanupCurrentFile() {
            try {
                val file = currentUnpackedFile
                if (file != null && file.exists() && file.isFile) {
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

            val baseTarget = SevenZipExtractHelper.resolveTargetFile(
                rawPath = rawPath,
                isDir = isDir,
                dstDir = dstDir,
                dstDirCanonicalPath = dstDirCanonicalPath,
                archiveName = archiveName
            )
            val targetFile = if (!createSubfolder) {
                val relPath = baseTarget.relativeTo(dstDir).path.replace('\\', '/')
                ExtractionSupport.resolveEntryTarget(dstDir, relPath, isDir, conflictPolicy, renamedDirs)
                    ?: return ISequentialOutStream { data -> data.size }
            } else {
                baseTarget
            }
            this.currentUnpackedFile = targetFile

            if (isDir) {
                targetFile.mkdirs()
                val modTime = (inArchive.getProperty(p0, PropID.LAST_MODIFICATION_TIME) as? Date)?.time
                val lastModified = if (modTime != null && modTime > 0) modTime else System.currentTimeMillis()
                directories.add(DirectoryInfo(targetFile.path, lastModified))
            } else {
                try {
                    val parentDir = targetFile.parentFile
                    if (parentDir != null && !parentDir.exists()) {
                        parentDir.mkdirs()
                    }
                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                    targetFile.createNewFile()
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
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)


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
        stopForeground(STOP_FOREGROUND_REMOVE)
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.cancel(NOTIFICATION_ID)
    }

    private fun scanForNewFiles(directory: File) {
        val files = directory.listFiles()
        if (files != null) {
            val paths = files.map { it.absolutePath }
            FileUtils.scanFiles(this, paths)
        }
    }
}