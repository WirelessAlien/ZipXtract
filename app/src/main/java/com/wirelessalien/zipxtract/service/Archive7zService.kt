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
import com.wirelessalien.zipxtract.helper.LazyRandomAccessFileInStream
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
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IOutCreateCallback
import net.sf.sevenzipjbinding.IOutItem7z
import net.sf.sevenzipjbinding.IOutStream
import net.sf.sevenzipjbinding.ISequentialInStream
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.OutItemFactory
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

class Archive7zService : Service() {

    private lateinit var fileOperationsDao: FileOperationsDao
    companion object {
        const val NOTIFICATION_ID = NotificationIds.ARCHIVE_7Z_BASE
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("Archive7zService", "Unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)
    private val jobLock = Any()
    @Volatile
    private var archiveJob: Job? = null
    @Volatile
    private var currentTaskId: Long? = null
    @Volatile
    private var isForeground = false

    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CANCEL_OPERATION) {
                val targetId = intent.getIntExtra(EXTRA_TARGET_NOTIFICATION_ID, -1)
                if (targetId != -1 && targetId != NOTIFICATION_ID) return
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
                Log.w("Archive7zService", "Failed to start foreground service", e)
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
        val rawArchiveName = intent?.getStringExtra(ServiceConstants.EXTRA_ARCHIVE_NAME) ?: run {
            stopForegroundService()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val archiveName = FileUtils.sanitizeArchiveName(rawArchiveName)
        val password = intent.getStringExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN)
            ?.takeIf { it.isNotBlank() }
            ?.let { com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.consume(it) }
        val compressionLevel = intent.getIntExtra(ServiceConstants.EXTRA_COMPRESSION_LEVEL, 1)
        val solid = intent.getBooleanExtra(ServiceConstants.EXTRA_SOLID, false)
        val threadCount = intent.getIntExtra(ServiceConstants.EXTRA_THREAD_COUNT, -1)
        val volumeSize = intent.getLongExtra(ServiceConstants.EXTRA_VOLUME_SIZE_BYTES, 0L)
        val jobId = intent.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        val destinationPath = intent.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)
        val headerEncryption = intent.getBooleanExtra(ServiceConstants.EXTRA_HEADER_ENCRYPTION, false)

        if (jobId == null) {
            EventBus.emit(AppEvent.ArchiveError(getString(R.string.general_error_msg), taskId))
            stopForegroundService()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        currentTaskId = taskId

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:Archive7zWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToArchive = fileOperationsDao.getFilesForJob(jobId)
                create7zFile(archiveName, password, compressionLevel, solid, threadCount, filesToArchive, destinationPath, headerEncryption, volumeSize)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Archive7zService", "Error creating 7z archive", e)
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
        archiveJob?.cancel()
        serviceScope.coroutineContext.cancelChildren()
        EventBus.emit(AppEvent.ArchiveError(getString(R.string.general_error_msg), currentTaskId))
        stopForegroundService()
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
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

    private fun create7zFile(
        archiveName: String,
        password: String?,
        compressionLevel: Int,
        solid: Boolean,
        threadCount: Int,
        filesToArchive: List<String>,
        destinationPath: String?,
        headerEncryption: Boolean,
        volumeSize: Long = 0L
    ) {
        val safeFilesToArchive = filesToArchive.filterNot { FileUtils.isSymbolicLink(File(it)) }
        if (safeFilesToArchive.isEmpty()) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        // Archive file of this run (new name, never an existing file) and whether it was written completely.
        var createdFile: File? = null
        var volumedOutStream: VolumedOutStream? = null
        var completed = false
        try {
            val firstFile = File(safeFilesToArchive.first())
            val baseDirectory = FileUtils.computeCommonParentDirectory(safeFilesToArchive.map { File(it) })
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

            // A stored archive (level 0, solid, names readable) is about as large as its input, so the volume
            // limit can be checked before compressing. Other settings are checked while streaming volumes.
            val storedOnly = compressionLevel == 0 && solid && !(!password.isNullOrEmpty() && headerEncryption)
            if (volumeSize > 0 && storedOnly) {
                val count = SevenZVolumeSplitter.volumeCount(
                    safeFilesToArchive.sumOf { val f = File(it); if (f.isDirectory) 0L else f.length() },
                    volumeSize
                )
                if (count > SevenZVolumeSplitter.MAX_VOLUMES) throw TooManyVolumesException(count, SevenZVolumeSplitter.MAX_VOLUMES)
            }
            var sevenZFile = File(parentDir, "$archiveName.7z")
            var counter = 1

            while (sevenZFile.exists() || (volumeSize > 0 && SevenZVolumeSplitter.hasAnyVolume(sevenZFile))) {
                sevenZFile = File(parentDir, "$archiveName ($counter).7z")
                counter++
            }

            val singleRaf: RandomAccessFile?
            val outStream: IOutStream
            if (volumeSize > 0) {
                singleRaf = null
                val stream = VolumedOutStream(sevenZFile, volumeSize) { archiveJob?.isActive == false }
                volumedOutStream = stream
                outStream = stream
            } else {
                createdFile = sevenZFile
                singleRaf = RandomAccessFile(sevenZFile, "rw")
                outStream = RandomAccessFileOutStream(singleRaf)
            }

            try {
                val outArchive = SevenZip.openOutArchive7z()

                if (!password.isNullOrEmpty() && headerEncryption) {
                    outArchive.setHeaderEncryption(true)
                }
                outArchive.setLevel(compressionLevel)
                outArchive.setSolid(solid)
                outArchive.setThreadCount(threadCount)

                val totalSize = safeFilesToArchive.sumOf {
                    val file = File(it)
                    if (file.isDirectory) 0L else file.length()
                }
                val lastProgress = java.util.concurrent.atomic.AtomicInteger(-1)
                val openStreams = ConcurrentHashMap<Int, Closeable>()

                try {
                    outArchive.createArchive(
                        outStream, safeFilesToArchive.size,
                        object : IOutCreateCallback<IOutItem7z>, ICryptoGetTextPassword {
                            override fun cryptoGetTextPassword(): String? {
                                return password
                            }

                            override fun setOperationResult(operationResultOk: Boolean) {
                                // Streams are closed in finally after createArchive completes to avoid
                                // closing an active stream when multi-threaded callbacks finish out of order.
                            }

                            override fun setTotal(total: Long) {

                            }

                            override fun setCompleted(complete: Long) {
                                if (archiveJob?.isActive == false) {
                                    throw ExtractionCancelledException()
                                }
                                val progress = if (totalSize > 0) ((complete.toDouble() / totalSize) * 100).toInt() else 0
                                while (true) {
                                    val current = lastProgress.get()
                                    if (progress <= current) break
                                    if (lastProgress.compareAndSet(current, progress)) {
                                        updateProgress(progress)
                                        break
                                    }
                                }
                            }

                            override fun getItemInformation(index: Int, outItemFactory: OutItemFactory<IOutItem7z>): IOutItem7z {
                                val item = outItemFactory.createOutItem()
                                val file = File(safeFilesToArchive[index])
                                val relativePath = FileUtils.toSafeRelativeArchivePath(file, baseDirectory)

                                item.dataSize = if (file.isDirectory) 0L else file.length()
                                item.propertyPath = relativePath
                                item.propertyIsDir = file.isDirectory
                                val lastModified = file.lastModified()
                                item.propertyLastModificationTime = Date(if (lastModified > 0) lastModified else System.currentTimeMillis())

                                return item
                            }

                            override fun getStream(i: Int): ISequentialInStream? {
                                val file = File(safeFilesToArchive[i])
                                if (file.isDirectory || FileUtils.isSymbolicLink(file)) return null
                                return try {
                                    val stream = LazyRandomAccessFileInStream(file)
                                    openStreams.put(i, stream)?.close()
                                    stream
                                } catch (ex: FileNotFoundException) {
                                    throw SevenZipException("File not found", ex)
                                }
                            }
                        })
                } finally {
                    for ((_, stream) in openStreams) {
                        try {
                            stream.close()
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                    openStreams.clear()
                    outArchive.close()
                }
            } finally {
                volumedOutStream?.close()
                singleRaf?.close()
            }
            val resultFile = if (volumedOutStream != null) {
                val volumes = volumedOutStream.volumes
                volumes.forEach { scanForNewFile(it) }
                volumes.first()
            } else {
                scanForNewFile(sevenZFile)
                sevenZFile
            }
            completed = true
            stopForegroundService()
            showCompletionNotification(resultFile)
            EventBus.emit(AppEvent.ArchiveComplete(resultFile.parent, currentTaskId))
        } catch (e: SevenZipException) {
            val tooMany = SevenZVolumeSplitter.tooManyVolumesOf(e)
            if (tooMany != null) {
                val message = getString(R.string.seven_z_too_many_volumes, tooMany.count, tooMany.limit)
                showErrorNotification(message)
                EventBus.emit(AppEvent.ArchiveError(message, currentTaskId))
            } else if (ExtractionSupport.isCancelled(e) || archiveJob?.isActive == false) {
                EventBus.emit(AppEvent.ArchiveCancelled(currentTaskId))
                stopForegroundService()
            } else {
                e.printStackTrace()
                showErrorNotification(e.message ?: getString(R.string.general_error_msg))
                EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
            }
        } catch (e: TooManyVolumesException) {
            val message = getString(R.string.seven_z_too_many_volumes, e.count, e.limit)
            showErrorNotification(message)
            EventBus.emit(AppEvent.ArchiveError(message, currentTaskId))
        } catch (e: IOException) {
            if (e.message == "Cancelled") {
                EventBus.emit(AppEvent.ArchiveCancelled(currentTaskId))
                stopForegroundService()
                return
            }
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
        } catch (e: OutOfMemoryError) {
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
        } finally {
            if (!completed) {
                createdFile?.delete()
                volumedOutStream?.deleteVolumes()
            }
        }
    }

    private val lastNotifyTime = java.util.concurrent.atomic.AtomicLong(0L)

    private fun updateProgress(progress: Int) {
        val currentTime = System.currentTimeMillis()
        val prev = lastNotifyTime.get()
        if ((currentTime - prev >= 500 || progress == 100 || progress == 0) &&
            (progress == 100 || progress == 0 || lastNotifyTime.compareAndSet(prev, currentTime))
        ) {
            if (progress == 100 || progress == 0) {
                lastNotifyTime.set(currentTime)
            }
            synchronized(jobLock) {
                if (!isForeground) return
                val notification = createNotification(progress)
                val notificationManager = getSystemService(NotificationManager::class.java)
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
            EventBus.emit(AppEvent.ArchiveProgress(progress, currentTaskId))
        }
    }

    private fun sendErrorBroadcast(errorMessage: String) {
        EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
    }

    private fun showCompletionNotification(file: File) {
        stopForegroundService()

        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_DIRECTORY
            putExtra(MainActivity.EXTRA_DIRECTORY_PATH, file.parent)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            MainActivity.attachInternalNonce(this@Archive7zService, this)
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