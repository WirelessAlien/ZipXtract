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
import com.github.luben.zstd.ZstdOutputStream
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import org.apache.commons.compress.compressors.CompressorException
import org.apache.commons.compress.compressors.CompressorStreamFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

class CompressCsArchiveService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("CompressCsArchiveService", "Unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = NotificationIds.COMPRESS_CS_BASE
        const val ZSTD_FORMAT = "zstd"
    }

    private val jobLock = Any()
    @Volatile
    private var compressionJob: Job? = null
    @Volatile
    private var currentTaskId: Long? = null
    @Volatile
    private var isForeground = false

    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CANCEL_OPERATION) {
                val targetId = intent.getIntExtra(EXTRA_TARGET_NOTIFICATION_ID, -1)
                if (targetId != -1 && targetId != NOTIFICATION_ID) return
                compressionJob?.cancel()
                EventBus.emit(AppEvent.ArchiveCancelled(currentTaskId))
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
                Log.w("CompressCsArchiveService", "Failed to start foreground service", e)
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
            if (compressionJob?.isCompleted == false) {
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
        val jobId = intent?.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        val compressionFormat = intent?.getStringExtra(ServiceConstants.EXTRA_COMPRESSION_FORMAT)
        val destinationPath = intent?.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)

        if (jobId == null || compressionFormat == null) {
            EventBus.emit(AppEvent.ArchiveError(getString(R.string.general_error_msg), taskId))
            stopForegroundService()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        currentTaskId = taskId

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:CompressCsArchiveWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToCompress = fileOperationsDao.getFilesForJob(jobId)
                if (filesToCompress.isEmpty()) {
                    val errorMessage = getString(R.string.no_files_to_archive)
                    showErrorNotification(errorMessage)
                    EventBus.emit(AppEvent.ArchiveError(errorMessage, taskId))
                    return@launch
                }
                if (filesToCompress.size > 1) {
                    Log.w("CompressCsArchiveService", "This service only supports single file compression. Only the first file will be compressed.")
                }
                val filePath = filesToCompress[0]

                if (compressionFormat == ZSTD_FORMAT) {
                    compressWithZstd(filePath, compressionFormat, destinationPath)
                } else {
                    compressArchive(filePath, compressionFormat, destinationPath)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("CompressCsArchiveService", "Error compressing archive", e)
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
                    if (compressionJob === launchedJob) {
                        compressionJob = null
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
            compressionJob = launchedJob
        }
        launchedJob.start()

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        compressionJob?.cancel()
        serviceScope.coroutineContext.cancelChildren()
        EventBus.emit(AppEvent.ArchiveError(getString(R.string.general_error_msg), currentTaskId))
        stopForegroundService()
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (compressionJob?.isActive == true) {
            EventBus.emit(AppEvent.ArchiveCancelled(currentTaskId))
        }
        serviceScope.cancel()
        compressionJob?.cancel()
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
            .setContentTitle(getString(R.string.compression_ongoing))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setProgress(100, progress, progress == 0)
            .setOngoing(true)
            .addAction(R.drawable.ic_close, getString(R.string.cancel), cancelPendingIntent)

        return builder.build()
    }

    private fun compressArchive(filePath: String, format: String, destinationPath: String?) {

        if (filePath.isEmpty()) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        val file = File(filePath)
        val buffer = ByteArray(65536)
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
            val isInternalDir = FileUtils.isInsideDataDir(this, file)
            if (isInternalDir) {
                parentDir = Environment.getExternalStorageDirectory()
            } else {
                parentDir = file.parentFile ?: Environment.getExternalStorageDirectory()
            }
        }

        if (FileUtils.isInsideDataDir(this, parentDir)) {
            val errorMessage = getString(R.string.destination_not_writable)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        if (FileUtils.isSymbolicLink(file)) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        var outputFile = if (format == CompressorStreamFactory.BZIP2) {
            File(parentDir, "${File(filePath).name}.bz2")
        } else {
            File(parentDir, "${File(filePath).name}.$format")
        }
        var counter = 1

        while (outputFile.exists()) {
            outputFile = if (format == CompressorStreamFactory.BZIP2) {
                File(parentDir, "($counter)${File(filePath).name}.bz2")
            } else {
                File(parentDir, "($counter)${File(filePath).name}.$format")
            }
            counter++
        }

        var completed = false
        var fin: InputStream? = null
        var outStream: OutputStream? = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                fin = Files.newInputStream(file.toPath())
                outStream = Files.newOutputStream(outputFile.toPath())
            } else {
                fin = FileInputStream(file)
                outStream = FileOutputStream(outputFile)
            }

            BufferedInputStream(fin).use { inStream ->
                BufferedOutputStream(outStream).use { bufferedOutStream ->
                    CompressorStreamFactory().createCompressorOutputStream(format, bufferedOutStream).use { compressorOutputStream ->
                        val totalBytes = file.length()
                        var bytesRead = 0L

                        var n: Int
                        var lastProgress = -1
                        while (inStream.read(buffer).also { n = it } != -1) {
                            if (compressionJob?.isActive == false) {
                                return
                            }
                            compressorOutputStream.write(buffer, 0, n)
                            bytesRead += n
                            val progress = if (totalBytes > 0L) (bytesRead * 100 / totalBytes).toInt() else 100
                            if (progress > lastProgress) {
                                lastProgress = progress
                                updateProgress(progress)
                            }
                        }
                    }
                }
            }

            completed = true
            showCompletionNotification(outputFile)
            scanForNewFile(outputFile)
            EventBus.emit(AppEvent.ArchiveComplete(outputFile.parent, currentTaskId))

        } catch (e: CompressorException) {
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ArchiveError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        } catch (e: IOException) {
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ArchiveError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        } catch (e: Exception) {
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ArchiveError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        } finally {
            try { fin?.close() } catch (_: IOException) {}
            try { outStream?.close() } catch (_: IOException) {}
            if (!completed && outputFile.exists()) {
                outputFile.delete()
            }
            stopForegroundService()
        }
    }

    private fun compressWithZstd(inputFilePath: String, format: String, destinationPath: String?) {

        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        val compressionLevel = sharedPreferences.getString("zstd_compression_level", "3")?.toIntOrNull() ?: 3
        val safeLevel = compressionLevel.coerceIn(0, 22)

        if (inputFilePath.isEmpty()) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        val file = File(inputFilePath)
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
            val isInternalDir = FileUtils.isInsideDataDir(this, file)
            if (isInternalDir) {
                parentDir = Environment.getExternalStorageDirectory()
            } else {
                parentDir = file.parentFile ?: Environment.getExternalStorageDirectory()
            }
        }

        if (FileUtils.isInsideDataDir(this, parentDir)) {
            val errorMessage = getString(R.string.destination_not_writable)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        if (FileUtils.isSymbolicLink(file)) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        var outputFile = File(parentDir, "${file.name}.$format")
        var counter = 1

        while (outputFile.exists()) {
            outputFile = File(parentDir, "($counter)${file.name}.$format")
            counter++
        }

        var completed = false
        try {
            ZstdOutputStream(FileOutputStream(outputFile)).apply {
                setLevel(safeLevel)
            }.use { compressor ->
                FileInputStream(file).use { inputStream ->
                    val buffer = ByteArray(65536)
                    var bytesRead: Int
                    val totalBytes = file.length()
                    var bytesProcessed = 0L
                    var lastProgress = -1

                    while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                        if (compressionJob?.isActive == false) {
                            return
                        }
                        compressor.write(buffer, 0, bytesRead)
                        bytesProcessed += bytesRead

                        // Update progress (0-100%)
                        val progress = if (totalBytes > 0L) (bytesProcessed * 100 / totalBytes).toInt() else 100
                        if (progress > lastProgress) {
                            lastProgress = progress
                            updateProgress(progress)
                        }
                    }
                }
            }

            completed = true
            showCompletionNotification(outputFile)
            scanForNewFile(outputFile)
            EventBus.emit(AppEvent.ArchiveComplete(outputFile.parent, currentTaskId))

        } catch (e: Exception) {
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ArchiveError(e.message ?: getString(R.string.general_error_msg), currentTaskId))
        } finally {
            if (!completed && outputFile.exists()) {
                outputFile.delete()
            }
            stopForegroundService()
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

    private fun showCompletionNotification(file: File) {
        stopForegroundService()

        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_DIRECTORY
            putExtra(MainActivity.EXTRA_DIRECTORY_PATH, file.parent)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            MainActivity.attachInternalNonce(this@CompressCsArchiveService, this)
        }

        val pendingIntent = PendingIntent.getActivity(this, NOTIFICATION_ID + 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notification = NotificationCompat.Builder(this, ARCHIVE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.compression_completed))
            .setContentText(file.name)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${file.name} - ${file.parent}"))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID + 1, notification)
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

    private fun scanForNewFile(file: File) {
        FileUtils.scanFiles(this, listOf(file.absolutePath))
    }
}