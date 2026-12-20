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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.activity.MainActivity
import com.wirelessalien.zipxtract.constant.BroadcastConstants
import com.wirelessalien.zipxtract.constant.BroadcastConstants.ACTION_CANCEL_OPERATION
import com.wirelessalien.zipxtract.constant.BroadcastConstants.EXTRA_TARGET_NOTIFICATION_ID
import com.wirelessalien.zipxtract.constant.BroadcastConstants.EXTRACTION_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.NotificationIds
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
import com.wirelessalien.zipxtract.helper.ExtractionConflictDecision
import com.wirelessalien.zipxtract.helper.ExtractionConflictState
import com.wirelessalien.zipxtract.helper.ExtractionGuard
import com.wirelessalien.zipxtract.helper.ExtractionProgressReporter
import com.wirelessalien.zipxtract.helper.GuardedInputStream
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.CompressorException
import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.apache.commons.compress.compressors.lzma.LZMACompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class ExtractCsArchiveService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        Log.e("ExtractCsArchiveService", "Unhandled coroutine exception", throwable)
    })

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = NotificationIds.EXTRACT_CS_BASE
    }

    private val jobLock = Any()
    @Volatile
    private var extractionJob: Job? = null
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
                Log.w("ExtractCsArchiveService", "Failed to start foreground service", e)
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
                if (jobId != null) {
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
        val destinationPath = intent?.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)
        val bypassZipLimits = intent?.getBooleanExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, false) ?: false
        val createSubfolder = intent?.getBooleanExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, true) ?: true
        val taskIdExtra = intent?.getLongExtra(ServiceConstants.EXTRA_TASK_ID, -1L) ?: -1L
        var resolvedTaskId: Long? = if (taskIdExtra > 0L) taskIdExtra else null

        if (jobId == null && directFilePath.isNullOrEmpty()) {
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

        currentTaskId = resolvedTaskId
        conflictTaskId = ExtractionConflictBridge.resolveConflictTaskId(resolvedTaskId)
        progressReporter.reset()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.cancel(NOTIFICATION_ID + 2)

        if (!startForegroundCompat()) {
            EventBus.emit(AppEvent.ExtractionError(getString(R.string.fgs_start_not_allowed), resolvedTaskId))
            stopSelf(startId)
            return START_NOT_STICKY
        }

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:ExtractCsArchiveWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToExtract = if (jobId != null) {
                    fileOperationsDao.getFilesForJob(jobId)
                } else {
                    listOf(directFilePath!!)
                }
                if (filesToExtract.isEmpty()) {
                    EventBus.emit(AppEvent.ExtractionError(getString(R.string.no_file_selected), resolvedTaskId))
                    return@launch
                }
                if (filesToExtract.size > 1) {
                    Log.w("ExtractCsArchiveService", "This service only supports single file extraction. Only the first file will be extracted.")
                }
                val filePath = filesToExtract[0]

                extractArchive(filePath, useAppNameDir, destinationPath, bypassZipLimits, createSubfolder)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ExtractCsArchiveService", "Error extracting archive", e)
                val msg = e.message ?: getString(R.string.general_error_msg)
                showErrorNotification(msg)
                EventBus.emit(AppEvent.ExtractionError(msg, resolvedTaskId))
            } finally {
                if (jobId != null) {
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

    private suspend fun extractArchive(
        filePath: String,
        useAppNameDir: Boolean,
        destinationPath: String?,
        bypassZipLimits: Boolean = false,
        createSubfolder: Boolean
    ) {

        if (filePath.isEmpty()) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        val file = File(filePath)
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        val extractPath = sharedPreferences.getString(BroadcastConstants.PREFERENCE_EXTRACT_DIR_PATH, null)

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
        } else if (useAppNameDir) {
            val rootDir = File(Environment.getExternalStorageDirectory().absolutePath)
            parentDir = File(rootDir, getString(R.string.app_name))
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
                context = this@ExtractCsArchiveService,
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
            val totalBytes = file.length()
            var compressedBytesRead = 0L
            val buffer = ByteArray(65536)
            val directories = mutableListOf<DirectoryInfo>()

            val fi: InputStream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Files.newInputStream(file.toPath())
            } else {
                FileInputStream(file)
            }
            val countingFi = object : java.io.FilterInputStream(fi) {
                override fun read(): Int = super.read().also { if (it != -1) compressedBytesRead++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) compressedBytesRead += it }
                override fun skip(n: Long): Long =
                    super.skip(n).also { if (it > 0) compressedBytesRead += it }
            }
            val bi = BufferedInputStream(countingFi)
            val memoryLimitInKb = minOf(
                64 * 1024,
                (Runtime.getRuntime().maxMemory() / 4L / 1024L).coerceAtLeast(16 * 1024L).toInt()
            )
            val compressorInputStream = try {
                when (file.extension.lowercase(java.util.Locale.ROOT)) {
                    "lzma" -> LZMACompressorInputStream(bi, memoryLimitInKb)
                    else -> CompressorStreamFactory(false, memoryLimitInKb).createCompressorInputStream(bi)
                }
            } catch (e: org.tukaani.xz.MemoryLimitException) {
                try { bi.close() } catch (_: Exception) {}
                session.discardOnFailure()
                val msg = getString(R.string.general_error_msg)
                showErrorNotification(msg)
                EventBus.emit(AppEvent.ExtractionError(msg, currentTaskId))
                return
            } catch (e: CompressorException) {
                try { bi.close() } catch (_: Exception) {}
                session.discardOnFailure()
                val msg = if (e.cause is org.tukaani.xz.MemoryLimitException) {
                    getString(R.string.general_error_msg)
                } else {
                    getString(R.string.unsupported_compression_format)
                }
                showErrorNotification(msg)
                EventBus.emit(AppEvent.ExtractionError(msg, currentTaskId))
                return
            } catch (t: Throwable) {
                try { bi.close() } catch (_: Exception) {}
                throw t
            }

            val canonicalDirPath = destinationDir.canonicalPath
            TarArchiveInputStream(GuardedInputStream(compressorInputStream, guard)).use { tarInput ->
                var entry: TarArchiveEntry? = tarInput.nextEntry
                var lastProgress = -1
                while (entry != null) {
                    if (extractionJob?.isActive == false) {
                        session.discardOnFailure()
                        return
                    }
                    if (!entry.isDirectory && !entry.isFile) {
                        entry = tarInput.nextEntry
                        continue
                    }
                    progressReporter.onFileStarted(entry.name)
                    val targetFile = conflictState.resolveTarget(
                        destinationDir = destinationDir,
                        destinationCanonical = canonicalDirPath,
                        relativePath = entry.name,
                        isDirectory = entry.isDirectory,
                        session = session
                    )
                    if (targetFile == null) {
                        entry = tarInput.nextEntry
                        continue
                    }
                    guard.onEntryStarted()

                    if (entry.isDirectory) {
                        val lastModified = if (entry.lastModifiedDate.time > 0) entry.lastModifiedDate.time else System.currentTimeMillis()
                        directories.add(DirectoryInfo(targetFile.path, lastModified))
                    } else {
                        val existedBefore = targetFile.exists()
                        BufferedOutputStream(FileOutputStream(targetFile)).use { output ->
                            if (!existedBefore) {
                                session.recordCreatedFile(targetFile)
                            }
                            var n: Int
                            while (tarInput.read(buffer).also { n = it } != -1) {
                                if (extractionJob?.isActive == false) {
                                    throw ExtractionCancelledException()
                                }
                                output.write(buffer, 0, n)
                                val progress = if (totalBytes > 0L) ((compressedBytesRead * 100) / totalBytes).toInt().coerceIn(0, 100) else 100
                                if (progress > lastProgress) {
                                    lastProgress = progress
                                    updateProgress(progress)
                                }
                            }
                        }
                        if (entry.lastModifiedDate.time > 0) {
                            targetFile.setLastModified(entry.lastModifiedDate.time)
                        }
                    }
                    entry = tarInput.nextEntry
                }
            }
            FileUtils.setLastModifiedTime(directories)
            scanForNewFiles(destinationDir)
            showCompletionNotification(destinationDir)
            EventBus.emit(AppEvent.ExtractionComplete(destinationDir.absolutePath, currentTaskId))
        } catch (e: ZipLimitExceededException) {
            limitExceeded = true
            session.discardOnFailure()
            val errorMessage = e.message ?: getString(R.string.general_error_msg)
            val event = AppEvent.ExtractionLimitExceeded(
                errorMessage = errorMessage,
                filePath = filePath,
                passwordToken = null,
                destinationPath = destinationPath,
                itemsToExtract = null,
                isMultipartZip = false,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder,
                taskId = currentTaskId,
                targetServiceClass = ExtractCsArchiveService::class.java
            )
            showLimitExceededNotification(event)
            EventBus.emit(event)
        } catch (e: ExtractionCancelledException) {
            session.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
        } catch (e: CompressorException) {
            session.discardOnFailure()
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            session.discardOnFailure()
            e.printStackTrace()
            val errorMsg = if (e is org.tukaani.xz.MemoryLimitException || e.cause is org.tukaani.xz.MemoryLimitException) {
                getString(R.string.memory_limit_exceeded)
            } else {
                e.message ?: getString(R.string.general_error_msg)
            }
            showErrorNotification(errorMsg)
            EventBus.emit(AppEvent.ExtractionError(errorMsg, currentTaskId))
        } finally {
            if (!limitExceeded) {
                stopForegroundService()
            }
            if (!limitExceeded) {
                FileUtils.deleteInternalFileIfNeeded(this, file)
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
            MainActivity.attachInternalNonce(this@ExtractCsArchiveService, this)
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

    private fun showLimitExceededNotification(event: AppEvent.ExtractionLimitExceeded) {
        stopForegroundService()
        val retryIntent = Intent(this, ExtractCsArchiveService::class.java).apply {
            putExtra(ServiceConstants.EXTRA_FILE_PATH, event.filePath)
            putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, event.destinationPath)
            putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, event.useAppNameDir)
            putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, event.createSubfolder)
            putExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, true)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val retryPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 104, retryIntent, flags)
        } else {
            PendingIntent.getService(this, 104, retryIntent, flags)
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