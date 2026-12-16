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
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.activity.MainActivity
import com.wirelessalien.zipxtract.constant.BroadcastConstants.ACTION_CANCEL_OPERATION
import com.wirelessalien.zipxtract.constant.BroadcastConstants.EXTRACTION_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_EXTRACT_DIR_PATH
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.SevenZipExtractHelper
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.ExtractionConflictAction
import com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
import com.wirelessalien.zipxtract.helper.ExtractionConflictDecision
import com.wirelessalien.zipxtract.helper.ExtractionConflictState
import com.wirelessalien.zipxtract.helper.ExtractionGuard
import com.wirelessalien.zipxtract.helper.GuardedInputStream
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.FileHeader
import net.lingala.zip4j.progress.ProgressMonitor
import net.sf.sevenzipjbinding.ArchiveFormat
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import org.apache.commons.compress.archivers.ArchiveInputStream
import org.apache.commons.compress.archivers.ArchiveStreamFactory
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Date


class ExtractArchiveService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = 18

        internal fun validateZipEntries(
            headers: List<FileHeader>,
            destinationDir: File,
            bypassLimits: Boolean = false
        ) {
            ZipSecurityHelper.validateZipEntries(headers, destinationDir, bypassLimits = bypassLimits)
        }

        internal fun extractZipToDirectory(
            zipFile: ZipFile,
            destinationDir: File,
            itemsToExtract: List<String>? = null
        ) {
            destinationDir.mkdirs()
            val unzipParameters = ZipSecurityHelper.createSafeUnzipParameters()
            if (!itemsToExtract.isNullOrEmpty()) {
                val itemsSet = itemsToExtract.map { it.removeSuffix("/") }.toSet()
                val headersToExtract = zipFile.fileHeaders.filter { header ->
                    val normalized = header.fileName.replace("\\", "/").removeSuffix("/")
                    itemsSet.contains(normalized) || itemsSet.any { selected -> normalized.startsWith("$selected/") }
                }
                validateZipEntries(headersToExtract, destinationDir)
                for (header in headersToExtract) {
                    zipFile.extractFile(header, destinationDir.absolutePath, unzipParameters)
                }
            } else {
                validateZipEntries(zipFile.fileHeaders, destinationDir)
                zipFile.extractAll(destinationDir.absolutePath, unzipParameters)
            }
        }
    }

    private var archiveFormat: ArchiveFormat? = null
    private var extractionJob: Job? = null
    private var progressMonitor: ProgressMonitor? = null
    private var currentTaskId: Long? = null
    private var conflictTaskId: Long = 0L
    private var sevenZipFailure: ExtractFailure? = null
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
                if (conflictTaskId != 0L) {
                    ExtractionConflictBridge.cancelPendingForTask(conflictTaskId)
                }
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
        val useAppNameDir = intent?.getBooleanExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, false) ?: false
        val destinationPath = intent?.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)
        val itemsToExtract = intent?.getStringArrayListExtra(ServiceConstants.EXTRA_ITEMS_TO_EXTRACT)
        val bypassZipLimits = intent?.getBooleanExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, false) ?: false
        val createSubfolder = intent?.getBooleanExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, true) ?: true
        val taskIdExtra = intent?.getLongExtra(ServiceConstants.EXTRA_TASK_ID, -1L) ?: -1L
        var resolvedTaskId: Long? = if (taskIdExtra > 0L) taskIdExtra else null

        if (jobId == null && directFilePath.isNullOrEmpty()) {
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
        conflictTaskId = ExtractionConflictBridge.resolveConflictTaskId(resolvedTaskId)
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
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:ExtractArchiveWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filePath = if (jobId != null) {
                    val filesToExtract = fileOperationsDao.getFilesForJob(jobId)
                    if (filesToExtract.isEmpty()) {
                        return@launch
                    }
                    if (filesToExtract.size > 1) {
                        Log.w("ExtractArchiveService", "This service only supports single file extraction. Only the first file will be extracted.")
                    }
                    filesToExtract[0]
                } else {
                    directFilePath!!
                }

                extractArchive(filePath, password, useAppNameDir, destinationPath, itemsToExtract, bypassZipLimits, createSubfolder)
            } finally {
                if (jobId != null) {
                    try {
                        fileOperationsDao.deleteFilesForJob(jobId)
                    } catch (_: Exception) {
                    }
                }
                if (wakeLock.isHeld) wakeLock.release()
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        extractionJob?.cancel()
        serviceScope.coroutineContext.cancelChildren()
        stopForegroundService()
        stopSelf(startId)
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

    private fun resolveParentDir(file: File, useAppNameDir: Boolean, destinationPath: String?): File {
        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        val extractPath = sharedPreferences.getString(PREFERENCE_EXTRACT_DIR_PATH, null)

        return if (!destinationPath.isNullOrBlank()) {
            File(destinationPath)
        } else if (!extractPath.isNullOrEmpty()) {
            val resolved = if (File(extractPath).isAbsolute) {
                File(extractPath)
            } else {
                File(Environment.getExternalStorageDirectory(), extractPath)
            }
            if (!resolved.exists()) {
                resolved.mkdirs()
            }
            resolved
        } else if (useAppNameDir) {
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

    private fun createConflictState(
        createSubfolder: Boolean,
        protectedSourcePaths: Set<String>
    ): ExtractionConflictState = ExtractionConflictState(
        createSubfolder = createSubfolder,
        protectedSourcePaths = protectedSourcePaths
    ) { entryName, targetFile, isDirectory, isProtected ->
        ExtractionConflictBridge.awaitResolution(
            context = this@ExtractArchiveService,
            taskId = conflictTaskId,
            entryName = entryName,
            targetFile = targetFile,
            isDirectory = isDirectory,
            isProtectedSource = isProtected
        )
    }

    private suspend fun extractArchive(
        filePath: String,
        password: String?,
        useAppNameDir: Boolean,
        destinationPath: String?,
        itemsToExtract: ArrayList<String>?,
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
        when {
            file.extension.equals("zip", ignoreCase = true) -> {
                if (tryExtractZipWithSevenZip(file, password, useAppNameDir, destinationPath, itemsToExtract, bypassZipLimits, createSubfolder)) {
                    return
                }
                extractZipArchive(file, password, useAppNameDir, destinationPath, itemsToExtract, bypassZipLimits, createSubfolder)
                return
            }
            file.extension.equals("tar", ignoreCase = true) -> {
                extractTarArchive(file, password, useAppNameDir, destinationPath, bypassZipLimits, createSubfolder)
                return
            }
        }

        var session: TrackedExtractionSession? = null
        try {
            val parentDir = resolveParentDir(file, useAppNameDir, destinationPath)
            if (!ExtractionSupport.isWritableDirectory(parentDir)) {
                val errorMessage = getString(R.string.destination_not_writable)
                showErrorNotification(errorMessage)
                EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                stopForegroundService()
                return
            }

            val resolvedDest = ExtractionSupport.resolveExtractionDestination(parentDir, file, createSubfolder)
            val destinationDir = resolvedDest.outputDir
            val protectedSourcePaths = MultipartArchiveHelper.resolveProtectedSourcePaths(file)
            session = TrackedExtractionSession(
                destinationDir = destinationDir,
                isSharedParent = !resolvedDest.isSubfolderCreated,
                protectedSourcePaths = protectedSourcePaths
            )
            val conflictState = createConflictState(resolvedDest.isSubfolderCreated, protectedSourcePaths)
            val guard = createExtractionGuard(file, destinationDir, bypassZipLimits)
            sevenZipFailure = null

            var success = trySevenZip(file, destinationDir, password, itemsToExtract, session, conflictState, protectedSourcePaths, guard)
            if (success) {
                if (useAppNameDir) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
                return
            }

            session.discardOnFailure()
            success = tryLibArchiveAndroid(
                file,
                destinationDir,
                itemsToExtract,
                session,
                createConflictState(resolvedDest.isSubfolderCreated, protectedSourcePaths),
                createExtractionGuard(file, destinationDir, bypassZipLimits)
            )
            if (success) {
                if (useAppNameDir) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
                return
            }

            session.discardOnFailure()
            success = tryApacheCommonsCompress(
                file,
                destinationDir,
                itemsToExtract,
                session,
                createConflictState(resolvedDest.isSubfolderCreated, protectedSourcePaths),
                createExtractionGuard(file, destinationDir, bypassZipLimits)
            )
            if (success) {
                if (useAppNameDir) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
                return
            }

            session.discardOnFailure()
            val failureMessage = when (sevenZipFailure) {
                ExtractFailure.DAMAGED -> getString(R.string.archive_damaged)
                ExtractFailure.UNREADABLE_HEADER -> getString(R.string.archive_open_failed_encrypted)
                else -> getString(R.string.general_error_msg)
            }
            showErrorNotification(failureMessage)
            EventBus.emit(AppEvent.ExtractionError(failureMessage, currentTaskId))
            if (useAppNameDir) {
                FileUtils.deleteInternalFileIfNeeded(this, file)
            }

        } catch (e: ZipLimitExceededException) {
            session?.discardOnFailure()
            emitLimitExceeded(
                errorMessage = e.message ?: getString(R.string.general_error_msg),
                file = file,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            session?.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
        } catch (e: CancellationException) {
            // Operation cancelled, stop service
            session?.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
        } catch (e: Exception) {
            session?.discardOnFailure()
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        }
    }

    private fun createExtractionGuard(
        file: File,
        destinationDir: File,
        bypassZipLimits: Boolean
    ): ExtractionGuard {
        return ExtractionGuard(
            totalInputBytes = ZipSecurityHelper.computeInputSize(file),
            initialAvailableBytes = ZipSecurityHelper.getAvailableBytes(destinationDir),
            bypassLimits = bypassZipLimits,
            destinationDir = destinationDir
        )
    }

    private fun emitLimitExceeded(
        errorMessage: String,
        file: File,
        password: String?,
        destinationPath: String?,
        itemsToExtract: ArrayList<String>?,
        useAppNameDir: Boolean,
        createSubfolder: Boolean
    ) {
        val event = AppEvent.ExtractionLimitExceeded(
            errorMessage = errorMessage,
            filePath = file.absolutePath,
            password = password,
            destinationPath = destinationPath,
            itemsToExtract = itemsToExtract,
            isMultipartZip = false,
            useAppNameDir = useAppNameDir,
            createSubfolder = createSubfolder,
            taskId = currentTaskId,
            targetServiceClass = ExtractArchiveService::class.java
        )
        showLimitExceededNotification(event)
        EventBus.emit(event)
    }

    private fun trySevenZip(
        file: File,
        destinationDir: File,
        password: String?,
        itemsToExtract: ArrayList<String>?,
        session: TrackedExtractionSession,
        conflictState: ExtractionConflictState,
        protectedSourcePaths: Set<String>,
        guard: ExtractionGuard? = null
    ): Boolean {
        var inStream: RandomAccessFileInStream? = null
        try {
            inStream = RandomAccessFileInStream(RandomAccessFile(file, "r"))
            val inArchive = SevenZip.openInArchive(archiveFormat, inStream, OpenCallback(password))

            val extractCallback = ExtractCallback(
                inArchive,
                destinationDir,
                password,
                file.name,
                session,
                conflictState,
                protectedSourcePaths,
                guard
            )

            try {
                if (!itemsToExtract.isNullOrEmpty()) {
                    val itemsSet = itemsToExtract.map { it.replace("\\", "/").removeSuffix("/") }.toSet()
                    val indices = mutableListOf<Int>()
                    val count = inArchive.numberOfItems
                    for (i in 0 until count) {
                        val path = inArchive.getStringProperty(i, PropID.PATH)?.replace("\\", "/")?.removeSuffix("/")
                        if (path != null && (itemsSet.contains(path) || itemsSet.any { selected -> path.startsWith("$selected/") })) {
                            indices.add(i)
                        }
                    }
                    if (indices.isEmpty()) {
                        return false
                    }
                    inArchive.extract(indices.toIntArray(), false, extractCallback)
                } else {
                    inArchive.extract(null, false, extractCallback)
                }

                if (extractCallback.hasError) {
                    return false
                } else if (extractCallback.hasUnsupportedMethod) {
                    return false
                } else {
                    FileUtils.setLastModifiedTime(extractCallback.directories)
                    scanForNewFiles(destinationDir)
                    showCompletionNotification(destinationDir)
                    EventBus.emit(AppEvent.ExtractionComplete(destinationDir.absolutePath, currentTaskId))
                    return true
                }
            } catch (e: SevenZipException) {
                extractCallback.closeStream()
                ZipSecurityHelper.findLimitExceeded(e)?.let { throw it }
                if (ExtractionSupport.isCancelled(e) || extractionJob?.isActive == false) {
                    throw CancellationException("Cancelled")
                }
                when (ExtractionSupport.failureOf(e)) {
                    ExtractFailure.WRONG_PASSWORD -> throw FatalExtractionException(getString(R.string.wrong_password))
                    ExtractFailure.DAMAGED -> sevenZipFailure = ExtractFailure.DAMAGED
                    else -> {}
                }
                e.printStackTrace()
                return false
            } finally {
                extractCallback.closeStream()
                inArchive.close()
            }
        } catch (e: ZipLimitExceededException) {
            throw e
        } catch (e: FatalExtractionException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (extractionJob?.isActive == false) {
                throw CancellationException("Cancelled")
            }
            if (e is SevenZipException && ExtractionSupport.hasSevenZipSignature(file)) {
                sevenZipFailure = ExtractFailure.UNREADABLE_HEADER
            }
            e.printStackTrace()
            return false
        } finally {
            try {
                inStream?.close()
            } catch (e: IOException) {
                e.printStackTrace()
            }
        }
    }

    private fun shouldExtractEntry(entryName: String, itemsSet: Set<String>?): Boolean {
        if (itemsSet == null) return true
        val normalized = entryName.replace("\\", "/").removeSuffix("/")
        return itemsSet.contains(normalized) || itemsSet.any { selected -> normalized.startsWith("$selected/") }
    }

    private fun tryLibArchiveAndroid(
        file: File,
        destinationDir: File,
        itemsToExtract: ArrayList<String>? = null,
        session: TrackedExtractionSession,
        conflictState: ExtractionConflictState,
        guard: ExtractionGuard? = null
    ): Boolean {
        try {
            val totalBytes = file.length()
            var bytesProcessed = 0L
            var lastProgress = -1

            FileInputStream(file).use { fileInput ->
                BufferedInputStream(fileInput).use {
                    val fileDescriptor = fileInput.fd
                    var archive: Long = 0
                    try {
                        archive = Archive.readNew()
                        Archive.setCharset(
                            archive,
                            StandardCharsets.UTF_8.name().toByteArray(StandardCharsets.UTF_8)
                        )
                        Archive.readSupportFilterAll(archive)
                        Archive.readSupportFormatAll(archive)

                        val buffer = ByteBuffer.allocateDirect(65536)
                        val readBuffer = ByteBuffer.allocateDirect(65536)
                        val writeBuffer = ByteArray(65536)

                        Archive.readSetCallbackData(archive, fileDescriptor)
                        Archive.readSetReadCallback(
                            archive,
                            object : Archive.ReadCallback<FileDescriptor> {
                                override fun onRead(
                                    archive: Long,
                                    clientData: FileDescriptor
                                ): ByteBuffer? {
                                    buffer.clear()
                                    try {
                                        if (extractionJob?.isActive == false) {
                                            throw ExtractionCancelledException()
                                        }
                                        val bytesRead = Os.read(clientData, buffer)
                                        bytesProcessed += bytesRead
                                        val progress = if (totalBytes > 0) (bytesProcessed * 100 / totalBytes).toInt() else 0
                                        if (progress > lastProgress) {
                                            lastProgress = progress
                                            updateProgress(progress)
                                        }
                                        buffer.flip()
                                        return buffer
                                    } catch (e: ExtractionCancelledException) {
                                        throw e
                                    } catch (e: Exception) {
                                        Log.e("ExtractArchiveService", "Read error", e)
                                    }
                                    return null
                                }

                            })

                        Archive.readSetSkipCallback(
                            archive,
                            object : Archive.SkipCallback<FileDescriptor> {
                                override fun onSkip(
                                    archive: Long,
                                    clientData: FileDescriptor,
                                    request: Long
                                ): Long {
                                    if (request <= 0L) return 0L
                                    try {
                                        val before = Os.lseek(clientData, 0L, OsConstants.SEEK_CUR)
                                        val after = Os.lseek(clientData, request, OsConstants.SEEK_CUR)
                                        return (after - before).coerceAtLeast(0L)
                                    } catch (e: Exception) {
                                        Log.e("ExtractArchiveService", "Skip error", e)
                                    }
                                    return -1L
                                }
                            })

                        Archive.readSetSeekCallback(
                            archive,
                            object : Archive.SeekCallback<FileDescriptor> {
                                override fun onSeek(
                                    archive: Long,
                                    clientData: FileDescriptor,
                                    offset: Long,
                                    whence: Int
                                ): Long {
                                    try {
                                        return Os.lseek(clientData, offset, whence)
                                    } catch (e: Exception) {
                                        Log.e("ExtractArchiveService", "Seek error", e)
                                    }
                                    return -1L
                                }
                            })

                        Archive.readOpen1(archive)
                        val directories = mutableListOf<DirectoryInfo>()

                        val canonicalDstPath = destinationDir.canonicalPath
                        val itemsSet = itemsToExtract?.takeIf { it.isNotEmpty() }
                            ?.map { it.replace("\\", "/").removeSuffix("/") }
                            ?.toSet()
                        var extractedAny = false
                        var entry = Archive.readNextHeader(archive)
                        while (entry != 0L) {
                            val entryPath = getEntryPath(entry)
                            if (entryPath.isBlank() || !shouldExtractEntry(entryPath, itemsSet)) {
                                entry = Archive.readNextHeader(archive)
                                continue
                            }
                            val fileType = ArchiveEntry.filetype(entry)
                            val isDirEntry = entryPath.endsWith("/") || fileType == ArchiveEntry.AE_IFDIR
                            val isRegEntry = fileType == ArchiveEntry.AE_IFREG
                            val hasLinkTarget = ArchiveEntry.symlink(entry)?.isNotEmpty() == true ||
                                ArchiveEntry.hardlink(entry)?.isNotEmpty() == true
                            if ((!isDirEntry && !isRegEntry) || hasLinkTarget) {
                                entry = Archive.readNextHeader(archive)
                                continue
                            }
                            extractedAny = true
                            progressReporter.onFileStarted(entryPath)
                            val outputFile = runBlocking {
                                conflictState.resolveTarget(
                                    destinationDir = destinationDir,
                                    destinationCanonical = canonicalDstPath,
                                    relativePath = entryPath,
                                    isDirectory = isDirEntry,
                                    session = session
                                )
                            }
                            if (outputFile == null) {
                                entry = Archive.readNextHeader(archive)
                                continue
                            }
                            guard?.onEntryStarted()

                            val lastModifiedTime = if (ArchiveEntry.mtimeIsSet(entry)) {
                                ArchiveEntry.mtime(entry) * 1000
                            } else {
                                System.currentTimeMillis()
                            }

                            if (isDirEntry) {
                                directories.add(DirectoryInfo(outputFile.path, lastModifiedTime))
                            } else {
                                val existedBefore = outputFile.exists()
                                BufferedOutputStream(outputFile.outputStream()).use { outputStream ->
                                    if (!existedBefore) {
                                        session.recordCreatedFile(outputFile)
                                    }
                                    while (true) {
                                        readBuffer.clear()
                                        Archive.readData(archive, readBuffer)
                                        val bytesRead = readBuffer.position()

                                        if (bytesRead <= 0) break

                                        readBuffer.flip()
                                        readBuffer.get(writeBuffer, 0, bytesRead)
                                        outputStream.write(writeBuffer, 0, bytesRead)
                                        guard?.onBytesWritten(bytesRead)
                                    }
                                }
                                outputFile.setLastModified(lastModifiedTime)
                            }
                            entry = Archive.readNextHeader(archive)
                        }
                        if (itemsSet != null && !extractedAny) {
                            return false
                        }
                        FileUtils.setLastModifiedTime(directories)
                        scanForNewFiles(destinationDir)
                        showCompletionNotification(destinationDir)
                        EventBus.emit(AppEvent.ExtractionComplete(destinationDir.absolutePath, currentTaskId))
                        
                        return true
                    } catch (e: Exception) {
                        if (e is ZipLimitExceededException) {
                            throw e
                        } else if (e is CancellationException) {
                            throw e
                        } else if (ExtractionSupport.isCancelled(e) || extractionJob?.isActive == false) {
                            throw CancellationException("Cancelled")
                        } else {
                            e.printStackTrace()
                            // Fallback
                        }
                        return false
                    } finally {
                        if (archive != 0L) {
                            Archive.free(archive)
                        }
                    }
                }
            }
        } catch (e: ZipLimitExceededException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
    }

    private fun tryApacheCommonsCompress(
        file: File,
        destinationDir: File,
        itemsToExtract: ArrayList<String>? = null,
        session: TrackedExtractionSession,
        conflictState: ExtractionConflictState,
        guard: ExtractionGuard? = null
    ): Boolean {
        try {
            BufferedInputStream(FileInputStream(file)).use { bis ->
                val ais: ArchiveInputStream<out org.apache.commons.compress.archivers.ArchiveEntry> = ArchiveStreamFactory().createArchiveInputStream(bis)
                ais.use { input ->
                    val canonicalDstPath = destinationDir.canonicalPath
                    val itemsSet = itemsToExtract?.takeIf { it.isNotEmpty() }
                        ?.map { it.replace("\\", "/").removeSuffix("/") }
                        ?.toSet()
                    var extractedAny = false
                    val directories = mutableListOf<DirectoryInfo>()
                    val totalBytes = file.length()
                    var bytesRead = 0L
                    var lastProgress = -1
                    val buffer = ByteArray(65536)
                    var entry = input.nextEntry
                    while (entry != null) {
                        if (extractionJob?.isActive == false) {
                            throw CancellationException("Cancelled")
                        }
                        if (isSpecialOrLinkEntry(entry) || !shouldExtractEntry(entry.name, itemsSet) || !input.canReadEntryData(entry)) {
                            entry = input.nextEntry
                            continue
                        }
                        extractedAny = true
                        progressReporter.onFileStarted(entry.name)
                        val outputFile = runBlocking {
                            conflictState.resolveTarget(
                                destinationDir = destinationDir,
                                destinationCanonical = canonicalDstPath,
                                relativePath = entry.name,
                                isDirectory = entry.isDirectory,
                                session = session
                            )
                        }
                        if (outputFile == null) {
                            entry = input.nextEntry
                            continue
                        }
                        guard?.onEntryStarted()

                        if (entry.isDirectory) {
                            val lastModified = if (entry.lastModifiedDate.time > 0) entry.lastModifiedDate.time else System.currentTimeMillis()
                            directories.add(DirectoryInfo(outputFile.path, lastModified))
                        } else {
                            val existedBefore = outputFile.exists()
                            BufferedOutputStream(FileOutputStream(outputFile)).use { output ->
                                if (!existedBefore) {
                                    session.recordCreatedFile(outputFile)
                                }
                                var n: Int
                                while (input.read(buffer).also { n = it } != -1) {
                                    if (extractionJob?.isActive == false) {
                                        throw CancellationException("Cancelled")
                                    }
                                    output.write(buffer, 0, n)
                                    guard?.onBytesWritten(n)
                                    bytesRead += n
                                    if (totalBytes > 0) {
                                        val progress = (bytesRead * 100 / totalBytes).toInt().coerceAtMost(100)
                                        if (progress > lastProgress) {
                                            lastProgress = progress
                                            updateProgress(progress)
                                        }
                                    }
                                }
                            }
                            if (entry.lastModifiedDate.time > 0) {
                                outputFile.setLastModified(entry.lastModifiedDate.time)
                            }
                        }
                        entry = input.nextEntry
                    }
                    if (itemsSet != null && !extractedAny) {
                        return false
                    }
                    FileUtils.setLastModifiedTime(directories)
                    scanForNewFiles(destinationDir)
                    showCompletionNotification(destinationDir)
                    EventBus.emit(AppEvent.ExtractionComplete(destinationDir.absolutePath, currentTaskId))
                    return true
                }
            }
        } catch (e: ZipLimitExceededException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
    }

    private fun isSpecialOrLinkEntry(entry: org.apache.commons.compress.archivers.ArchiveEntry): Boolean {
        return when (entry) {
            is TarArchiveEntry -> entry.isSymbolicLink || entry.isLink || (!entry.isDirectory && !entry.isFile)
            is org.apache.commons.compress.archivers.zip.ZipArchiveEntry -> entry.isUnixSymlink
            is org.apache.commons.compress.archivers.cpio.CpioArchiveEntry ->
                entry.isSymbolicLink || entry.isCharacterDevice || entry.isBlockDevice || entry.isPipe || entry.isSocket
            else -> false
        }
    }

    private fun getEntryPath(entry: Long): String {
        val utf8Path = ArchiveEntry.pathnameUtf8(entry)
        val defaultPath = ArchiveEntry.pathname(entry)

        return when {
            utf8Path != null -> utf8Path
            defaultPath != null -> String(defaultPath, StandardCharsets.UTF_8)
            else -> ""
        }
    }

    private suspend fun extractTarArchive(
        file: File,
        password: String?,
        useAppNameDir: Boolean,
        destinationPath: String?,
        bypassZipLimits: Boolean = false,
        createSubfolder: Boolean = true
    ) {
        val parentDir = resolveParentDir(file, useAppNameDir, destinationPath)
        if (!ExtractionSupport.isWritableDirectory(parentDir)) {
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
        val conflictState = createConflictState(resolvedDest.isSubfolderCreated, protectedSourcePaths)
        val guard = createExtractionGuard(file, destinationDir, bypassZipLimits)

        try {
            val totalBytes = file.length()
            var bytesRead = 0L
            val buffer = ByteArray(65536)
            val directories = mutableListOf<DirectoryInfo>()
            var lastProgress = -1
            val canonicalDstPath = destinationDir.canonicalPath

            TarArchiveInputStream(BufferedInputStream(FileInputStream(file))).use { tarInput ->
                var entry: TarArchiveEntry? = tarInput.nextEntry
                while (entry != null) {
                    if (extractionJob?.isActive == false) {
                        throw ExtractionCancelledException()
                    }
                    if (!entry.isDirectory && !entry.isFile) {
                        entry = tarInput.nextEntry
                        continue
                    }
                    progressReporter.onFileStarted(entry.name)
                    val outputFile = conflictState.resolveTarget(
                        destinationDir = destinationDir,
                        destinationCanonical = canonicalDstPath,
                        relativePath = entry.name,
                        isDirectory = entry.isDirectory,
                        session = session
                    )
                    if (outputFile == null) {
                        entry = tarInput.nextEntry
                        continue
                    }
                    guard.onEntryStarted()

                    if (entry.isDirectory) {
                        val lastModified = if (entry.modTime.time > 0) entry.modTime.time else System.currentTimeMillis()
                        directories.add(DirectoryInfo(outputFile.path, lastModified))
                    } else {
                        val existedBefore = outputFile.exists()
                        BufferedOutputStream(FileOutputStream(outputFile)).use { output ->
                            if (!existedBefore) {
                                session.recordCreatedFile(outputFile)
                            }
                            var n: Int
                            while (tarInput.read(buffer).also { n = it } != -1) {
                                if (extractionJob?.isActive == false) {
                                    throw ExtractionCancelledException()
                                }
                                output.write(buffer, 0, n)
                                guard.onBytesWritten(n)
                                bytesRead += n
                                val progress = if (totalBytes > 0) (bytesRead * 100 / totalBytes).toInt() else 0
                                if (progress > lastProgress) {
                                    lastProgress = progress
                                    updateProgress(progress)
                                }
                            }
                        }
                        if (entry.modTime.time > 0) {
                            outputFile.setLastModified(entry.modTime.time)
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
            session.discardOnFailure()
            emitLimitExceeded(
                errorMessage = e.message ?: getString(R.string.general_error_msg),
                file = file,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = null,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder
            )
        } catch (e: ExtractionCancelledException) {
            session.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
        } catch (e: IOException) {
            if (e.message == "Cancelled" || extractionJob?.isActive == false) {
                session.discardOnFailure()
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                stopForegroundService()
                return
            }
            e.printStackTrace()
            try {
                session.discardOnFailure()
                if (tryLibArchiveAndroid(
                        file,
                        destinationDir,
                        null,
                        session,
                        createConflictState(resolvedDest.isSubfolderCreated, protectedSourcePaths),
                        createExtractionGuard(file, destinationDir, bypassZipLimits)
                    )
                ) return
                session.discardOnFailure()
                if (tryApacheCommonsCompress(
                        file,
                        destinationDir,
                        null,
                        session,
                        createConflictState(resolvedDest.isSubfolderCreated, protectedSourcePaths),
                        createExtractionGuard(file, destinationDir, bypassZipLimits)
                    )
                ) return
            } catch (e: ZipLimitExceededException) {
                session.discardOnFailure()
                emitLimitExceeded(
                    errorMessage = e.message ?: getString(R.string.general_error_msg),
                    file = file,
                    password = password,
                    destinationPath = destinationPath,
                    itemsToExtract = null,
                    useAppNameDir = useAppNameDir,
                    createSubfolder = createSubfolder
                )
                return
            } catch (c: CancellationException) {
                session.discardOnFailure()
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                stopForegroundService()
                return
            }
            session.discardOnFailure()
            if (extractionJob?.isActive == false) return
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        }
    }

    private suspend fun tryExtractZipWithSevenZip(
        file: File,
        password: String?,
        useAppNameDir: Boolean,
        destinationPath: String?,
        itemsToExtract: ArrayList<String>?,
        bypassZipLimits: Boolean = false,
        createSubfolder: Boolean = true
    ): Boolean {
        var session: TrackedExtractionSession? = null
        try {
            val parentDir = resolveParentDir(file, useAppNameDir, destinationPath)
            if (!ExtractionSupport.isWritableDirectory(parentDir)) {
                val errorMessage = getString(R.string.destination_not_writable)
                showErrorNotification(errorMessage)
                EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                stopForegroundService()
                return true
            }

            val resolvedDest = ExtractionSupport.resolveExtractionDestination(parentDir, file, createSubfolder)
            val destinationDir = resolvedDest.outputDir
            val protectedSourcePaths = MultipartArchiveHelper.resolveProtectedSourcePaths(file)
            session = TrackedExtractionSession(
                destinationDir = destinationDir,
                isSharedParent = !resolvedDest.isSubfolderCreated,
                protectedSourcePaths = protectedSourcePaths
            )
            val conflictState = createConflictState(resolvedDest.isSubfolderCreated, protectedSourcePaths)
            val guard = createExtractionGuard(file, destinationDir, bypassZipLimits)
            sevenZipFailure = null

            val success = trySevenZip(file, destinationDir, password, itemsToExtract, session, conflictState, protectedSourcePaths, guard)
            if (success) {
                if (useAppNameDir) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
                return true
            }
            session.discardOnFailure()
            return false
        } catch (e: ZipLimitExceededException) {
            session?.discardOnFailure()
            emitLimitExceeded(
                errorMessage = e.message ?: getString(R.string.general_error_msg),
                file = file,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder
            )
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            session?.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
            return true
        } catch (e: CancellationException) {
            session?.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
            return true
        } catch (e: FatalExtractionException) {
            session?.discardOnFailure()
            val errorMessage = e.message ?: getString(R.string.general_error_msg)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
            return true
        } catch (_: Exception) {
            session?.discardOnFailure()
            return false
        }
    }

    private suspend fun extractZipArchive(
        file: File,
        password: String?,
        useAppNameDir: Boolean,
        destinationPath: String?,
        itemsToExtract: ArrayList<String>?,
        bypassZipLimits: Boolean = false,
        createSubfolder: Boolean = true
    ) {
        var session: TrackedExtractionSession? = null
        var completed = false
        try {
            val zipFile = ZipFile(file)

            if (!password.isNullOrEmpty()) {
                zipFile.setPassword(password.toCharArray())
            }

            val parentDir = resolveParentDir(file, useAppNameDir, destinationPath)
            if (!ExtractionSupport.isWritableDirectory(parentDir)) {
                val errorMessage = getString(R.string.destination_not_writable)
                showErrorNotification(errorMessage)
                EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                stopForegroundService()
                return
            }

            val resolvedDest = ExtractionSupport.resolveExtractionDestination(parentDir, file, createSubfolder)
            val finalDestinationDir = resolvedDest.outputDir
            val protectedSourcePaths = MultipartArchiveHelper.resolveProtectedSourcePaths(file)
            session = TrackedExtractionSession(
                destinationDir = finalDestinationDir,
                isSharedParent = !resolvedDest.isSubfolderCreated,
                protectedSourcePaths = protectedSourcePaths
            )
            val conflictState = createConflictState(resolvedDest.isSubfolderCreated, protectedSourcePaths)

            zipFile.isRunInThread = true
            val directories = mutableListOf<DirectoryInfo>()
            val unzipParameters = ZipSecurityHelper.createSafeUnzipParameters()
            val initialAvailableBytes = ZipSecurityHelper.getAvailableBytes(finalDestinationDir)

            if (!resolvedDest.isSubfolderCreated) {
                // Direct extraction into parentDir: per-entry streaming with conflict resolution & tracking
                val headersToExtract = if (!itemsToExtract.isNullOrEmpty()) {
                    val itemsSet = itemsToExtract.map { it.replace("\\", "/").removeSuffix("/") }.toSet()
                    zipFile.fileHeaders.filter { header -> shouldExtractEntry(header.fileName, itemsSet) }.also {
                        if (it.isEmpty()) {
                            val errorMessage = getString(R.string.general_error_msg)
                            showErrorNotification(errorMessage)
                            EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                            return
                        }
                    }
                } else {
                    zipFile.fileHeaders
                }

                validateZipEntries(headersToExtract, finalDestinationDir, bypassLimits = bypassZipLimits)
                val guard = createExtractionGuard(file, finalDestinationDir, bypassZipLimits)
                val canonicalDstPath = finalDestinationDir.canonicalPath
                val totalSize = headersToExtract.sumOf { if (!it.isDirectory) it.uncompressedSize.coerceAtLeast(0L) else 0L }
                var totalExtractedBytes = 0L
                var lastProgress = -1
                val buffer = ByteArray(65536)

                for (header in headersToExtract) {
                    if (extractionJob?.isActive == false || !kotlinx.coroutines.currentCoroutineContext().isActive) {
                        throw ExtractionCancelledException()
                    }
                    if (ZipSecurityHelper.isSymbolicLink(header)) continue

                    progressReporter.onFileStarted(header.fileName)
                    val targetFile = conflictState.resolveTarget(
                        destinationDir = finalDestinationDir,
                        destinationCanonical = canonicalDstPath,
                        relativePath = header.fileName,
                        isDirectory = header.isDirectory,
                        session = session
                    ) ?: continue
                    guard.onEntryStarted()

                    if (header.isDirectory) {
                        val lastModified = if (header.lastModifiedTime > 0) header.lastModifiedTimeEpoch else System.currentTimeMillis()
                        directories.add(DirectoryInfo(targetFile.path, lastModified))
                    } else {
                        val existedBefore = targetFile.exists()
                        try {
                            GuardedInputStream(zipFile.getInputStream(header), guard).use { input ->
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
                scanForNewFiles(finalDestinationDir)
                showCompletionNotification(finalDestinationDir)
                EventBus.emit(AppEvent.ExtractionComplete(finalDestinationDir.absolutePath, currentTaskId))
                if (useAppNameDir) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
                return
            }

            if (itemsToExtract != null && itemsToExtract.isNotEmpty()) {
                val itemsSet = itemsToExtract.map { it.replace("\\", "/").removeSuffix("/") }.toSet()
                val headersToExtract = zipFile.fileHeaders.filter { header ->
                    shouldExtractEntry(header.fileName, itemsSet)
                }
                if (headersToExtract.isEmpty()) {
                    val errorMessage = getString(R.string.general_error_msg)
                    showErrorNotification(errorMessage)
                    EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                    return
                }
                validateZipEntries(headersToExtract, finalDestinationDir, bypassLimits = bypassZipLimits)
                finalDestinationDir.mkdirs()
                for (fileHeader in headersToExtract) {
                    if (fileHeader.isDirectory) {
                        val destFile = File(finalDestinationDir, fileHeader.fileName)
                        val directoryPath = destFile.path
                        val lastModified = if (fileHeader.lastModifiedTime > 0) fileHeader.lastModifiedTimeEpoch else System.currentTimeMillis()
                        directories.add(DirectoryInfo(directoryPath, lastModified))
                    }
                }
                val totalUncompressedSize = headersToExtract.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
                var cumulativeBytesWritten = 0L
                var lastProgress = -1
                val totalInputBytes = ZipSecurityHelper.computeInputSize(file)
                for ((index, header) in headersToExtract.withIndex()) {
                    zipFile.extractFile(header, finalDestinationDir.absolutePath, unzipParameters)

                    progressMonitor = zipFile.progressMonitor
                    while (!progressMonitor!!.state.equals(ProgressMonitor.State.READY)) {
                        ZipSecurityHelper.checkRuntimeLimits(
                            cumulativeBytesWritten + progressMonitor!!.workCompleted,
                            finalDestinationDir,
                            initialAvailableBytes = initialAvailableBytes,
                            bypassLimits = bypassZipLimits,
                            totalInputBytes = totalInputBytes
                        )?.let { limitError ->
                            abortZipExtractionForLimit(progressMonitor!!, session, limitError)
                        }
                        if (progressMonitor!!.state.equals(ProgressMonitor.State.BUSY)) {
                            val percentDone = if (totalUncompressedSize > 0L) {
                                (((cumulativeBytesWritten + progressMonitor!!.workCompleted) * 100) / totalUncompressedSize).toInt().coerceIn(0, 100)
                            } else {
                                ((index * 100 + progressMonitor!!.percentDone) / headersToExtract.size).coerceIn(0, 100)
                            }
                            val activeFile = progressMonitor!!.fileName?.takeIf { it.isNotBlank() } ?: header.fileName
                            if (percentDone > lastProgress) {
                                lastProgress = percentDone
                            }
                            progressReporter.onProgress(lastProgress.coerceAtLeast(0), activeFile)
                        }
                        kotlinx.coroutines.delay(100)
                    }
                    cumulativeBytesWritten += progressMonitor!!.workCompleted
                    if (progressMonitor!!.result == ProgressMonitor.Result.CANCELLED) {
                        break
                    } else if (progressMonitor!!.result == ProgressMonitor.Result.ERROR) {
                        throw progressMonitor!!.exception
                    }
                }
            } else {
                validateZipEntries(zipFile.fileHeaders, finalDestinationDir, bypassLimits = bypassZipLimits)
                finalDestinationDir.mkdirs()
                for (fileHeader in zipFile.fileHeaders) {
                    if (fileHeader.isDirectory) {
                        val destFile = File(finalDestinationDir, fileHeader.fileName)
                        val directoryPath = destFile.path
                        val lastModified = if (fileHeader.lastModifiedTime > 0) fileHeader.lastModifiedTimeEpoch else System.currentTimeMillis()
                        directories.add(DirectoryInfo(directoryPath, lastModified))
                    }
                }
                val totalInputBytes = ZipSecurityHelper.computeInputSize(file)
                zipFile.extractAll(finalDestinationDir.absolutePath, unzipParameters)

                progressMonitor = zipFile.progressMonitor
                var lastProgress = -1
                while (!progressMonitor!!.state.equals(ProgressMonitor.State.READY)) {
                    ZipSecurityHelper.checkRuntimeLimits(
                        progressMonitor!!.workCompleted,
                        finalDestinationDir,
                        initialAvailableBytes = initialAvailableBytes,
                        bypassLimits = bypassZipLimits,
                        totalInputBytes = totalInputBytes
                    )?.let { limitError ->
                        abortZipExtractionForLimit(progressMonitor!!, session, limitError)
                    }
                    if (progressMonitor!!.state.equals(ProgressMonitor.State.BUSY)) {
                        val percentDone = (progressMonitor!!.percentDone)
                        val activeFile = progressMonitor!!.fileName
                        if (percentDone > lastProgress) {
                            lastProgress = percentDone
                        }
                        progressReporter.onProgress(lastProgress.coerceAtLeast(0), activeFile)
                    }
                    kotlinx.coroutines.delay(100)
                }
            }

            if (progressMonitor!!.result == ProgressMonitor.Result.CANCELLED) {
                session.discardOnFailure()
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            } else if (progressMonitor!!.result == ProgressMonitor.Result.SUCCESS) {
                completed = true
                FileUtils.setLastModifiedTime(directories)
                scanForNewFiles(finalDestinationDir)
                showCompletionNotification(finalDestinationDir)
                EventBus.emit(AppEvent.ExtractionComplete(finalDestinationDir.absolutePath, currentTaskId))

                if (useAppNameDir) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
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

        } catch (e: ExtractionCancelledException) {
            session?.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
        } catch (e: ZipLimitExceededException) {
            session?.discardOnFailure()
            emitLimitExceeded(
                errorMessage = e.message ?: getString(R.string.general_error_msg),
                file = file,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            session?.discardOnFailure()
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
        } catch (e: ZipException) {
            e.printStackTrace()
            if (e.type == ZipException.Type.UNKNOWN_COMPRESSION_METHOD && session != null) {
                try {
                    val isSubfolder = !session.isSharedParent
                    val protectedPaths = MultipartArchiveHelper.resolveProtectedSourcePaths(file)
                    session.discardOnFailure()
                    if (tryLibArchiveAndroid(
                            file,
                            session.destinationDir,
                            itemsToExtract,
                            session,
                            createConflictState(isSubfolder, protectedPaths),
                            createExtractionGuard(file, session.destinationDir, bypassZipLimits)
                        )
                    ) {
                        completed = true
                        return
                    }
                    session.discardOnFailure()
                    if (tryApacheCommonsCompress(
                            file,
                            session.destinationDir,
                            itemsToExtract,
                            session,
                            createConflictState(isSubfolder, protectedPaths),
                            createExtractionGuard(file, session.destinationDir, bypassZipLimits)
                        )
                    ) {
                        completed = true
                        return
                    }
                } catch (limitEx: ZipLimitExceededException) {
                    session.discardOnFailure()
                    emitLimitExceeded(
                        errorMessage = limitEx.message ?: getString(R.string.general_error_msg),
                        file = file,
                        password = password,
                        destinationPath = destinationPath,
                        itemsToExtract = itemsToExtract,
                        useAppNameDir = useAppNameDir,
                        createSubfolder = createSubfolder
                    )
                    return
                } catch (c: CancellationException) {
                    session.discardOnFailure()
                    EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                    return
                }
            }
            session?.discardOnFailure()

            val errorMessage = when (e.type) {
                ZipException.Type.WRONG_PASSWORD -> getString(R.string.wrong_password)
                ZipException.Type.UNKNOWN_COMPRESSION_METHOD -> getString(R.string.general_error_msg)
                ZipException.Type.UNSUPPORTED_ENCRYPTION -> getString(R.string.general_error_msg)
                else -> e.message ?: getString(R.string.general_error_msg)
            }
            if (extractionJob?.isActive == false) {
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            } else {
                showErrorNotification(errorMessage)
                EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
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

    private inner class OpenCallback(private val password: String?) : IArchiveOpenCallback, ICryptoGetTextPassword {
        override fun setCompleted(p0: Long?, p1: Long?) {}
        override fun setTotal(p0: Long?, p1: Long?) {}
        override fun cryptoGetTextPassword(): String {
            return password ?: ""
        }
    }

    private inner class ExtractCallback(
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
        private var totalSize: Long = 0
        private var extractedSize: Long = 0
        private var currentFileIndex: Int = -1
        private var currentUnpackedFile: File? = null
        private var currentItemFailed: Boolean = false
        private var currentEncrypted = false
        var hasUnsupportedMethod = false
        var hasError = false
        val directories = mutableListOf<DirectoryInfo>()
        private val dstDirCanonicalPath: String

        init {
            totalSize = 0L
            dstDirCanonicalPath = dstDir.canonicalPath
        }

        private var errorBroadcasted = false

        override fun setOperationResult(p0: ExtractOperationResult?) {
            try {
                uos?.flush()
                uos?.close()
            } catch (e: IOException) {
                currentItemFailed = true
                hasError = true
            } finally {
                uos = null
            }

            when (p0) {
                ExtractOperationResult.UNSUPPORTEDMETHOD -> {
                    hasUnsupportedMethod = true
                    hasError = true
                    cleanupCurrentFile()
                }
                ExtractOperationResult.WRONG_PASSWORD, ExtractOperationResult.DATAERROR, ExtractOperationResult.CRCERROR, ExtractOperationResult.UNAVAILABLE, ExtractOperationResult.HEADERS_ERROR, ExtractOperationResult.UNEXPECTED_END -> {
                    // Stop at the first failed item so that no further garbage is written. The caller deletes the output.
                    hasError = true
                    cleanupCurrentFile()
                    val failure = ExtractionSupport.classify(p0, currentEncrypted) ?: ExtractFailure.DAMAGED
                    throw ExtractionSupport.exceptionFor(failure)
                }
                ExtractOperationResult.UNKNOWN_OPERATION_RESULT -> {
                    hasError = true
                    cleanupCurrentFile()
                    if (!errorBroadcasted) {
                        errorBroadcasted = true
                    }
                }
                ExtractOperationResult.OK -> {
                    if (currentItemFailed) {
                        hasError = true
                        cleanupCurrentFile()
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
            return password ?: ""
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
            MainActivity.attachInternalNonce(this@ExtractArchiveService, this)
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

    private suspend fun abortZipExtractionForLimit(
        monitor: ProgressMonitor,
        session: TrackedExtractionSession,
        limitError: String
    ): Nothing {
        monitor.isCancelAllTasks = true
        val deadline = System.currentTimeMillis() + 5000L
        while (monitor.state != ProgressMonitor.State.READY && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(25)
        }
        session.discardOnFailure()
        throw ZipLimitExceededException(limitError)
    }

    private fun showLimitExceededNotification(event: AppEvent.ExtractionLimitExceeded) {
        stopForegroundService()
        val retryIntent = Intent(this, ExtractArchiveService::class.java).apply {
            putExtra(ServiceConstants.EXTRA_FILE_PATH, event.filePath)
            putExtra(ServiceConstants.EXTRA_PASSWORD, event.password)
            putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, event.destinationPath)
            putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, event.useAppNameDir)
            putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, event.createSubfolder)
            putExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, true)
            if (!event.itemsToExtract.isNullOrEmpty()) {
                putStringArrayListExtra(ServiceConstants.EXTRA_ITEMS_TO_EXTRACT, event.itemsToExtract)
            }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val retryPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 101, retryIntent, flags)
        } else {
            PendingIntent.getService(this, 101, retryIntent, flags)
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

    private class FatalExtractionException(message: String) : Exception(message)

    private class CancellationException(message: String) : Exception(message)
}