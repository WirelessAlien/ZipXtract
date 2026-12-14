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
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.ExtractionConflictHelper
import com.wirelessalien.zipxtract.helper.ExtractionProgressReporter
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.progress.ProgressMonitor
import java.io.File

class ExtractMultipartZipService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = 21
    }

    private var extractionJob: Job? = null
    private var progressMonitor: ProgressMonitor? = null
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
                progressMonitor?.isCancelAllTasks = true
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
        val directFilePath = intent?.getStringExtra(ServiceConstants.EXTRA_FILE_PATH)
        val password = intent?.getStringExtra(ServiceConstants.EXTRA_PASSWORD)
        val destinationPath = intent?.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)
        val bypassZipLimits = intent?.getBooleanExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, false) ?: false
        val createSubfolder = intent?.getBooleanExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, true) ?: true
        val conflictPolicy = ExtractConflictPolicy.fromString(intent?.getStringExtra(ServiceConstants.EXTRA_CONFLICT_POLICY))
        val taskIdExtra = intent?.getLongExtra(ServiceConstants.EXTRA_TASK_ID, -1L) ?: -1L
        var resolvedTaskId: Long? = if (taskIdExtra > 0L) taskIdExtra else null

        if (jobId.isNullOrEmpty() && directFilePath.isNullOrEmpty()) {
            if (extractionJob?.isActive != true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(NOTIFICATION_ID, createNotification(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIFICATION_ID, createNotification(0))
                }
                stopForegroundService()
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        if (resolvedTaskId == null && bypassZipLimits && !directFilePath.isNullOrEmpty()) {
            val retryTaskId = OngoingTaskManager.startTaskWithId(
                TaskType.EXTRACTION,
                File(directFilePath).name,
                destinationPath
            )
            if (retryTaskId == null) {
                if (extractionJob?.isActive != true) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        startForeground(NOTIFICATION_ID, createNotification(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    } else {
                        startForeground(NOTIFICATION_ID, createNotification(0))
                    }
                    stopForegroundService()
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            resolvedTaskId = retryTaskId
        }

        currentTaskId = resolvedTaskId
        progressReporter.reset()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.cancel(NOTIFICATION_ID + 2)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, createNotification(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, createNotification(0))
        }

        extractionJob = serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:ExtractMultipartZipWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val fileToExtract = if (!jobId.isNullOrEmpty()) {
                    val filesToExtract = fileOperationsDao.getFileForJob(jobId)
                    if (filesToExtract?.isEmpty() == true) {
                        fileOperationsDao.deleteFilesForJob(jobId)
                        return@launch
                    }
                    filesToExtract ?: ""
                } else {
                    directFilePath!!
                }
                extractArchive(fileToExtract, password, destinationPath, bypassZipLimits, createSubfolder, conflictPolicy)
                if (!jobId.isNullOrEmpty()) {
                    fileOperationsDao.deleteFilesForJob(jobId)
                }
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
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

    private suspend fun extractArchive(
        filePath: String,
        password: String?,
        destinationPath: String?,
        bypassZipLimits: Boolean = false,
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
        // Destination directory of this run. It did not exist before, so it is safe to delete on cancel or error.
        var createdDir: File? = null
        var completed = false

        try {

            val firstPartFile = MultipartArchiveHelper.resolveFirstZipVolume(file)

            val zipFile = ZipFile(firstPartFile)
            zipFile.isRunInThread = true

            if (!password.isNullOrEmpty()) {
                zipFile.setPassword(password.toCharArray())
            }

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
                val isInternalDir = file.absolutePath.startsWith(filesDir.absolutePath)
                if (isInternalDir) {
                    parentDir = Environment.getExternalStorageDirectory()
                } else {
                    parentDir = file.parentFile ?: File(Environment.getExternalStorageDirectory().absolutePath)
                }
            }

            val extractDir = ExtractionSupport.resolveDestinationDir(parentDir, file.nameWithoutExtension, createSubfolder)

            val fileHeaders = zipFile.fileHeaders
            if (!createSubfolder && ExtractionSupport.hasExistingEntries(extractDir)) {
                val scan = ExtractionSupport.scanEntryConflicts(
                    extractDir,
                    fileHeaders.asSequence().map { it.fileName to it.isDirectory }
                )
                if (conflictPolicy == ExtractConflictPolicy.ASK && scan.conflictCount > 0) {
                    completed = true
                    val event = AppEvent.ExtractionConflict(
                        filePath = filePath,
                        password = password,
                        destinationPath = destinationPath,
                        itemsToExtract = null,
                        serviceType = ExtractionConflictHelper.SERVICE_MULTIPART_ZIP,
                        useAppNameDir = false,
                        createSubfolder = createSubfolder,
                        bypassZipLimits = bypassZipLimits,
                        conflictCount = scan.conflictCount,
                        hasTypeMismatch = scan.hasTypeMismatch,
                        taskId = currentTaskId
                    )
                    ExtractionConflictHelper.showConflictNotification(this, event)
                    EventBus.emit(event)
                    stopForegroundService()
                    return
                } else if (conflictPolicy == ExtractConflictPolicy.REPLACE && scan.hasTypeMismatch) {
                    completed = true
                    val event = AppEvent.ExtractionConflict(
                        filePath = filePath,
                        password = password,
                        destinationPath = destinationPath,
                        itemsToExtract = null,
                        serviceType = ExtractionConflictHelper.SERVICE_MULTIPART_ZIP,
                        useAppNameDir = false,
                        createSubfolder = createSubfolder,
                        bypassZipLimits = bypassZipLimits,
                        conflictCount = 1,
                        hasTypeMismatch = true,
                        typeMismatchMessage = getString(R.string.extract_type_mismatch_message, scan.firstMismatchPath ?: ""),
                        isTypeMismatchFailure = true,
                        taskId = currentTaskId
                    )
                    ExtractionConflictHelper.showConflictNotification(this, event)
                    EventBus.emit(event)
                    stopForegroundService()
                    return
                }
            }
            ZipSecurityHelper.validateZipEntries(fileHeaders, extractDir, bypassLimits = bypassZipLimits)
            extractDir.mkdirs()
            createdDir = extractDir
            val unzipParameters = ZipSecurityHelper.createSafeUnzipParameters()
            val initialAvailableBytes = ZipSecurityHelper.getAvailableBytes(extractDir)

            progressMonitor = zipFile.progressMonitor
            val directories = mutableListOf<DirectoryInfo>()
            val canonicalExtractPath = extractDir.canonicalPath
            val destDirPath = canonicalExtractPath + if (canonicalExtractPath.endsWith(File.separator)) "" else File.separator

            var useExtractAll = createSubfolder || (conflictPolicy != ExtractConflictPolicy.SKIP && conflictPolicy != ExtractConflictPolicy.KEEP_BOTH) || !ExtractionSupport.hasExistingEntries(extractDir)
            var resolvedPairs: List<Pair<net.lingala.zip4j.model.FileHeader, String>>? = null
            if (!useExtractAll) {
                val resolver = ExtractionSupport.CachedEntryResolver(extractDir, conflictPolicy)
                var anyRenamed = false
                val pairs = fileHeaders.mapNotNull { header ->
                    val target = resolver.resolve(header.fileName, header.isDirectory)
                        ?: return@mapNotNull null
                    val relName = target.relativeTo(extractDir).path.replace('\\', '/')
                    if (!anyRenamed && relName != header.fileName.replace('\\', '/').trimStart('/').trimEnd('/')) {
                        anyRenamed = true
                    }
                    if (header.isDirectory && target.canonicalPath.startsWith(destDirPath)) {
                        val lastModified = if (header.lastModifiedTime > 0) header.lastModifiedTimeEpoch else System.currentTimeMillis()
                        directories.add(DirectoryInfo(target.path, lastModified))
                    }
                    header to relName
                }
                if (pairs.isEmpty()) {
                    completed = true
                    scanForNewFiles(extractDir)
                    showCompletionNotification(extractDir)
                    EventBus.emit(AppEvent.ExtractionComplete(extractDir.absolutePath, currentTaskId))
                    return
                }
                if (pairs.size == fileHeaders.size && !anyRenamed) {
                    directories.clear()
                    useExtractAll = true
                } else {
                    resolvedPairs = pairs
                }
            }
            var cancelledInLoop = false
            if (!useExtractAll && resolvedPairs != null) {
                val totalUncompressedSize = resolvedPairs.sumOf { it.first.uncompressedSize.coerceAtLeast(0L) }
                var cumulativeBytesWritten = 0L
                var lastProgress = -1
                val runSync = resolvedPairs.size > 100
                if (runSync) {
                    zipFile.isRunInThread = false
                }
                var lastUiUpdateMs = 0L
                for ((index, pair) in resolvedPairs.withIndex()) {
                    if (extractionJob?.isActive == false) {
                        zipFile.progressMonitor.isCancelAllTasks = true
                        cancelledInLoop = true
                        break
                    }
                    val (header, relName) = pair
                    if (relName != header.fileName.replace('\\', '/').trimStart('/').trimEnd('/')) {
                        zipFile.extractFile(header, extractDir.absolutePath, relName, unzipParameters)
                    } else {
                        zipFile.extractFile(header, extractDir.absolutePath, unzipParameters)
                    }
                    if (runSync) {
                        cumulativeBytesWritten += header.uncompressedSize.coerceAtLeast(0L)
                        ZipSecurityHelper.checkRuntimeLimits(
                            cumulativeBytesWritten,
                            extractDir,
                            initialAvailableBytes = initialAvailableBytes,
                            bypassLimits = bypassZipLimits
                        )?.let { limitError ->
                            ExtractionSupport.discard(extractDir, createSubfolder)
                            throw ZipLimitExceededException(limitError)
                        }
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastUiUpdateMs >= 100L || index == resolvedPairs.lastIndex) {
                            lastUiUpdateMs = now
                            val percentDone = if (totalUncompressedSize > 0L) {
                                ((cumulativeBytesWritten * 100) / totalUncompressedSize).toInt().coerceIn(0, 100)
                            } else {
                                (((index + 1) * 100) / resolvedPairs.size).coerceIn(0, 100)
                            }
                            if (percentDone > lastProgress) lastProgress = percentDone
                            progressReporter.onProgress(lastProgress.coerceAtLeast(0), header.fileName)
                        }
                    } else {
                        while (progressMonitor!!.state != ProgressMonitor.State.READY) {
                            ZipSecurityHelper.checkRuntimeLimits(
                                cumulativeBytesWritten + progressMonitor!!.workCompleted,
                                extractDir,
                                initialAvailableBytes = initialAvailableBytes,
                                bypassLimits = bypassZipLimits
                            )?.let { limitError ->
                                progressMonitor!!.isCancelAllTasks = true
                                val deadline = System.currentTimeMillis() + 5000L
                                while (progressMonitor!!.state != ProgressMonitor.State.READY && System.currentTimeMillis() < deadline) {
                                    delay(25)
                                }
                                ExtractionSupport.discard(extractDir, createSubfolder)
                                throw ZipLimitExceededException(limitError)
                            }
                            if (progressMonitor!!.state == ProgressMonitor.State.BUSY) {
                                val percentDone = if (totalUncompressedSize > 0L) {
                                    (((cumulativeBytesWritten + progressMonitor!!.workCompleted) * 100) / totalUncompressedSize).toInt().coerceIn(0, 100)
                                } else {
                                    ((index * 100 + progressMonitor!!.percentDone) / resolvedPairs.size).coerceIn(0, 100)
                                }
                                val activeFile = progressMonitor!!.fileName?.takeIf { it.isNotBlank() } ?: header.fileName
                                if (percentDone > lastProgress) lastProgress = percentDone
                                progressReporter.onProgress(lastProgress.coerceAtLeast(0), activeFile)
                            }
                            delay(100)
                        }
                        cumulativeBytesWritten += progressMonitor!!.workCompleted
                        if (progressMonitor!!.result == ProgressMonitor.Result.CANCELLED || progressMonitor!!.result == ProgressMonitor.Result.ERROR) {
                            break
                        }
                    }
                }
            } else {

            fileHeaders.forEach { header ->
                if (header.isDirectory) {
                    val destFile = File(extractDir, header.fileName)
                    if (destFile.canonicalPath.startsWith(destDirPath)) {
                        val directoryPath = destFile.path
                        val lastModified = if (header.lastModifiedTime > 0) header.lastModifiedTimeEpoch else System.currentTimeMillis()
                        directories.add(DirectoryInfo(directoryPath, lastModified))
                    }
                }
            }

            zipFile.extractAll(extractDir.absolutePath, unzipParameters)

            var lastProgress = -1
            while (progressMonitor!!.state != ProgressMonitor.State.READY) {
                ZipSecurityHelper.checkRuntimeLimits(
                    progressMonitor!!.workCompleted,
                    extractDir,
                    initialAvailableBytes = initialAvailableBytes,
                    bypassLimits = bypassZipLimits
                )?.let { limitError ->
                    progressMonitor!!.isCancelAllTasks = true
                    val deadline = System.currentTimeMillis() + 5000L
                    while (progressMonitor!!.state != ProgressMonitor.State.READY && System.currentTimeMillis() < deadline) {
                        delay(25)
                    }
                    ExtractionSupport.discard(extractDir, createSubfolder)
                    throw ZipLimitExceededException(limitError)
                }
                if (progressMonitor!!.state == ProgressMonitor.State.BUSY) {
                    val percentDone = progressMonitor!!.percentDone
                    val activeFile = progressMonitor!!.fileName
                    if (percentDone > lastProgress) {
                        lastProgress = percentDone
                    }
                    progressReporter.onProgress(lastProgress.coerceAtLeast(0), activeFile)
                }
                delay(100)
            }
            }

            if (cancelledInLoop || progressMonitor?.result == ProgressMonitor.Result.CANCELLED) {
                ExtractionSupport.discard(extractDir, createSubfolder)
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            } else if (progressMonitor?.result == ProgressMonitor.Result.SUCCESS) {
                completed = true
                FileUtils.setLastModifiedTime(directories)
                scanForNewFiles(extractDir)
                showCompletionNotification(extractDir)
                EventBus.emit(AppEvent.ExtractionComplete(extractDir.absolutePath, currentTaskId))
            } else {
                val exception = progressMonitor!!.exception
                val errorMessage = if (exception is ZipException && exception.type == ZipException.Type.WRONG_PASSWORD) {
                    getString(R.string.wrong_password)
                } else {
                    exception?.message ?: getString(R.string.general_error_msg)
                }
                ExtractionSupport.discard(extractDir, createSubfolder)
                showErrorNotification(errorMessage)
                EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
            }
        } catch (e: TypeMismatchException) {
            completed = true
            val event = AppEvent.ExtractionConflict(
                filePath = filePath,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = null,
                serviceType = ExtractionConflictHelper.SERVICE_MULTIPART_ZIP,
                useAppNameDir = false,
                createSubfolder = createSubfolder,
                bypassZipLimits = bypassZipLimits,
                conflictCount = 1,
                hasTypeMismatch = true,
                typeMismatchMessage = getString(R.string.extract_type_mismatch_message, e.entryPath),
                isTypeMismatchFailure = true,
                taskId = currentTaskId
            )
            ExtractionConflictHelper.showConflictNotification(this, event)
            EventBus.emit(event)
            stopForegroundService()
        } catch (e: ZipLimitExceededException) {
            val errorMessage = e.message ?: getString(R.string.general_error_msg)
            val event = AppEvent.ExtractionLimitExceeded(
                errorMessage = errorMessage,
                filePath = filePath,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = null,
                isMultipartZip = true,
                useAppNameDir = false,
                createSubfolder = createSubfolder,
                conflictPolicy = conflictPolicy,
                taskId = currentTaskId
            )
            showLimitExceededNotification(event)
            EventBus.emit(event)
        } catch (e: ZipException) {
            ExtractionSupport.discard(createdDir, createSubfolder)
            e.printStackTrace()
            if (e.type == ZipException.Type.WRONG_PASSWORD) {
                showErrorNotification(getString(R.string.wrong_password))
                EventBus.emit(AppEvent.ExtractionError(getString(R.string.wrong_password), currentTaskId))
                return
            }
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        } finally {
            if (!completed) {
                val deadline = System.currentTimeMillis() + 5000L
                while (progressMonitor != null && progressMonitor!!.state != ProgressMonitor.State.READY && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25)
                }
                ExtractionSupport.discard(createdDir, createSubfolder)
            }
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

    private fun showLimitExceededNotification(event: AppEvent.ExtractionLimitExceeded) {
        stopForegroundService()
        val retryIntent = Intent(this, ExtractMultipartZipService::class.java).apply {
            putExtra(ServiceConstants.EXTRA_FILE_PATH, event.filePath)
            putExtra(ServiceConstants.EXTRA_PASSWORD, event.password)
            putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, event.destinationPath)
            putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, event.createSubfolder)
            putExtra(ServiceConstants.EXTRA_CONFLICT_POLICY, event.conflictPolicy.name)
            putExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, true)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val retryPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 102, retryIntent, flags)
        } else {
            PendingIntent.getService(this, 102, retryIntent, flags)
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