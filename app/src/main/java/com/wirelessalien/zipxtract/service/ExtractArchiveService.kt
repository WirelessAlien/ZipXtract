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
import com.wirelessalien.zipxtract.helper.ExtractionConflictHelper
import com.wirelessalien.zipxtract.helper.ExtractionProgressReporter
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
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
        val createSubfolder = intent?.getBooleanExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, true) ?: true
        val conflictPolicy = ExtractConflictPolicy.fromString(intent?.getStringExtra(ServiceConstants.EXTRA_CONFLICT_POLICY))
        val destinationPath = intent?.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)
        val itemsToExtract = intent?.getStringArrayListExtra(ServiceConstants.EXTRA_ITEMS_TO_EXTRACT)
        val bypassZipLimits = intent?.getBooleanExtra(ServiceConstants.EXTRA_BYPASS_ZIP_LIMITS, false) ?: false
        val taskIdExtra = intent?.getLongExtra(ServiceConstants.EXTRA_TASK_ID, -1L) ?: -1L
        var resolvedTaskId: Long? = if (taskIdExtra > 0L) taskIdExtra else null

        if (jobId == null && directFilePath.isNullOrEmpty()) {
            if (extractionJob?.isActive != true) {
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
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:ExtractArchiveWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filePath = if (jobId != null) {
                    val filesToExtract = fileOperationsDao.getFilesForJob(jobId)
                    if (filesToExtract.isEmpty()) {
                        fileOperationsDao.deleteFilesForJob(jobId)
                        return@launch
                    }
                    if (filesToExtract.size > 1) {
                        Log.w("ExtractArchiveService", "This service only supports single file extraction. Only the first file will be extracted.")
                    }
                    filesToExtract[0]
                } else {
                    directFilePath!!
                }

                extractArchive(filePath, password, useAppNameDir, destinationPath, itemsToExtract, bypassZipLimits, createSubfolder, conflictPolicy)
                if (jobId != null) {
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
        useAppNameDir: Boolean,
        destinationPath: String?,
        itemsToExtract: ArrayList<String>?,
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
        if (file.extension.equals("tar", ignoreCase = true)) {
            extractTarArchive(file, useAppNameDir, destinationPath, createSubfolder, conflictPolicy)
            return
        }
        val isZip = file.extension.equals("zip", ignoreCase = true)

        // Destination directory of this run. It did not exist before, so it is safe to delete on cancel or error.
        var createdDir: File? = null
        try {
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

            val baseFileName = file.nameWithoutExtension.ifEmpty { file.name }
            val destinationDir = ExtractionSupport.resolveDestinationDir(parentDir, baseFileName, createSubfolder)
            createdDir = destinationDir
            sevenZipFailure = null
            conflictEmitted = false

            var success = trySevenZip(
                file = file,
                destinationDir = destinationDir,
                password = password,
                itemsToExtract = itemsToExtract,
                useAppNameDir = useAppNameDir,
                destinationPath = destinationPath,
                bypassZipLimits = bypassZipLimits,
                createSubfolder = createSubfolder,
                conflictPolicy = conflictPolicy,
                format = if (isZip) ArchiveFormat.ZIP else archiveFormat
            )
            if (success) {
                if (useAppNameDir && !conflictEmitted) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
                return
            }

            ExtractionSupport.discard(destinationDir, createSubfolder)
            if (isZip) {
                extractZipArchive(file, password, useAppNameDir, destinationPath, itemsToExtract, bypassZipLimits, createSubfolder, conflictPolicy)
                return
            }
            success = tryLibArchiveAndroid(
                file = file,
                destinationDir = destinationDir,
                itemsToExtract = itemsToExtract,
                password = password,
                useAppNameDir = useAppNameDir,
                destinationPath = destinationPath,
                bypassZipLimits = bypassZipLimits,
                createSubfolder = createSubfolder,
                conflictPolicy = conflictPolicy
            )
            if (success) {
                if (useAppNameDir && !conflictEmitted) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
                return
            }

            ExtractionSupport.discard(destinationDir, createSubfolder)
            success = tryApacheCommonsCompress(
                file = file,
                destinationDir = destinationDir,
                itemsToExtract = itemsToExtract,
                password = password,
                useAppNameDir = useAppNameDir,
                destinationPath = destinationPath,
                bypassZipLimits = bypassZipLimits,
                createSubfolder = createSubfolder,
                conflictPolicy = conflictPolicy
            )
            if (success) {
                if (useAppNameDir && !conflictEmitted) {
                    FileUtils.deleteInternalFileIfNeeded(this, file)
                }
                return
            }

            ExtractionSupport.discard(destinationDir, createSubfolder)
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

        } catch (e: kotlinx.coroutines.CancellationException) {
            ExtractionSupport.discard(createdDir, createSubfolder)
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
        } catch (e: CancellationException) {
            // Operation cancelled, stop service
            ExtractionSupport.discard(createdDir, createSubfolder)
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
        } catch (e: ZipLimitExceededException) {
            ExtractionSupport.discard(createdDir, createSubfolder)
            val errorMessage = e.message ?: getString(R.string.general_error_msg)
            val event = AppEvent.ExtractionLimitExceeded(
                errorMessage = errorMessage,
                filePath = file.absolutePath,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                isMultipartZip = false,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder,
                conflictPolicy = conflictPolicy,
                taskId = currentTaskId
            )
            showLimitExceededNotification(event)
            EventBus.emit(event)
        } catch (e: Exception) {
            ExtractionSupport.discard(createdDir, createSubfolder)
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        }
    }

    private fun trySevenZip(
        file: File,
        destinationDir: File,
        password: String?,
        itemsToExtract: ArrayList<String>?,
        useAppNameDir: Boolean,
        destinationPath: String?,
        bypassZipLimits: Boolean,
        createSubfolder: Boolean,
        conflictPolicy: ExtractConflictPolicy,
        format: ArchiveFormat? = archiveFormat
    ): Boolean {
        var inStream: RandomAccessFileInStream? = null
        try {
            inStream = RandomAccessFileInStream(RandomAccessFile(file, "r"))
            val inArchive = SevenZip.openInArchive(format, inStream, OpenCallback(password))

            try {
                val selectedIndices: IntArray? = if (!itemsToExtract.isNullOrEmpty()) {
                    val itemsSet = itemsToExtract.map { it.removeSuffix("/") }.toSet()
                    val indices = mutableListOf<Int>()
                    val count = inArchive.numberOfItems
                    for (i in 0 until count) {
                        val path = inArchive.getStringProperty(i, PropID.PATH)?.replace("\\", "/")?.removeSuffix("/")
                        if (path != null && (itemsSet.contains(path) || itemsSet.any { selected -> path.startsWith("$selected/") })) {
                            indices.add(i)
                        }
                    }
                    indices.toIntArray()
                } else {
                    null
                }

                if (format == ArchiveFormat.ZIP) {
                    ZipSecurityHelper.validateSevenZipArchive(
                        inArchive = inArchive,
                        destinationDir = destinationDir,
                        bypassLimits = bypassZipLimits,
                        selectedIndices = selectedIndices
                    )
                }

                destinationDir.mkdirs()

                if (!createSubfolder && (conflictPolicy == ExtractConflictPolicy.ASK || conflictPolicy == ExtractConflictPolicy.REPLACE) && ExtractionSupport.hasExistingEntries(destinationDir)) {
                    val itemIndices = selectedIndices?.asSequence() ?: (0 until inArchive.numberOfItems).asSequence()
                    val scan = ExtractionSupport.scanEntryConflicts(
                        destinationDir,
                        itemIndices.mapNotNull { idx ->
                            if (SevenZipExtractHelper.isArchiveLink(inArchive, idx)) return@mapNotNull null
                            val rawPath = inArchive.getStringProperty(idx, PropID.PATH) ?: return@mapNotNull null
                            val isDir = java.lang.Boolean.TRUE == inArchive.getProperty(idx, PropID.IS_FOLDER)
                            rawPath to isDir
                        },
                        file.name
                    )
                    if (conflictPolicy == ExtractConflictPolicy.ASK && scan.conflictCount > 0) {
                        emitConflictEvent(
                            filePath = file.absolutePath,
                            password = password,
                            destinationPath = destinationPath,
                            itemsToExtract = itemsToExtract,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            bypassZipLimits = bypassZipLimits,
                            conflictCount = scan.conflictCount,
                            hasTypeMismatch = scan.hasTypeMismatch
                        )
                        stopForegroundService()
                        return true
                    } else if (conflictPolicy == ExtractConflictPolicy.REPLACE && scan.hasTypeMismatch) {
                        emitConflictEvent(
                            filePath = file.absolutePath,
                            password = password,
                            destinationPath = destinationPath,
                            itemsToExtract = itemsToExtract,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            bypassZipLimits = bypassZipLimits,
                            conflictCount = 1,
                            hasTypeMismatch = true,
                            typeMismatchMessage = getString(R.string.extract_type_mismatch_message, scan.firstMismatchPath ?: ""),
                            isTypeMismatchFailure = true
                        )
                        stopForegroundService()
                        return true
                    }
                }

                val extractCallback = ExtractCallback(
                    inArchive = inArchive,
                    dstDir = destinationDir,
                    password = password,
                    archiveName = file.name,
                    createSubfolder = createSubfolder,
                    conflictPolicy = conflictPolicy,
                    bypassZipLimits = bypassZipLimits,
                    enforceZipLimits = (format == ArchiveFormat.ZIP)
                )
                inArchive.extract(selectedIndices, false, extractCallback)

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
                ExtractionSupport.typeMismatchOf(e)?.let { throw it }
                ExtractionSupport.zipLimitExceededOf(e)?.let { throw it }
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
                inArchive.close()
            }
        } catch (e: TypeMismatchException) {
            emitConflictEvent(
                filePath = file.absolutePath,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder,
                bypassZipLimits = bypassZipLimits,
                conflictCount = 1,
                hasTypeMismatch = true,
                typeMismatchMessage = getString(R.string.extract_type_mismatch_message, e.entryPath),
                isTypeMismatchFailure = true
            )
            stopForegroundService()
            return true
        } catch (e: ZipLimitExceededException) {
            throw e
        } catch (e: ZipException) {
            throw FatalExtractionException(e.message ?: getString(R.string.general_error_msg))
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

    private fun scanLibArchiveConflicts(
        file: File,
        destinationDir: File,
        itemsSet: Set<String>?
    ): ConflictScanResult? {
        var archive: Long = 0
        return try {
            FileInputStream(file).use { fileInput ->
                val fileDescriptor = fileInput.fd
                archive = Archive.readNew()
                Archive.setCharset(
                    archive,
                    StandardCharsets.UTF_8.name().toByteArray(StandardCharsets.UTF_8)
                )
                Archive.readSupportFilterAll(archive)
                Archive.readSupportFormatAll(archive)

                val buffer = ByteBuffer.allocateDirect(65536)
                Archive.readSetCallbackData(archive, fileDescriptor)
                Archive.readSetReadCallback(
                    archive,
                    object : Archive.ReadCallback<FileDescriptor> {
                        override fun onRead(archive: Long, clientData: FileDescriptor): ByteBuffer? {
                            buffer.clear()
                            return try {
                                if (extractionJob?.isActive == false) {
                                    throw ExtractionCancelledException()
                                }
                                Os.read(clientData, buffer)
                                buffer.flip()
                                buffer
                            } catch (e: ExtractionCancelledException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                    })
                Archive.readSetSkipCallback(
                    archive,
                    object : Archive.SkipCallback<FileDescriptor> {
                        override fun onSkip(archive: Long, clientData: FileDescriptor, request: Long): Long {
                            return try {
                                Os.lseek(clientData, request, OsConstants.SEEK_CUR)
                            } catch (_: Exception) {
                                0
                            }
                        }
                    })
                Archive.readSetSeekCallback(
                    archive,
                    object : Archive.SeekCallback<FileDescriptor> {
                        override fun onSeek(archive: Long, clientData: FileDescriptor, offset: Long, whence: Int): Long {
                            return try {
                                Os.lseek(clientData, offset, whence)
                            } catch (_: Exception) {
                                0
                            }
                        }
                    })

                Archive.readOpen1(archive)
                val entries = mutableListOf<Pair<String, Boolean>>()
                var entry = Archive.readNextHeader(archive)
                while (entry != 0L) {
                    val entryPath = getEntryPath(entry)
                    if (entryPath.isNotBlank() && shouldExtractEntry(entryPath, itemsSet)) {
                        entries.add(entryPath to entryPath.endsWith("/"))
                    }
                    entry = Archive.readNextHeader(archive)
                }
                ExtractionSupport.scanEntryConflicts(destinationDir, entries.asSequence(), file.name)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            if (archive != 0L) {
                Archive.free(archive)
            }
        }
    }

    private fun tryLibArchiveAndroid(
        file: File,
        destinationDir: File,
        itemsToExtract: ArrayList<String>? = null,
        password: String? = null,
        useAppNameDir: Boolean = false,
        destinationPath: String? = null,
        bypassZipLimits: Boolean = false,
        createSubfolder: Boolean = true,
        conflictPolicy: ExtractConflictPolicy = ExtractConflictPolicy.ASK
    ): Boolean {
        try {
            val itemsSet = itemsToExtract?.takeIf { it.isNotEmpty() }
                ?.map { it.replace("\\", "/").removeSuffix("/") }
                ?.toSet()

            if (!createSubfolder && (conflictPolicy == ExtractConflictPolicy.ASK || conflictPolicy == ExtractConflictPolicy.REPLACE) && ExtractionSupport.hasExistingEntries(destinationDir)) {
                val scan = scanLibArchiveConflicts(file, destinationDir, itemsSet)
                if (scan != null) {
                    if (conflictPolicy == ExtractConflictPolicy.ASK && scan.conflictCount > 0) {
                        emitConflictEvent(
                            filePath = file.absolutePath,
                            password = password,
                            destinationPath = destinationPath,
                            itemsToExtract = itemsToExtract,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            bypassZipLimits = bypassZipLimits,
                            conflictCount = scan.conflictCount,
                            hasTypeMismatch = scan.hasTypeMismatch
                        )
                        stopForegroundService()
                        return true
                    } else if (conflictPolicy == ExtractConflictPolicy.REPLACE && scan.hasTypeMismatch) {
                        emitConflictEvent(
                            filePath = file.absolutePath,
                            password = password,
                            destinationPath = destinationPath,
                            itemsToExtract = itemsToExtract,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            bypassZipLimits = bypassZipLimits,
                            conflictCount = 1,
                            hasTypeMismatch = true,
                            typeMismatchMessage = getString(R.string.extract_type_mismatch_message, scan.firstMismatchPath ?: ""),
                            isTypeMismatchFailure = true
                        )
                        stopForegroundService()
                        return true
                    }
                }
            }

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
                                    try {
                                        return Os.lseek(clientData, request, OsConstants.SEEK_CUR)
                                    } catch (e: Exception) {
                                        Log.e("ExtractArchiveService", "Skip error", e)
                                    }
                                    return 0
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
                                    return 0
                                }
                            })

                        Archive.readOpen1(archive)
                        val directories = mutableListOf<DirectoryInfo>()
                        val renamedDirs = mutableMapOf<String, String>()

                        val canonicalDstPath = destinationDir.canonicalPath
                        val safeDstPrefix = if (canonicalDstPath.endsWith(File.separator)) canonicalDstPath else canonicalDstPath + File.separator
                        var extractedAny = false
                        var entry = Archive.readNextHeader(archive)
                        while (entry != 0L) {
                            val entryPath = getEntryPath(entry)
                            if (entryPath.isBlank() || !shouldExtractEntry(entryPath, itemsSet)) {
                                entry = Archive.readNextHeader(archive)
                                continue
                            }
                            extractedAny = true
                            progressReporter.onFileStarted(entryPath)
                            val rawOutputFile = File(destinationDir, entryPath.replace('\\', '/'))
                            if (!rawOutputFile.canonicalPath.startsWith(safeDstPrefix) && rawOutputFile.canonicalPath != canonicalDstPath) {
                                throw IOException("Zip Slip detected: $entryPath")
                            }

                            val isDirEntry = entryPath.endsWith("/")
                            val outputFile = if (!createSubfolder) {
                                ExtractionSupport.resolveEntryTarget(destinationDir, entryPath, isDirEntry, conflictPolicy, renamedDirs)
                            } else {
                                rawOutputFile
                            }
                            if (outputFile == null) {
                                entry = Archive.readNextHeader(archive)
                                continue
                            }

                            val lastModifiedTime = if (ArchiveEntry.mtimeIsSet(entry)) {
                                ArchiveEntry.mtime(entry) * 1000
                            } else {
                                System.currentTimeMillis()
                            }

                            if (isDirEntry || outputFile.isDirectory) {
                                outputFile.mkdirs()
                                directories.add(DirectoryInfo(outputFile.path, lastModifiedTime))
                            } else {
                                outputFile.parentFile?.mkdirs()
                                BufferedOutputStream(outputFile.outputStream()).use { outputStream ->
                                    while (true) {
                                        readBuffer.clear()
                                        Archive.readData(archive, readBuffer)
                                        val bytesRead = readBuffer.position()

                                        if (bytesRead <= 0) break

                                        readBuffer.flip()
                                        readBuffer.get(writeBuffer, 0, bytesRead)
                                        outputStream.write(writeBuffer, 0, bytesRead)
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
                    } catch (e: TypeMismatchException) {
                        ExtractionSupport.discard(destinationDir, createSubfolder)
                        emitConflictEvent(
                            filePath = file.absolutePath,
                            password = password,
                            destinationPath = destinationPath,
                            itemsToExtract = itemsToExtract,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            bypassZipLimits = bypassZipLimits,
                            conflictCount = 1,
                            hasTypeMismatch = true,
                            typeMismatchMessage = getString(R.string.extract_type_mismatch_message, e.entryPath),
                            isTypeMismatchFailure = true
                        )
                        stopForegroundService()
                        return true
                    } catch (e: Exception) {
                        if (e is CancellationException) {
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
        } catch (e: TypeMismatchException) {
            ExtractionSupport.discard(destinationDir, createSubfolder)
            emitConflictEvent(
                filePath = file.absolutePath,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder,
                bypassZipLimits = bypassZipLimits,
                conflictCount = 1,
                hasTypeMismatch = true,
                typeMismatchMessage = getString(R.string.extract_type_mismatch_message, e.entryPath),
                isTypeMismatchFailure = true
            )
            stopForegroundService()
            return true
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
        password: String? = null,
        useAppNameDir: Boolean = false,
        destinationPath: String? = null,
        bypassZipLimits: Boolean = false,
        createSubfolder: Boolean = true,
        conflictPolicy: ExtractConflictPolicy = ExtractConflictPolicy.ASK
    ): Boolean {
        try {
            val itemsSet = itemsToExtract?.takeIf { it.isNotEmpty() }
                ?.map { it.replace("\\", "/").removeSuffix("/") }
                ?.toSet()

            if (!createSubfolder && (conflictPolicy == ExtractConflictPolicy.ASK || conflictPolicy == ExtractConflictPolicy.REPLACE) && ExtractionSupport.hasExistingEntries(destinationDir)) {
                val scan = BufferedInputStream(FileInputStream(file)).use { scanBis ->
                    val scanAis: ArchiveInputStream<out org.apache.commons.compress.archivers.ArchiveEntry> = ArchiveStreamFactory().createArchiveInputStream(scanBis)
                    scanAis.use { scanInput ->
                        val entries = sequence {
                            var e = scanInput.nextEntry
                            while (e != null) {
                                if (shouldExtractEntry(e.name, itemsSet) && scanInput.canReadEntryData(e)) {
                                    yield(e.name to e.isDirectory)
                                }
                                e = scanInput.nextEntry
                            }
                        }
                        ExtractionSupport.scanEntryConflicts(destinationDir, entries, file.name)
                    }
                }
                if (conflictPolicy == ExtractConflictPolicy.ASK && scan.conflictCount > 0) {
                    emitConflictEvent(
                        filePath = file.absolutePath,
                        password = password,
                        destinationPath = destinationPath,
                        itemsToExtract = itemsToExtract,
                        useAppNameDir = useAppNameDir,
                        createSubfolder = createSubfolder,
                        bypassZipLimits = bypassZipLimits,
                        conflictCount = scan.conflictCount,
                        hasTypeMismatch = scan.hasTypeMismatch
                    )
                    stopForegroundService()
                    return true
                } else if (conflictPolicy == ExtractConflictPolicy.REPLACE && scan.hasTypeMismatch) {
                    emitConflictEvent(
                        filePath = file.absolutePath,
                        password = password,
                        destinationPath = destinationPath,
                        itemsToExtract = itemsToExtract,
                        useAppNameDir = useAppNameDir,
                        createSubfolder = createSubfolder,
                        bypassZipLimits = bypassZipLimits,
                        conflictCount = 1,
                        hasTypeMismatch = true,
                        typeMismatchMessage = getString(R.string.extract_type_mismatch_message, scan.firstMismatchPath ?: ""),
                        isTypeMismatchFailure = true
                    )
                    stopForegroundService()
                    return true
                }
            }

            BufferedInputStream(FileInputStream(file)).use { bis ->
                val ais: ArchiveInputStream<out org.apache.commons.compress.archivers.ArchiveEntry> = ArchiveStreamFactory().createArchiveInputStream(bis)
                ais.use { input ->
                    val canonicalDstPath = destinationDir.canonicalPath
                    val safeDstPrefix = if (canonicalDstPath.endsWith(File.separator)) canonicalDstPath else canonicalDstPath + File.separator
                    var extractedAny = false
                    val directories = mutableListOf<DirectoryInfo>()
                    val renamedDirs = mutableMapOf<String, String>()
                    val buffer = ByteArray(65536)
                    var entry = input.nextEntry
                    while (entry != null) {
                        if (!shouldExtractEntry(entry.name, itemsSet) || !input.canReadEntryData(entry)) {
                            entry = input.nextEntry
                            continue
                        }
                        extractedAny = true
                        val rawOutputFile = File(destinationDir, entry.name.replace('\\', '/'))
                        if (!rawOutputFile.canonicalPath.startsWith(safeDstPrefix) && rawOutputFile.canonicalPath != canonicalDstPath) {
                            throw IOException("Zip Slip detected: ${entry.name}")
                        }

                        val outputFile = if (!createSubfolder) {
                            ExtractionSupport.resolveEntryTarget(destinationDir, entry.name, entry.isDirectory, conflictPolicy, renamedDirs)
                        } else {
                            rawOutputFile
                        }
                        if (outputFile == null) {
                            entry = input.nextEntry
                            continue
                        }

                        if (entry.isDirectory) {
                            outputFile.mkdirs()
                            val lastModified = if (entry.lastModifiedDate.time > 0) entry.lastModifiedDate.time else System.currentTimeMillis()
                            directories.add(DirectoryInfo(outputFile.path, lastModified))
                        } else {
                            outputFile.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(outputFile)).use { output ->
                                var n: Int
                                while (input.read(buffer).also { n = it } != -1) {
                                    if (extractionJob?.isActive == false) {
                                        throw CancellationException("Cancelled")
                                    }
                                    output.write(buffer, 0, n)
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
        } catch (e: TypeMismatchException) {
            ExtractionSupport.discard(destinationDir, createSubfolder)
            emitConflictEvent(
                filePath = file.absolutePath,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder,
                bypassZipLimits = bypassZipLimits,
                conflictCount = 1,
                hasTypeMismatch = true,
                typeMismatchMessage = getString(R.string.extract_type_mismatch_message, e.entryPath),
                isTypeMismatchFailure = true
            )
            stopForegroundService()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            return false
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

    private fun extractTarArchive(
        file: File,
        useAppNameDir: Boolean,
        destinationPath: String?,
        createSubfolder: Boolean = true,
        conflictPolicy: ExtractConflictPolicy = ExtractConflictPolicy.ASK
    ) {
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

        val baseFileName = file.nameWithoutExtension.ifEmpty { file.name }
        val destinationDir = ExtractionSupport.resolveDestinationDir(parentDir, baseFileName, createSubfolder)

        destinationDir.mkdirs()

        try {
            if (!createSubfolder && (conflictPolicy == ExtractConflictPolicy.ASK || conflictPolicy == ExtractConflictPolicy.REPLACE) && ExtractionSupport.hasExistingEntries(destinationDir)) {
                val scan = TarArchiveInputStream(BufferedInputStream(FileInputStream(file))).use { scanInput ->
                    val entries = sequence {
                        var e = scanInput.nextEntry
                        while (e != null) {
                            yield(e.name to e.isDirectory)
                            e = scanInput.nextEntry
                        }
                    }
                    ExtractionSupport.scanEntryConflicts(destinationDir, entries, file.name)
                }
                if (conflictPolicy == ExtractConflictPolicy.ASK && scan.conflictCount > 0) {
                    emitConflictEvent(
                        filePath = file.absolutePath,
                        password = null,
                        destinationPath = destinationPath,
                        itemsToExtract = null,
                        useAppNameDir = useAppNameDir,
                        createSubfolder = createSubfolder,
                        bypassZipLimits = false,
                        conflictCount = scan.conflictCount,
                        hasTypeMismatch = scan.hasTypeMismatch
                    )
                    stopForegroundService()
                    return
                } else if (conflictPolicy == ExtractConflictPolicy.REPLACE && scan.hasTypeMismatch) {
                    emitConflictEvent(
                        filePath = file.absolutePath,
                        password = null,
                        destinationPath = destinationPath,
                        itemsToExtract = null,
                        useAppNameDir = useAppNameDir,
                        createSubfolder = createSubfolder,
                        bypassZipLimits = false,
                        conflictCount = 1,
                        hasTypeMismatch = true,
                        typeMismatchMessage = getString(R.string.extract_type_mismatch_message, scan.firstMismatchPath ?: ""),
                        isTypeMismatchFailure = true
                    )
                    stopForegroundService()
                    return
                }
            }

            val totalBytes = file.length()
            var bytesRead = 0L
            val buffer = ByteArray(65536)
            val directories = mutableListOf<DirectoryInfo>()
            val renamedDirs = mutableMapOf<String, String>()
            var lastProgress = -1
            val canonicalDstPath = destinationDir.canonicalPath
            val safeDstPath = if (canonicalDstPath.endsWith(File.separator)) canonicalDstPath else canonicalDstPath + File.separator

            TarArchiveInputStream(BufferedInputStream(FileInputStream(file))).use { tarInput ->
                var entry: TarArchiveEntry? = tarInput.nextEntry
                while (entry != null) {
                    val rawOutputFile = File(destinationDir, entry.name.replace('\\', '/'))
                    progressReporter.onFileStarted(entry.name)
                    
                    if (!rawOutputFile.canonicalPath.startsWith(safeDstPath) && rawOutputFile.canonicalPath != canonicalDstPath) {
                        throw IOException("Zip Slip detected: ${entry.name}")
                    }

                    val outputFile = if (!createSubfolder) {
                        ExtractionSupport.resolveEntryTarget(destinationDir, entry.name, entry.isDirectory, conflictPolicy, renamedDirs)
                    } else {
                        rawOutputFile
                    }
                    if (outputFile == null) {
                        entry = tarInput.nextEntry
                        continue
                    }

                    if (entry.isDirectory) {
                        outputFile.mkdirs()
                        val lastModified = if (entry.modTime.time > 0) entry.modTime.time else System.currentTimeMillis()
                        directories.add(DirectoryInfo(outputFile.path, lastModified))
                    } else {
                        outputFile.parentFile?.mkdirs()
                        BufferedOutputStream(FileOutputStream(outputFile)).use { output ->
                            var n: Int
                            while (tarInput.read(buffer).also { n = it } != -1) {
                                if (extractionJob?.isActive == false) {
                                    ExtractionSupport.discard(destinationDir, createSubfolder)
                                    EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                                    stopForegroundService()
                                    return
                                }
                                output.write(buffer, 0, n)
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
        } catch (e: TypeMismatchException) {
            emitConflictEvent(
                filePath = file.absolutePath,
                password = null,
                destinationPath = destinationPath,
                itemsToExtract = null,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder,
                bypassZipLimits = false,
                conflictCount = 1,
                hasTypeMismatch = true,
                typeMismatchMessage = getString(R.string.extract_type_mismatch_message, e.entryPath),
                isTypeMismatchFailure = true
            )
            stopForegroundService()
        } catch (e: IOException) {
            if (e.message == "Cancelled" || extractionJob?.isActive == false) {
                ExtractionSupport.discard(destinationDir, createSubfolder)
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                stopForegroundService()
                return
            }
            e.printStackTrace()
            try {
                ExtractionSupport.discard(destinationDir, createSubfolder)
                if (tryLibArchiveAndroid(
                        file = file,
                        destinationDir = destinationDir,
                        useAppNameDir = useAppNameDir,
                        destinationPath = destinationPath,
                        createSubfolder = createSubfolder,
                        conflictPolicy = conflictPolicy
                    )
                ) return
                ExtractionSupport.discard(destinationDir, createSubfolder)
                if (tryApacheCommonsCompress(
                        file = file,
                        destinationDir = destinationDir,
                        useAppNameDir = useAppNameDir,
                        destinationPath = destinationPath,
                        createSubfolder = createSubfolder,
                        conflictPolicy = conflictPolicy
                    )
                ) return
            } catch (c: CancellationException) {
                ExtractionSupport.discard(destinationDir, createSubfolder)
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                stopForegroundService()
                return
            }
            ExtractionSupport.discard(destinationDir, createSubfolder)
            if (extractionJob?.isActive == false) return
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ExtractionError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        }
    }

    private suspend fun extractZipArchive(
        file: File,
        password: String?,
        useAppNameDir: Boolean,
        destinationPath: String?,
        itemsToExtract: ArrayList<String>?,
        bypassZipLimits: Boolean = false,
        createSubfolder: Boolean = true,
        conflictPolicy: ExtractConflictPolicy = ExtractConflictPolicy.ASK
    ) {
        var destinationDir: File? = null
        var completed = false
        try {
            val zipFile = ZipFile(file)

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

            val baseFileName = file.nameWithoutExtension.ifEmpty { file.name }
            val finalDestinationDir = ExtractionSupport.resolveDestinationDir(parentDir, baseFileName, createSubfolder)
            destinationDir = finalDestinationDir

            zipFile.isRunInThread = true
            val directories = mutableListOf<DirectoryInfo>()
            val unzipParameters = ZipSecurityHelper.createSafeUnzipParameters()
            val initialAvailableBytes = ZipSecurityHelper.getAvailableBytes(finalDestinationDir)

            if (!createSubfolder && ExtractionSupport.hasExistingEntries(finalDestinationDir)) {
                val headersToScan = if (itemsToExtract != null && itemsToExtract.isNotEmpty()) {
                    val itemsSet = itemsToExtract.map { it.replace("\\", "/").removeSuffix("/") }.toSet()
                    zipFile.fileHeaders.filter { shouldExtractEntry(it.fileName, itemsSet) }
                } else {
                    zipFile.fileHeaders
                }
                if (conflictPolicy == ExtractConflictPolicy.ASK) {
                    val scan = ExtractionSupport.scanEntryConflicts(
                        finalDestinationDir,
                        headersToScan.asSequence().map { it.fileName to it.isDirectory }
                    )
                    if (scan.conflictCount > 0) {
                        completed = true
                        emitConflictEvent(
                            filePath = file.absolutePath,
                            password = password,
                            destinationPath = destinationPath,
                            itemsToExtract = itemsToExtract,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            bypassZipLimits = bypassZipLimits,
                            conflictCount = scan.conflictCount,
                            hasTypeMismatch = scan.hasTypeMismatch
                        )
                        stopForegroundService()
                        return
                    }
                } else if (conflictPolicy == ExtractConflictPolicy.REPLACE) {
                    val scan = ExtractionSupport.scanEntryConflicts(
                        finalDestinationDir,
                        headersToScan.asSequence().map { it.fileName to it.isDirectory }
                    )
                    if (scan.hasTypeMismatch) {
                        completed = true
                        emitConflictEvent(
                            filePath = file.absolutePath,
                            password = password,
                            destinationPath = destinationPath,
                            itemsToExtract = itemsToExtract,
                            useAppNameDir = useAppNameDir,
                            createSubfolder = createSubfolder,
                            bypassZipLimits = bypassZipLimits,
                            conflictCount = 1,
                            hasTypeMismatch = true,
                            typeMismatchMessage = getString(R.string.extract_type_mismatch_message, scan.firstMismatchPath ?: ""),
                            isTypeMismatchFailure = true
                        )
                        stopForegroundService()
                        return
                    }
                }
            }

            val hasItemsFilter = itemsToExtract != null && itemsToExtract.isNotEmpty()
            var useExtractAll = !hasItemsFilter && (createSubfolder || (conflictPolicy != ExtractConflictPolicy.SKIP && conflictPolicy != ExtractConflictPolicy.KEEP_BOTH) || !ExtractionSupport.hasExistingEntries(finalDestinationDir))
            var resolvedPairs: List<Pair<net.lingala.zip4j.model.FileHeader, String>>? = null
            if (!useExtractAll) {
                val headersToExtract = if (hasItemsFilter) {
                    val itemsSet = itemsToExtract!!.map { it.replace("\\", "/").removeSuffix("/") }.toSet()
                    zipFile.fileHeaders.filter { header -> shouldExtractEntry(header.fileName, itemsSet) }
                } else {
                    zipFile.fileHeaders
                }
                if (headersToExtract.isEmpty()) {
                    val errorMessage = getString(R.string.general_error_msg)
                    showErrorNotification(errorMessage)
                    EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
                    return
                }
                validateZipEntries(headersToExtract, finalDestinationDir, bypassLimits = bypassZipLimits)
                finalDestinationDir.mkdirs()
                val resolver = if (!createSubfolder) ExtractionSupport.CachedEntryResolver(finalDestinationDir, conflictPolicy) else null
                var anyRenamed = false
                val pairs = headersToExtract.mapNotNull { header ->
                    val target = if (resolver != null) {
                        resolver.resolve(header.fileName, header.isDirectory)
                    } else {
                        File(finalDestinationDir, header.fileName)
                    } ?: return@mapNotNull null
                    val relName = target.relativeTo(finalDestinationDir).path.replace('\\', '/')
                    if (!anyRenamed && relName != header.fileName.replace('\\', '/').trimStart('/').trimEnd('/')) {
                        anyRenamed = true
                    }
                    if (header.isDirectory) {
                        val lastModified = if (header.lastModifiedTime > 0) header.lastModifiedTimeEpoch else System.currentTimeMillis()
                        directories.add(DirectoryInfo(target.path, lastModified))
                    }
                    header to relName
                }
                if (pairs.isEmpty()) {
                    completed = true
                    scanForNewFiles(finalDestinationDir)
                    showCompletionNotification(finalDestinationDir)
                    EventBus.emit(AppEvent.ExtractionComplete(finalDestinationDir.absolutePath, currentTaskId))
                    if (useAppNameDir) FileUtils.deleteInternalFileIfNeeded(this, file)
                    return
                }
                if (!hasItemsFilter && pairs.size == zipFile.fileHeaders.size && !anyRenamed) {
                    directories.clear()
                    useExtractAll = true
                } else {
                    resolvedPairs = pairs
                }
            }
            var cancelledInLoop = false
            var streamCompleted = false
            if (!useExtractAll && resolvedPairs != null) {
                val totalUncompressedSize = resolvedPairs.sumOf { it.first.uncompressedSize.coerceAtLeast(0L) }
                var cumulativeBytesWritten = 0L
                var lastProgress = -1
                if (resolvedPairs.size > 100 && !zipFile.isSplitArchive) {
                    val targetMap = HashMap<String, String>(resolvedPairs.size * 2)
                    for ((header, relName) in resolvedPairs) {
                        targetMap[header.fileName] = relName
                    }
                    val buf = ByteArray(65536)
                    var processedEntries = 0
                    var lastUiUpdateMs = 0L
                    val pwdChars = password?.takeIf { it.isNotEmpty() }?.toCharArray()
                    net.lingala.zip4j.io.inputstream.ZipInputStream(
                        BufferedInputStream(FileInputStream(file), 65536),
                        pwdChars
                    ).use { zis ->
                        var localHeader = zis.nextEntry
                        while (localHeader != null) {
                            if (extractionJob?.isActive == false) {
                                cancelledInLoop = true
                                break
                            }
                            val relName = targetMap[localHeader.fileName]
                            if (relName == null) {
                                localHeader = zis.nextEntry
                                continue
                            }
                            processedEntries++
                            val outFile = File(finalDestinationDir, relName)
                            if (localHeader.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                BufferedOutputStream(FileOutputStream(outFile), 65536).use { out ->
                                    while (true) {
                                        if (extractionJob?.isActive == false) {
                                            cancelledInLoop = true
                                            break
                                        }
                                        val read = zis.read(buf)
                                        if (read <= 0) break
                                        out.write(buf, 0, read)
                                        cumulativeBytesWritten += read
                                        ZipSecurityHelper.checkRuntimeLimits(
                                            cumulativeBytesWritten,
                                            finalDestinationDir,
                                            initialAvailableBytes = initialAvailableBytes,
                                            bypassLimits = bypassZipLimits
                                        )?.let { limitError ->
                                            ExtractionSupport.discard(finalDestinationDir, createSubfolder)
                                            throw ZipLimitExceededException(limitError)
                                        }
                                    }
                                }
                                if (cancelledInLoop) break
                                if (localHeader.lastModifiedTimeEpoch > 0) {
                                    outFile.setLastModified(localHeader.lastModifiedTimeEpoch)
                                }
                            }
                            val now = android.os.SystemClock.uptimeMillis()
                            if (now - lastUiUpdateMs >= 100L || processedEntries == resolvedPairs.size) {
                                lastUiUpdateMs = now
                                val percentDone = if (totalUncompressedSize > 0L) {
                                    ((cumulativeBytesWritten * 100) / totalUncompressedSize).toInt().coerceIn(0, 100)
                                } else {
                                    ((processedEntries * 100) / resolvedPairs.size).coerceIn(0, 100)
                                }
                                if (percentDone > lastProgress) {
                                    lastProgress = percentDone
                                }
                                progressReporter.onProgress(lastProgress.coerceAtLeast(0), localHeader.fileName)
                            }
                            localHeader = zis.nextEntry
                        }
                    }
                    if (!cancelledInLoop) {
                        streamCompleted = true
                    }
                } else {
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
                        if (!createSubfolder && relName != header.fileName.replace('\\', '/').trimStart('/').trimEnd('/')) {
                            zipFile.extractFile(header, finalDestinationDir.absolutePath, relName, unzipParameters)
                        } else {
                            zipFile.extractFile(header, finalDestinationDir.absolutePath, unzipParameters)
                        }

                        progressMonitor = zipFile.progressMonitor
                        if (runSync) {
                            cumulativeBytesWritten += header.uncompressedSize.coerceAtLeast(0L)
                            ZipSecurityHelper.checkRuntimeLimits(
                                cumulativeBytesWritten,
                                finalDestinationDir,
                                initialAvailableBytes = initialAvailableBytes,
                                bypassLimits = bypassZipLimits
                            )?.let { limitError ->
                                abortZipExtractionForLimit(progressMonitor!!, finalDestinationDir, limitError, createSubfolder)
                            }
                            val now = android.os.SystemClock.uptimeMillis()
                            if (now - lastUiUpdateMs >= 100L || index == resolvedPairs.lastIndex) {
                                lastUiUpdateMs = now
                                val percentDone = if (totalUncompressedSize > 0L) {
                                    ((cumulativeBytesWritten * 100) / totalUncompressedSize).toInt().coerceIn(0, 100)
                                } else {
                                    (((index + 1) * 100) / resolvedPairs.size).coerceIn(0, 100)
                                }
                                if (percentDone > lastProgress) {
                                    lastProgress = percentDone
                                }
                                progressReporter.onProgress(lastProgress.coerceAtLeast(0), header.fileName)
                            }
                        } else {
                            while (!progressMonitor!!.state.equals(ProgressMonitor.State.READY)) {
                                ZipSecurityHelper.checkRuntimeLimits(
                                    cumulativeBytesWritten + progressMonitor!!.workCompleted,
                                    finalDestinationDir,
                                    initialAvailableBytes = initialAvailableBytes,
                                    bypassLimits = bypassZipLimits
                                )?.let { limitError ->
                                    abortZipExtractionForLimit(progressMonitor!!, finalDestinationDir, limitError, createSubfolder)
                                }
                                if (progressMonitor!!.state.equals(ProgressMonitor.State.BUSY)) {
                                    val percentDone = if (totalUncompressedSize > 0L) {
                                        (((cumulativeBytesWritten + progressMonitor!!.workCompleted) * 100) / totalUncompressedSize).toInt().coerceIn(0, 100)
                                    } else {
                                        ((index * 100 + progressMonitor!!.percentDone) / resolvedPairs.size).coerceIn(0, 100)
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
                                progressMonitor!!.exception?.let { throw it }
                                break
                            }
                        }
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
                zipFile.extractAll(finalDestinationDir.absolutePath, unzipParameters)

                progressMonitor = zipFile.progressMonitor
                var lastProgress = -1
                while (!progressMonitor!!.state.equals(ProgressMonitor.State.READY)) {
                    ZipSecurityHelper.checkRuntimeLimits(
                        progressMonitor!!.workCompleted,
                        finalDestinationDir,
                        initialAvailableBytes = initialAvailableBytes,
                        bypassLimits = bypassZipLimits
                    )?.let { limitError ->
                        abortZipExtractionForLimit(progressMonitor!!, finalDestinationDir, limitError, createSubfolder)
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

            if (cancelledInLoop || progressMonitor?.result == ProgressMonitor.Result.CANCELLED) {
                ExtractionSupport.discard(destinationDir, createSubfolder)
                EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            } else if (streamCompleted || progressMonitor?.result == ProgressMonitor.Result.SUCCESS) {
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
                ExtractionSupport.discard(destinationDir, createSubfolder)
                showErrorNotification(errorMessage)
                EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
            }

        } catch (e: TypeMismatchException) {
            completed = true
            emitConflictEvent(
                filePath = file.absolutePath,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder,
                bypassZipLimits = bypassZipLimits,
                conflictCount = 1,
                hasTypeMismatch = true,
                typeMismatchMessage = getString(R.string.extract_type_mismatch_message, e.entryPath),
                isTypeMismatchFailure = true
            )
            stopForegroundService()
        } catch (e: kotlinx.coroutines.CancellationException) {
            ExtractionSupport.discard(destinationDir, createSubfolder)
            EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
            stopForegroundService()
        } catch (e: ZipLimitExceededException) {
            if (createSubfolder) {
                destinationDir?.let { dir ->
                    if (dir.exists() && dir.listFiles().isNullOrEmpty()) {
                        dir.delete()
                    }
                }
            }
            val errorMessage = e.message ?: getString(R.string.general_error_msg)
            val event = AppEvent.ExtractionLimitExceeded(
                errorMessage = errorMessage,
                filePath = file.absolutePath,
                password = password,
                destinationPath = destinationPath,
                itemsToExtract = itemsToExtract,
                isMultipartZip = false,
                useAppNameDir = useAppNameDir,
                createSubfolder = createSubfolder,
                conflictPolicy = conflictPolicy,
                taskId = currentTaskId
            )
            showLimitExceededNotification(event)
            EventBus.emit(event)
        } catch (e: ZipException) {
            e.printStackTrace()
            if (e.type == ZipException.Type.UNKNOWN_COMPRESSION_METHOD && destinationDir != null) {
                try {
                    ExtractionSupport.discard(destinationDir, createSubfolder)
                    if (tryLibArchiveAndroid(
                            file = file,
                            destinationDir = destinationDir,
                            itemsToExtract = itemsToExtract,
                            password = password,
                            useAppNameDir = useAppNameDir,
                            destinationPath = destinationPath,
                            bypassZipLimits = bypassZipLimits,
                            createSubfolder = createSubfolder,
                            conflictPolicy = conflictPolicy
                        )
                    ) {
                        completed = true
                        return
                    }
                    ExtractionSupport.discard(destinationDir, createSubfolder)
                    if (tryApacheCommonsCompress(
                            file = file,
                            destinationDir = destinationDir,
                            itemsToExtract = itemsToExtract,
                            password = password,
                            useAppNameDir = useAppNameDir,
                            destinationPath = destinationPath,
                            bypassZipLimits = bypassZipLimits,
                            createSubfolder = createSubfolder,
                            conflictPolicy = conflictPolicy
                        )
                    ) {
                        completed = true
                        return
                    }
                } catch (c: CancellationException) {
                    ExtractionSupport.discard(destinationDir, createSubfolder)
                    EventBus.emit(AppEvent.ExtractionCancelled(currentTaskId))
                    return
                }
            }
            ExtractionSupport.discard(destinationDir, createSubfolder)

            val errorMessage = when (e.type) {
                ZipException.Type.WRONG_PASSWORD -> getString(R.string.wrong_password)
                ZipException.Type.UNKNOWN_COMPRESSION_METHOD -> getString(R.string.general_error_msg)
                ZipException.Type.UNSUPPORTED_ENCRYPTION -> getString(R.string.general_error_msg)
                else -> e.message ?: getString(R.string.general_error_msg)
            }
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ExtractionError(errorMessage, currentTaskId))
        } finally {
            if (!completed) {
                val deadline = System.currentTimeMillis() + 5000L
                while (progressMonitor != null && progressMonitor!!.state != ProgressMonitor.State.READY && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25)
                }
                ExtractionSupport.discard(destinationDir, createSubfolder)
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
        private val createSubfolder: Boolean = true,
        private val conflictPolicy: ExtractConflictPolicy = ExtractConflictPolicy.ASK,
        private val bypassZipLimits: Boolean = false,
        private val enforceZipLimits: Boolean = false
    ) : IArchiveExtractCallback, ICryptoGetTextPassword {
        private val entryResolver = if (!createSubfolder && (conflictPolicy == ExtractConflictPolicy.SKIP || conflictPolicy == ExtractConflictPolicy.KEEP_BOTH)) {
            ExtractionSupport.CachedEntryResolver(dstDir, conflictPolicy)
        } else {
            null
        }
        private var cumulativeBytesWritten: Long = 0L
        private val initialAvailableBytes: Long? = if (enforceZipLimits) ZipSecurityHelper.getAvailableBytes(dstDir) else null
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
            val targetFile = if (entryResolver != null) {
                val relPath = baseTarget.relativeTo(dstDir).path.replace('\\', '/')
                entryResolver.resolve(relPath, isDir)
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
                    val dir = targetFile.parentFile
                    if (dir != null && !dir.isDirectory) {
                        dir.mkdirs()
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
                        if (enforceZipLimits) {
                            cumulativeBytesWritten += data.size
                            ZipSecurityHelper.checkRuntimeLimits(
                                cumulativeBytesWritten,
                                dstDir,
                                initialAvailableBytes = initialAvailableBytes,
                                bypassLimits = bypassZipLimits
                            )?.let { limitError ->
                                throw ZipLimitExceededException(limitError)
                            }
                        }
                    } catch (e: ZipLimitExceededException) {
                        currentItemFailed = true
                        hasError = true
                        try {
                            uos?.close()
                        } catch (_: IOException) {
                        } finally {
                            uos = null
                        }
                        throw e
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
        destinationDir: File,
        limitError: String,
        createSubfolder: Boolean = true
    ): Nothing {
        monitor.isCancelAllTasks = true
        val deadline = System.currentTimeMillis() + 5000L
        while (monitor.state != ProgressMonitor.State.READY && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(25)
        }
        ExtractionSupport.discard(destinationDir, createSubfolder)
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
            putExtra(ServiceConstants.EXTRA_CONFLICT_POLICY, event.conflictPolicy.name)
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

    private var conflictEmitted = false

    private fun emitConflictEvent(
        filePath: String,
        password: String?,
        destinationPath: String?,
        itemsToExtract: ArrayList<String>?,
        useAppNameDir: Boolean,
        createSubfolder: Boolean,
        bypassZipLimits: Boolean,
        conflictCount: Int,
        hasTypeMismatch: Boolean,
        typeMismatchMessage: String? = null,
        isTypeMismatchFailure: Boolean = false
    ) {
        val event = AppEvent.ExtractionConflict(
            filePath = filePath,
            password = password,
            destinationPath = destinationPath,
            itemsToExtract = itemsToExtract,
            serviceType = ExtractionConflictHelper.SERVICE_ARCHIVE,
            useAppNameDir = useAppNameDir,
            createSubfolder = createSubfolder,
            bypassZipLimits = bypassZipLimits,
            conflictCount = conflictCount,
            hasTypeMismatch = hasTypeMismatch,
            typeMismatchMessage = typeMismatchMessage,
            isTypeMismatchFailure = isTypeMismatchFailure,
            taskId = currentTaskId
        )
        conflictEmitted = true
        ExtractionConflictHelper.showConflictNotification(this, event)
        EventBus.emit(event)
    }

    private class FatalExtractionException(message: String) : Exception(message)

    private class CancellationException(message: String) : Exception(message)
}