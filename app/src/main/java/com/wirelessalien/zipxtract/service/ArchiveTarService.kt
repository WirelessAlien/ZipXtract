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
import com.wirelessalien.zipxtract.helper.LazyRandomAccessFileInStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import net.sf.sevenzipjbinding.IOutCreateCallback
import net.sf.sevenzipjbinding.IOutItemTar
import net.sf.sevenzipjbinding.ISequentialInStream
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import net.sf.sevenzipjbinding.impl.OutItemFactory
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import net.sf.sevenzipjbinding.impl.RandomAccessFileOutStream
import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.lzma.LZMACompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Date

class ArchiveTarService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("ArchiveTarService", "Unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = NotificationIds.ARCHIVE_TAR_BASE
    }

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
                Log.w("ArchiveTarService", "Failed to start foreground service", e)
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
        val jobId = intent.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        if (jobId == null) {
            EventBus.emit(AppEvent.ArchiveError(getString(R.string.general_error_msg), taskId))
            stopForegroundService()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        currentTaskId = taskId
        val compressionFormat = intent.getStringExtra(ServiceConstants.EXTRA_COMPRESSION_FORMAT) ?: "TAR_ONLY"
        val compressionLevel = intent.getIntExtra(ServiceConstants.EXTRA_COMPRESSION_LEVEL, 3)
        val destinationPath = intent.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:ArchiveTarWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToArchive = fileOperationsDao.getFilesForJob(jobId)
                createTarFile(archiveName, filesToArchive, compressionFormat, compressionLevel, destinationPath)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ArchiveTarService", "Error creating tar archive", e)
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

    private fun sendErrorBroadcast(errorMessage: String) {
        EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
    }

    private fun createTarFile(archiveName: String, filesToArchive: List<String>, compressionFormat: String, compressionLevel: Int, destinationPath: String?) {
        val safeFilesToArchive = filesToArchive.filterNot { FileUtils.isSymbolicLink(File(it)) }
        if (safeFilesToArchive.isEmpty()) {
            val errorMessage = getString(R.string.no_files_to_archive)
            showErrorNotification(errorMessage)
            EventBus.emit(AppEvent.ArchiveError(errorMessage, currentTaskId))
            stopForegroundService()
            return
        }

        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        val safeLevel = compressionLevel.coerceIn(0, 22)

        try {
            val firstFile = File(safeFilesToArchive.first())
            val baseDirectory = FileUtils.computeCommonParentDirectory(safeFilesToArchive.map { File(it) })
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

            val extension = getExtension(compressionFormat)
            var tarFile = File(parentDir, "$archiveName$extension")
            var counter = 1

            while (tarFile.exists()) {
                tarFile = File(parentDir, "$archiveName ($counter)$extension")
                counter++
            }

            val finalTarFile = tarFile
            var tempTarFile: File? = null
            var completed = false

            val openedRafs = mutableListOf<java.io.Closeable>()
            val compressionActive = compressionFormat != "TAR_ONLY"
            try {
                if (!compressionActive) {
                    // Direct TAR creation (no intermediate compression)
                    RandomAccessFile(finalTarFile, "rw").use { raf ->
                        SevenZip.openOutArchiveTar().use { outArchive ->
                            outArchive.createArchive(
                                RandomAccessFileOutStream(raf), safeFilesToArchive.size,
                                createArchiveCallback(safeFilesToArchive, baseDirectory, compressionActive, openedRafs)
                            )
                        }
                    }
                } else {
                    // Two-step: 1. Create temporary TAR next to destination, 2. Compress temporary TAR
                    tempTarFile = File.createTempFile(".archive-", ".tar.tmp", finalTarFile.parentFile ?: cacheDir)
                    RandomAccessFile(tempTarFile, "rw").use { tempRaf ->
                        SevenZip.openOutArchiveTar().use { outArchive ->
                            outArchive.createArchive(
                                RandomAccessFileOutStream(tempRaf), safeFilesToArchive.size,
                                createArchiveCallback(safeFilesToArchive, baseDirectory, compressionActive, openedRafs)
                            )
                        }
                    }

                    tempTarFile.inputStream().use { fis ->
                        BufferedOutputStream(finalTarFile.outputStream()).use { bos ->
                            val compressorOutputStream = when (compressionFormat) {
                                CompressorStreamFactory.LZMA -> LZMACompressorOutputStream(bos)
                                CompressorStreamFactory.BZIP2 -> BZip2CompressorOutputStream(bos)
                                CompressorStreamFactory.XZ -> XZCompressorOutputStream(bos)
                                CompressorStreamFactory.ZSTANDARD -> ZstdOutputStream(bos).apply { setLevel(safeLevel) }
                                CompressorStreamFactory.GZIP -> GzipCompressorOutputStream(bos)
                                else -> bos
                            }
                            compressorOutputStream.use { cos ->
                                val tempTarSize = tempTarFile.length()
                                if (tempTarSize > 0) {
                                    var bytesCopied = 0L
                                    val buffer = ByteArray(65536) // 64KB buffer
                                    var bytes = fis.read(buffer)
                                    var lastProgress = -1
                                    while (bytes >= 0) {
                                        if (archiveJob?.isActive == false) {
                                            throw ExtractionCancelledException()
                                        }
                                        cos.write(buffer, 0, bytes)
                                        bytesCopied += bytes
                                        val compressionProgress = ((bytesCopied.toDouble() / tempTarSize) * 50).toInt()
                                        val totalProgress = 50 + compressionProgress
                                        if (totalProgress > lastProgress) {
                                            lastProgress = totalProgress
                                            updateProgress(totalProgress)
                                        }
                                        bytes = fis.read(buffer)
                                    }
                                }
                            }
                        }
                    }
                }
                completed = true
                stopForegroundService()
                showCompletionNotification(finalTarFile)
                scanForNewFile(finalTarFile)
                EventBus.emit(AppEvent.ArchiveComplete(finalTarFile.parent, currentTaskId))

            } catch (e: SevenZipException) {
                if (ExtractionSupport.isCancelled(e) || archiveJob?.isActive == false) {
                    EventBus.emit(AppEvent.ArchiveCancelled(currentTaskId))
                } else {
                    e.printStackTrace()
                    showErrorNotification(e.message ?: getString(R.string.general_error_msg))
                    EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
                }
            } catch (e: IOException) {
                e.printStackTrace()
                showErrorNotification(e.message ?: getString(R.string.general_error_msg))
                EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
            } catch (e: OutOfMemoryError) {
                e.printStackTrace()
                showErrorNotification(e.message ?: getString(R.string.general_error_msg))
                EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
            } finally {
                openedRafs.forEach { raf ->
                    try {
                        raf.close()
                    } catch (_: IOException) {
                    }
                }
                openedRafs.clear()
                tempTarFile?.delete()
                // finalTarFile is a name that did not exist before this run, so it is safe to remove
                if (!completed) ExtractionSupport.discard(finalTarFile)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            showErrorNotification(e.message ?: getString(R.string.general_error_msg))
            EventBus.emit(AppEvent.ArchiveError(e.message, currentTaskId))
            stopForegroundService()
        }
    }

    private fun createArchiveCallback(
        filesToArchive: List<String>,
        baseDirectory: String,
        compressionActive: Boolean,
        openedRafs: MutableList<java.io.Closeable>
    ): IOutCreateCallback<IOutItemTar> {
        val totalSize = filesToArchive.sumOf {
            val f = File(it)
            if (f.isDirectory) 0L else f.length()
        }
        var currentStream: java.io.Closeable? = null
        return object : IOutCreateCallback<IOutItemTar> {
            override fun setOperationResult(operationResultOk: Boolean) {
                try {
                    currentStream?.close()
                } catch (_: IOException) {
                }
                currentStream?.let { openedRafs.remove(it) }
                currentStream = null
            }

            override fun setTotal(total: Long) {}

            var lastProgress = -1

            override fun setCompleted(complete: Long) {
                if (archiveJob?.isActive == false) {
                    throw ExtractionCancelledException()
                }
                var progress = if (totalSize > 0) ((complete.toDouble() / totalSize) * 100).toInt() else 0
                if (compressionActive) {
                    progress /= 2 // Scale to 0-50
                }
                if (progress > lastProgress) {
                    lastProgress = progress
                    updateProgress(progress)
                }
            }

            override fun getItemInformation(index: Int, outItemFactory: OutItemFactory<IOutItemTar>): IOutItemTar {
                val item = outItemFactory.createOutItem()
                val file = File(filesToArchive[index])
                val relativePath = FileUtils.toSafeRelativeArchivePath(file, baseDirectory)

                item.dataSize = if (file.isDirectory) 0L else file.length()
                item.propertyPath = relativePath
                item.propertyIsDir = file.isDirectory
                val lastModified = file.lastModified()
                item.propertyLastModificationTime = Date(if (lastModified > 0) lastModified else System.currentTimeMillis())

                return item
            }

            override fun getStream(i: Int): ISequentialInStream? {
                val file = File(filesToArchive[i])
                if (file.isDirectory || FileUtils.isSymbolicLink(file)) return null
                return try {
                    val stream = LazyRandomAccessFileInStream(file)
                    currentStream = stream
                    openedRafs.add(stream)
                    stream
                } catch (ex: java.io.FileNotFoundException) {
                    throw SevenZipException("File not found", ex)
                }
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

    private fun getExtension(compressionFormat: String): String {
        return when (compressionFormat) {
            CompressorStreamFactory.LZMA -> ".tar.lzma"
            CompressorStreamFactory.BZIP2 -> ".tar.bz2"
            CompressorStreamFactory.XZ -> ".tar.xz"
            CompressorStreamFactory.ZSTANDARD -> ".tar.zst"
            CompressorStreamFactory.GZIP -> ".tar.gz"
            else -> ".tar"
        }
    }

    private fun showCompletionNotification(file: File) {
        stopForegroundService()

        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_OPEN_DIRECTORY
            putExtra(MainActivity.EXTRA_DIRECTORY_PATH, file.parent)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            MainActivity.attachInternalNonce(this@ArchiveTarService, this)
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