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
import com.wirelessalien.zipxtract.constant.BroadcastConstants.ACTION_CANCEL_OPERATION
import com.wirelessalien.zipxtract.constant.BroadcastConstants.EXTRA_TARGET_NOTIFICATION_ID
import com.wirelessalien.zipxtract.constant.BroadcastConstants.ARCHIVE_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_ARCHIVE_DIR_PATH
import com.wirelessalien.zipxtract.constant.NotificationIds
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.FileUtils.getAllFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import net.lingala.zip4j.progress.ProgressMonitor
import java.io.File

class ArchiveSplitZipService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("ArchiveSplitZipService", "Unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = NotificationIds.ARCHIVE_SPLIT_ZIP_BASE

        internal fun splitPartPattern(baseName: String): Regex =
            Regex("^" + Regex.escape(baseName) + "\\.z\\d+$", RegexOption.IGNORE_CASE)

        internal fun resolveOutputZipFile(parentDir: File, archiveName: String): File {
            val safeName = FileUtils.sanitizeArchiveName(archiveName)
            val partRegex = Regex("^(.+)\\.z\\d+$", RegexOption.IGNORE_CASE)
            val occupiedBaseNames = parentDir.listFiles()
                ?.mapNotNull { partRegex.matchEntire(it.name)?.groupValues?.get(1)?.lowercase(java.util.Locale.ROOT) }
                ?.toHashSet()
                .orEmpty()
            var candidate = File(parentDir, "$safeName.zip")
            var counter = 1
            while (candidate.exists() || candidate.nameWithoutExtension.lowercase(java.util.Locale.ROOT) in occupiedBaseNames) {
                candidate = File(parentDir, "$safeName ($counter).zip")
                counter++
            }
            return candidate
        }

        internal fun cleanupSplitParts(parentDir: File?, baseName: String?) {
            if (parentDir == null || baseName == null) return
            val partPattern = splitPartPattern(baseName)
            parentDir.listFiles()?.forEach { part ->
                if (part.isFile && partPattern.matches(part.name)) {
                    part.delete()
                }
            }
        }
    }

    private val jobLock = Any()
    @Volatile
    private var archiveJob: Job? = null
    private var progressMonitor: ProgressMonitor? = null
    @Volatile
    private var currentTaskId: Long? = null
    @Volatile
    private var isForeground = false

    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CANCEL_OPERATION) {
                val targetId = intent.getIntExtra(EXTRA_TARGET_NOTIFICATION_ID, -1)
                if (targetId != -1 && targetId != NOTIFICATION_ID) return
                progressMonitor?.isCancelAllTasks = true
                archiveJob?.cancel()
                EventBus.emit(AppEvent.ArchiveCancelled(currentTaskId))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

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
                Log.w("ArchiveSplitZipService", "Failed to start foreground service", e)
                isForeground = false
                false
            } else {
                throw e
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val taskIdExtra = intent?.getLongExtra(ServiceConstants.EXTRA_TASK_ID, -1L) ?: -1L
        val taskId = if (taskIdExtra > 0L) taskIdExtra else null
        synchronized(jobLock) {
            if (archiveJob?.isCompleted == false) {
                if (!isForeground) {
                    startForegroundCompat()
                }
                val rejectedJobId = intent?.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
                if (rejectedJobId != null) {
                    serviceScope.launch {
                        try {
                            fileOperationsDao.deleteFilesForJob(rejectedJobId)
                        } catch (_: Exception) {
                        }
                    }
                }
                return START_NOT_STICKY
            }
        }
        if (!startForegroundCompat()) {
            EventBus.emit(AppEvent.ArchiveError(getString(R.string.fgs_start_not_allowed), taskId))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val archiveName = intent?.getStringExtra(ServiceConstants.EXTRA_ARCHIVE_NAME) ?: run {
            stopForegroundService()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val password = intent.getStringExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN)
            ?.takeIf { it.isNotBlank() }
            ?.let { com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.consume(it) }
        val compressionMethod = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getSerializableExtra(ServiceConstants.EXTRA_COMPRESSION_METHOD, CompressionMethod::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getSerializableExtra(ServiceConstants.EXTRA_COMPRESSION_METHOD) as? CompressionMethod
        } ?: CompressionMethod.STORE

        val compressionLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getSerializableExtra(ServiceConstants.EXTRA_COMPRESSION_LEVEL, CompressionLevel::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getSerializableExtra(ServiceConstants.EXTRA_COMPRESSION_LEVEL) as? CompressionLevel
        } ?: CompressionLevel.NO_COMPRESSION

        val isEncrypted = intent.getBooleanExtra(ServiceConstants.EXTRA_IS_ENCRYPTED, false)

        val encryptionMethod = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getSerializableExtra(ServiceConstants.EXTRA_ENCRYPTION_METHOD, EncryptionMethod::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getSerializableExtra(ServiceConstants.EXTRA_ENCRYPTION_METHOD) as? EncryptionMethod
        }

        val aesStrength = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getSerializableExtra(ServiceConstants.EXTRA_AES_STRENGTH, AesKeyStrength::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getSerializableExtra(ServiceConstants.EXTRA_AES_STRENGTH) as? AesKeyStrength
        }
        val jobId = intent.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        val destinationPath = intent.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)

        if (jobId == null) {
            EventBus.emit(AppEvent.ArchiveError(getString(R.string.general_error_msg), taskId))
            stopForegroundService()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        currentTaskId = taskId

        val splitSize = intent.getLongExtra(ServiceConstants.EXTRA_SPLIT_SIZE, 64)

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:ArchiveSplitZipWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToArchive = fileOperationsDao.getFilesForJob(jobId)
                createSplitZipFile(archiveName, password, compressionMethod, compressionLevel, isEncrypted, encryptionMethod, aesStrength, filesToArchive, splitSize, destinationPath)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ArchiveSplitZipService", "Error creating split zip archive", e)
                val msg = e.message ?: getString(R.string.general_error_msg)
                showErrorNotification(msg)
                EventBus.emit(AppEvent.ArchiveError(msg, taskId))
            } finally {
                try {
                    fileOperationsDao.deleteFilesForJob(jobId)
                } catch (_: Exception) {
                }
                if (wakeLock.isHeld) wakeLock.release()
                val shouldStop = synchronized(jobLock) {
                    if (archiveJob === launchedJob) {
                        archiveJob = null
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
            archiveJob = launchedJob
        }
        launchedJob.start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        progressMonitor?.isCancelAllTasks = true
        archiveJob?.cancel()
        serviceScope.coroutineContext.cancelChildren()
        EventBus.emit(AppEvent.ArchiveError(getString(R.string.general_error_msg), currentTaskId))
        stopForegroundService()
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        progressMonitor?.isCancelAllTasks = true
        if (archiveJob?.isActive == true) {
            EventBus.emit(AppEvent.ArchiveCancelled(currentTaskId))
        }
        serviceScope.cancel()
        archiveJob?.cancel()
        try {
            unregisterReceiver(cancelReceiver)
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                ARCHIVE_NOTIFICATION_CHANNEL_ID,
                getString(R.string.compress_archive_notification_name),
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

        val builder = NotificationCompat.Builder(this, ARCHIVE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.archive_ongoing))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setProgress(100, progress, progress == 0)
            .setOngoing(true)
            .addAction(R.drawable.ic_close, getString(R.string.cancel), cancelPendingIntent)

        return builder.build()
    }

    private fun sendErrorBroadcast(errorMessage: String) {
        EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
    }

    private suspend fun createSplitZipFile(
        archiveName: String,
        password: String?,
        compressionMethod: CompressionMethod,
        compressionLevel: CompressionLevel,
        isEncrypted: Boolean,
        encryptionMethod: EncryptionMethod?,
        aesStrength: AesKeyStrength?,
        selectedFiles: List<String>,
        splitSize: Long,
        destinationPath: String?
    ) {

        if (selectedFiles.isEmpty()) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        var createdFile: File? = null
        var createdParentDir: File? = null
        var createdBaseName: String? = null
        var completed = false
        var createdZipFile: ZipFile? = null
        try {
            val zipParameters = ZipParameters().apply {
                this.compressionMethod = compressionMethod
                this.compressionLevel = compressionLevel
                this.encryptionMethod = if (isEncrypted) encryptionMethod else null
                this.isEncryptFiles = isEncrypted
                this.aesKeyStrength = if (isEncrypted) aesStrength else null
            }

            val firstFile = File(selectedFiles.first())
            val baseDirectory = firstFile.parentFile
            val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
            val archivePath = sharedPreferences.getString(PREFERENCE_ARCHIVE_DIR_PATH, null)
            val parentDir: File

            if (!destinationPath.isNullOrBlank()) {
                parentDir = File(destinationPath)
            } else if (!archivePath.isNullOrEmpty()) {
                parentDir = if (File(archivePath).isAbsolute) {
                    File(archivePath)
                } else {
                    File(Environment.getExternalStorageDirectory(), archivePath)
                }
                if (!parentDir.exists()) {
                    parentDir.mkdirs()
                }
            } else {
                val isInternalDir = firstFile.absolutePath.startsWith(filesDir.absolutePath)
                if (isInternalDir) {
                    parentDir = Environment.getExternalStorageDirectory()
                } else {
                    parentDir = firstFile.parentFile ?: Environment.getExternalStorageDirectory()
                }
            }
            val outputFile = resolveOutputZipFile(parentDir, archiveName)
            createdFile = outputFile
            createdParentDir = parentDir
            createdBaseName = outputFile.nameWithoutExtension

            val zipFile = ZipFile(outputFile)
            createdZipFile = zipFile
            if (isEncrypted) {
                zipFile.setPassword(password?.toCharArray())
            }

            zipFile.isRunInThread = true
            progressMonitor = zipFile.progressMonitor

            try {
                if (baseDirectory != null) {
                    zipParameters.defaultFolderPath = baseDirectory.absolutePath
                }

                val filesToAdd = getAllFiles(selectedFiles.map { File(it) })
                if (filesToAdd.isEmpty()) {
                    val errorMessage = getString(R.string.no_files_to_archive)
                    showErrorNotification(errorMessage)
                    EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
                    return
                }
                zipFile.createSplitZipFile(filesToAdd, zipParameters, true, splitSize)

                var lastProgress = -1
                while (!progressMonitor!!.state.equals(ProgressMonitor.State.READY)) {
                    val progress = progressMonitor!!.percentDone
                    if (progress > lastProgress) {
                        lastProgress = progress
                        updateProgress(progress)
                    }
                    kotlinx.coroutines.delay(100)
                }

                if (progressMonitor!!.result == ProgressMonitor.Result.SUCCESS) {
                    completed = true
                    showCompletionNotification(outputFile)
                    scanForNewFile(outputFile)
                    EventBus.emit(AppEvent.ArchiveComplete(outputFile.parent, currentTaskId))
                } else if (progressMonitor!!.result == ProgressMonitor.Result.CANCELLED) {
                    // Partial output is cleaned up in finally
                } else {
                    showErrorNotification(getString(R.string.zip_creation_failed))
                    EventBus.emit(AppEvent.ArchiveError(progressMonitor!!.result.toString(), currentTaskId))
                }

            } catch (e: ZipException) {
                e.printStackTrace()
                showErrorNotification(e.message ?: getString(R.string.general_error_msg))
                EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
                return
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
        } finally {
            val deadline = System.currentTimeMillis() + 5000L
            while (progressMonitor != null && progressMonitor!!.state != ProgressMonitor.State.READY && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(25)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            try {
                createdZipFile?.close()
            } catch (_: Exception) {
            }
            if (!completed) {
                cleanupSplitParts(createdParentDir, createdBaseName)
                ExtractionSupport.discard(createdFile)
            }
        }
    }

    private var lastNotifyTime = 0L

    private fun updateProgress(progress: Int) {
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastNotifyTime >= 500 || progress == 100 || progress == 0) {
            lastNotifyTime = currentTime
            
            val notification = createNotification(progress)
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID, notification)

            EventBus.emit(AppEvent.ArchiveProgress(progress, currentTaskId))
        }
    }

    private fun showErrorNotification(error: String) {
        stopForegroundService()
        val notification = NotificationCompat.Builder(this, ARCHIVE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.error))
            .setContentText(error)
            .setStyle(NotificationCompat.BigTextStyle().bigText(error))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID + 1, notification)
    }

    private fun showCompletionNotification(file: File) {
        stopForegroundService()

        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_DIRECTORY
            putExtra(MainActivity.EXTRA_DIRECTORY_PATH, file.parent)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            MainActivity.attachInternalNonce(this@ArchiveSplitZipService, this)
        }

        val pendingIntent = PendingIntent.getActivity(this, NOTIFICATION_ID + 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notification = NotificationCompat.Builder(this, ARCHIVE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.archive_created))
            .setContentText(file.name)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${file.name} - ${file.parent}"))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID + 1, notification)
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

    private fun scanForNewFile(file: File) {
        FileUtils.scanFiles(this, listOf(file.absolutePath))
    }
}