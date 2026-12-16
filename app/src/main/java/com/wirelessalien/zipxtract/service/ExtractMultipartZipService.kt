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
import com.wirelessalien.zipxtract.helper.ArchiveOpenMultipart7zCallback
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.ExtractionConflictAction
import com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
import com.wirelessalien.zipxtract.helper.ExtractionConflictDecision
import com.wirelessalien.zipxtract.helper.ExtractionConflictState
import com.wirelessalien.zipxtract.helper.ExtractionGuard
import com.wirelessalien.zipxtract.helper.ExtractionProgressReporter
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import com.wirelessalien.zipxtract.helper.OngoingTaskManager
import com.wirelessalien.zipxtract.helper.SevenZipExtractHelper
import com.wirelessalien.zipxtract.helper.TaskType
import com.wirelessalien.zipxtract.helper.ZipLimitExceededException
import com.wirelessalien.zipxtract.helper.ZipSecurityHelper
import com.wirelessalien.zipxtract.model.DirectoryInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.progress.ProgressMonitor
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.IInStream
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.VolumedArchiveInStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Date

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
                currentTaskId?.let { ExtractionConflictBridge.cancelPendingForTask(it) }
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
                extractArchive(fileToExtract, password, destinationPath, bypassZipLimits, createSubfolder)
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
        createSubfolder: Boolean = true
    ) {

        if (filePath.isEmpty()) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        val file = File(filePath)
        var session: TrackedExtractionSession? = null
        var completed = false

        try {

            val firstPartFile = MultipartArchiveHelper.resolveFirstZipVolume(file)
            val protectedSourcePaths = MultipartArchiveHelper.resolveProtectedSourcePaths(file)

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

            if (!ExtractionSupport.isWritableDirectory(parentDir)) {
                val errorMessage = getString(R.string.destination_not_writable)
                showErrorNotification(errorMessage)
                EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                stopForegroundService()
                return
            }

            val resolvedDest = ExtractionSupport.resolveExtractionDestination(parentDir, file, createSubfolder)
            val extractDir = resolvedDest.outputDir
            session = TrackedExtractionSession(
                destinationDir = extractDir,
                isSharedParent = !resolvedDest.isSubfolderCreated,
                protectedSourcePaths = protectedSourcePaths
            )

            if (MultipartArchiveHelper.isNonPkwareMultipartZip(firstPartFile)) {
                completed = extractNonPkwareWithSevenZip(
                    firstPartFile = firstPartFile,
                    extractDir = extractDir,
                    isSubfolderCreated = resolvedDest.isSubfolderCreated,
                    password = password,
                    session = session,
                    protectedSourcePaths = protectedSourcePaths,
                    bypassZipLimits = bypassZipLimits
                )
                return
            }

            val zipFile = ZipFile(firstPartFile)
            zipFile.isRunInThread = true

            if (!password.isNullOrEmpty()) {
                zipFile.setPassword(password.toCharArray())
            }

            val fileHeaders = zipFile.fileHeaders
            ZipSecurityHelper.validateZipEntries(fileHeaders, extractDir, bypassLimits = bypassZipLimits)
            val initialAvailableBytes = ZipSecurityHelper.getAvailableBytes(extractDir)
            val directories = mutableListOf<DirectoryInfo>()
            val canonicalExtractPath = extractDir.canonicalPath

            if (resolvedDest.isSubfolderCreated) {
                val unzipParameters = ZipSecurityHelper.createSafeUnzipParameters()
                progressMonitor = zipFile.progressMonitor
                val destDirPath = canonicalExtractPath + if (canonicalExtractPath.endsWith(File.separator)) "" else File.separator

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
                        session.discardOnFailure()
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

                if (progressMonitor!!.result == ProgressMonitor.Result.CANCELLED) {
                    session.discardOnFailure()
                    EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                } else if (progressMonitor!!.result == ProgressMonitor.Result.SUCCESS) {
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
                    session.discardOnFailure()
                    showErrorNotification(errorMessage)
                    EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                }
            } else {
                // Direct extraction into parentDir with per-entry conflict resolution and safe tracking
                val conflictState = ExtractionConflictState(
                    createSubfolder = false,
                    protectedSourcePaths = protectedSourcePaths
                ) { entryName, targetFile, isDirectory, isProtected ->
                    val taskId = currentTaskId ?: 0L
                    if (taskId > 0L) {
                        ExtractionConflictBridge.awaitResolution(
                            context = this@ExtractMultipartZipService,
                            taskId = taskId,
                            entryName = entryName,
                            targetFile = targetFile,
                            isDirectory = isDirectory,
                            isProtectedSource = isProtected
                        )
                    } else {
                        ExtractionConflictDecision(ExtractionConflictAction.SKIP)
                    }
                }
                val totalSize = fileHeaders.sumOf { if (!it.isDirectory) it.uncompressedSize.coerceAtLeast(0L) else 0L }
                var totalExtractedBytes = 0L
                var nextLimitCheckBytes = 0L
                var lastProgress = -1
                val buffer = ByteArray(65536)

                for (header in fileHeaders) {
                    if (extractionJob?.isActive == false || !kotlinx.coroutines.currentCoroutineContext().isActive) {
                        throw ExtractionCancelledException()
                    }
                    if (ZipSecurityHelper.isSymbolicLink(header)) continue

                    progressReporter.onFileStarted(header.fileName)
                    val targetFile = conflictState.resolveTarget(
                        destinationDir = extractDir,
                        destinationCanonical = canonicalExtractPath,
                        relativePath = header.fileName,
                        isDirectory = header.isDirectory,
                        session = session
                    ) ?: continue

                    if (header.isDirectory) {
                        val lastModified = if (header.lastModifiedTime > 0) header.lastModifiedTimeEpoch else System.currentTimeMillis()
                        directories.add(DirectoryInfo(targetFile.path, lastModified))
                    } else {
                        val existedBefore = targetFile.exists()
                        try {
                            zipFile.getInputStream(header).use { input ->
                                BufferedOutputStream(FileOutputStream(targetFile)).use { output ->
                                    if (!existedBefore) {
                                        session.recordCreatedFile(targetFile)
                                    }
                                    var n: Int
                                    while (input.read(buffer).also { n = it } != -1) {
                                        if (extractionJob?.isActive == false) {
                                            throw ExtractionCancelledException()
                                        }
                                        output.write(buffer, 0, n)
                                        totalExtractedBytes += n
                                        if (totalExtractedBytes >= nextLimitCheckBytes) {
                                            nextLimitCheckBytes = totalExtractedBytes + (4L * 1024L * 1024L)
                                            ZipSecurityHelper.checkRuntimeLimits(
                                                totalExtractedBytes,
                                                extractDir,
                                                initialAvailableBytes = initialAvailableBytes,
                                                bypassLimits = bypassZipLimits
                                            )?.let { limitError ->
                                                throw ZipLimitExceededException(limitError)
                                            }
                                        }
                                        val progress = if (totalSize > 0L) ((totalExtractedBytes * 100) / totalSize).toInt().coerceIn(0, 100) else 100
                                        if (progress > lastProgress) {
                                            lastProgress = progress
                                            progressReporter.onProgress(progress, header.fileName)
                                        }
                                    }
                                }
                            }
                        } catch (e: IOException) {
                            if (extractionJob?.isActive == false) {
                                throw ExtractionCancelledException()
                            }
                            throw e
                        }
                        if (header.lastModifiedTime > 0) {
                            targetFile.setLastModified(header.lastModifiedTimeEpoch)
                        }
                    }
                }
                completed = true
                FileUtils.setLastModifiedTime(directories)
                scanForNewFiles(extractDir)
                showCompletionNotification(extractDir)
                EventBus.emit(AppEvent.ExtractionComplete(extractDir.absolutePath, currentTaskId))
            }
        } catch (e: ExtractionCancelledException) {
            session?.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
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
                taskId = currentTaskId,
                targetServiceClass = ExtractMultipartZipService::class.java
            )
            showLimitExceededNotification(event)
            EventBus.emit(event)
        } catch (e: ZipException) {
            session?.discardOnFailure()
            e.printStackTrace()
            if (e.type == ZipException.Type.WRONG_PASSWORD) {
                showErrorNotification(getString(R.string.wrong_password))
                EventBus.emit(AppEvent.ExtractionError(getString(R.string.wrong_password), currentTaskId))
                return
            }
            if (extractionJob?.isActive == false) {
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            } else {
                showErrorNotification(e.message ?: getString(R.string.general_error_msg))
                EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
            }
        } catch (e: IOException) {
            session?.discardOnFailure()
            if (extractionJob?.isActive == false) {
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            } else {
                e.printStackTrace()
                val msg = e.message ?: getString(R.string.general_error_msg)
                showErrorNotification(msg)
                EventBus.emit(AppEvent.ExtractionError(msg, currentTaskId))
            }
        } catch (e: Exception) {
            session?.discardOnFailure()
            if (extractionJob?.isActive == false) {
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            } else {
                e.printStackTrace()
                val msg = e.message ?: getString(R.string.general_error_msg)
                showErrorNotification(msg)
                EventBus.emit(AppEvent.ExtractionError(msg, currentTaskId))
            }
        } finally {
            if (!completed) {
                val deadline = System.currentTimeMillis() + 5000L
                while (progressMonitor != null && progressMonitor!!.state != ProgressMonitor.State.READY && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25)
                }
                session?.discardOnFailure()
            }
        }
    }

    private fun extractNonPkwareWithSevenZip(
        firstPartFile: File,
        extractDir: File,
        isSubfolderCreated: Boolean,
        password: String?,
        session: TrackedExtractionSession,
        protectedSourcePaths: Set<String>,
        bypassZipLimits: Boolean = false
    ): Boolean {
        val guard = ExtractionGuard(
            totalInputBytes = ZipSecurityHelper.computeInputSize(firstPartFile),
            initialAvailableBytes = ZipSecurityHelper.getAvailableBytes(extractDir),
            bypassLimits = bypassZipLimits
        )
        val inputDir = firstPartFile.absoluteFile.parentFile ?: File(".")
        val conflictState = ExtractionConflictState(
            createSubfolder = isSubfolderCreated,
            protectedSourcePaths = protectedSourcePaths
        ) { entryName, targetFile, isDirectory, isProtected ->
            val taskId = currentTaskId ?: 0L
            if (taskId > 0L) {
                ExtractionConflictBridge.awaitResolution(
                    context = this@ExtractMultipartZipService,
                    taskId = taskId,
                    entryName = entryName,
                    targetFile = targetFile,
                    isDirectory = isDirectory,
                    isProtectedSource = isProtected
                )
            } else {
                ExtractionConflictDecision(ExtractionConflictAction.SKIP)
            }
        }

        val archiveOpenVolumeCallback = ArchiveOpenMultipart7zCallback(inputDir)
        var inArchive: IInArchive? = null
        var extractCallback: SevenZipExtractCallback? = null
        try {
            val inStream: IInStream = VolumedArchiveInStream(firstPartFile.name, archiveOpenVolumeCallback)
            inArchive = SevenZip.openInArchive(null, inStream, OpenCallback(password))

            extractCallback = SevenZipExtractCallback(
                inArchive = inArchive,
                dstDir = extractDir,
                password = password,
                archiveName = firstPartFile.name,
                session = session,
                conflictState = conflictState,
                protectedSourcePaths = protectedSourcePaths,
                guard = guard
            )
            inArchive.extract(null, false, extractCallback)

            if (extractCallback.hasError) {
                session.discardOnFailure()
                val errorMessage = getString(R.string.general_error_msg)
                showErrorNotification(errorMessage)
                EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                return false
            }

            FileUtils.setLastModifiedTime(extractCallback.directories)
            scanForNewFiles(extractDir)
            showCompletionNotification(extractDir)
            EventBus.emit(AppEvent.ExtractionComplete(extractDir.absolutePath, currentTaskId))
            return true
        } catch (e: SevenZipException) {
            ZipSecurityHelper.findLimitExceeded(e)?.let {
                session.discardOnFailure()
                throw it
            }
            session.discardOnFailure()
            if (ExtractionSupport.isCancelled(e) || extractionJob?.isActive == false) {
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            } else if (ExtractionSupport.failureOf(e) == ExtractFailure.WRONG_PASSWORD) {
                showErrorNotification(getString(R.string.wrong_password))
                EventBus.emit(AppEvent.ExtractionError(getString(R.string.wrong_password), currentTaskId))
            } else if (ExtractionSupport.failureOf(e) == ExtractFailure.DAMAGED) {
                showErrorNotification(getString(R.string.archive_damaged))
                EventBus.emit(AppEvent.ExtractionError(getString(R.string.archive_damaged), currentTaskId))
            } else {
                e.printStackTrace()
                val msg = e.message ?: getString(R.string.general_error_msg)
                showErrorNotification(msg)
                EventBus.emit(AppEvent.ExtractionError(msg, currentTaskId))
            }
            return false
        } finally {
            extractCallback?.closeStream()
            try {
                inArchive?.close()
            } catch (_: Exception) {
            }
            archiveOpenVolumeCallback.close()
        }
    }

    private inner class OpenCallback(private val password: String?) : IArchiveOpenCallback, ICryptoGetTextPassword {
        override fun setCompleted(p0: Long?, p1: Long?) {}
        override fun setTotal(p0: Long?, p1: Long?) {}
        override fun cryptoGetTextPassword(): String = password ?: ""
    }

    private inner class SevenZipExtractCallback(
        private val inArchive: IInArchive,
        private val dstDir: File,
        private val password: String?,
        private val archiveName: String,
        private val session: TrackedExtractionSession,
        private val conflictState: ExtractionConflictState,
        private val protectedSourcePaths: Set<String>,
        private val guard: ExtractionGuard? = null
    ) : IArchiveExtractCallback, ICryptoGetTextPassword {
        private var uos: BufferedOutputStream? = null
        private var totalSize: Long = 0L
        private var currentFileIndex: Int = -1
        private var currentUnpackedFile: File? = null
        private var currentItemFailed: Boolean = false
        private var currentEncrypted: Boolean = false
        private var lastProgress: Int = -1
        var hasError: Boolean = false
        val directories = mutableListOf<DirectoryInfo>()
        private val dstDirCanonicalPath: String = dstDir.canonicalPath

        override fun setOperationResult(result: ExtractOperationResult?) {
            try {
                uos?.flush()
                uos?.close()
            } catch (_: IOException) {
                currentItemFailed = true
                hasError = true
            } finally {
                uos = null
            }

            when (result) {
                ExtractOperationResult.WRONG_PASSWORD,
                ExtractOperationResult.DATAERROR,
                ExtractOperationResult.CRCERROR,
                ExtractOperationResult.UNAVAILABLE,
                ExtractOperationResult.HEADERS_ERROR,
                ExtractOperationResult.UNEXPECTED_END -> {
                    hasError = true
                    cleanupCurrentFile()
                    val failure = ExtractionSupport.classify(result, currentEncrypted) ?: ExtractFailure.DAMAGED
                    throw ExtractionSupport.exceptionFor(failure)
                }
                ExtractOperationResult.OK -> {
                    if (currentItemFailed) {
                        hasError = true
                        cleanupCurrentFile()
                    } else {
                        val file = currentUnpackedFile
                        if (file != null && file.exists() && currentFileIndex >= 0) {
                            try {
                                val modTime = inArchive.getProperty(currentFileIndex, PropID.LAST_MODIFICATION_TIME) as? Date
                                if (modTime != null && modTime.time > 0) {
                                    file.setLastModified(modTime.time)
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                    currentUnpackedFile = null
                    currentFileIndex = -1
                }
                else -> {
                    hasError = true
                    cleanupCurrentFile()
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
            } catch (_: Exception) {
            } finally {
                currentUnpackedFile = null
                currentFileIndex = -1
            }
        }

        override fun getStream(index: Int, extractAskMode: ExtractAskMode?): ISequentialOutStream {
            currentFileIndex = index
            currentItemFailed = false
            currentEncrypted = inArchive.getProperty(index, PropID.ENCRYPTED) == true

            if (extractAskMode != null && extractAskMode != ExtractAskMode.EXTRACT) {
                return ISequentialOutStream { data -> data.size }
            }

            if (SevenZipExtractHelper.isArchiveLink(inArchive, index)) {
                return ISequentialOutStream { data -> data.size }
            }

            val rawPath: String? = inArchive.getStringProperty(index, PropID.PATH)
            val isDir: Boolean = java.lang.Boolean.TRUE == inArchive.getProperty(index, PropID.IS_FOLDER)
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
                currentUnpackedFile = null
                return ISequentialOutStream { data -> data.size }
            }
            guard?.onEntryStarted()
            currentUnpackedFile = targetFile

            if (isDir) {
                val modTime = (inArchive.getProperty(index, PropID.LAST_MODIFICATION_TIME) as? Date)?.time
                val lastModified = if (modTime != null && modTime > 0) modTime else System.currentTimeMillis()
                directories.add(DirectoryInfo(targetFile.path, lastModified))
            } else {
                try {
                    val existedBefore = targetFile.exists()
                    if (!existedBefore) {
                        session.recordCreatedFile(targetFile)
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

        override fun prepareOperation(extractAskMode: ExtractAskMode?) {}

        override fun setCompleted(complete: Long) {
            if (extractionJob?.isActive == false) {
                throw ExtractionCancelledException()
            }
            if (hasError) return
            val progress = if (totalSize > 0L) ((complete.toDouble() / totalSize) * 100).toInt().coerceIn(0, 100) else 0
            if (progress > lastProgress) {
                lastProgress = progress
                updateProgress(progress)
            }
        }

        override fun setTotal(total: Long) {
            totalSize = total
        }

        override fun cryptoGetTextPassword(): String = password ?: ""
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