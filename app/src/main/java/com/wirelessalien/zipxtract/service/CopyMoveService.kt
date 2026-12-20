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
import android.app.Service
import android.content.pm.ServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.constant.BroadcastConstants.COPY_MOVE_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.NotificationIds
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class CopyMoveService : Service() {

    private data class JobProgress(
        val processed: Int = 0,
        val total: Int = 0,
        val isCopyAction: Boolean = true
    )

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("CopyMoveService", "Unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)
    private val activeJobs = AtomicInteger(0)
    private val jobProgressMap = ConcurrentHashMap<String, JobProgress>()
    private val stopLock = Any()
    @Volatile
    private var latestStartId = -1

    private lateinit var fileOperationsDao: FileOperationsDao
    @Volatile
    private var isForeground = false

    companion object {
        const val NOTIFICATION_ID = NotificationIds.COPY_MOVE_BASE
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        fileOperationsDao = FileOperationsDao(this)
    }

    private fun startForegroundCompat(isCopyAction: Boolean): Boolean {
        return try {
            createNotificationChannel()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, createNotification(0, 0, isCopyAction), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, createNotification(0, 0, isCopyAction))
            }
            isForeground = true
            true
        } catch (e: Exception) {
            val isNotAllowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            if (isNotAllowed || e is SecurityException) {
                Log.w("CopyMoveService", "Failed to start foreground service", e)
                isForeground = false
                false
            } else {
                throw e
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val jobId = intent?.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        val destinationPath = intent?.getStringExtra(ServiceConstants.EXTRA_DESTINATION_PATH)
        val isCopyAction = intent?.getBooleanExtra(ServiceConstants.EXTRA_IS_COPY_ACTION, true)

        val safeJobId: String
        val safeDestinationPath: String
        val safeIsCopyAction: Boolean
        synchronized(stopLock) {
            latestStartId = startId
            if (!isForeground || activeJobs.get() <= 0) {
                if (!startForegroundCompat(isCopyAction ?: true)) {
                    if (activeJobs.get() <= 0) {
                        stopSelf(startId)
                    }
                    return START_NOT_STICKY
                }
            }
            if (jobId == null || destinationPath == null || isCopyAction == null) {
                if (activeJobs.get() <= 0) {
                    stopForegroundService()
                    stopSelf(latestStartId)
                }
                return START_NOT_STICKY
            }
            safeJobId = jobId
            safeDestinationPath = destinationPath
            safeIsCopyAction = isCopyAction
            activeJobs.incrementAndGet()
        }

        serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:CopyMoveWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filePairs = fileOperationsDao.getFilePairsForJob(safeJobId)
                copyMoveFiles(safeJobId, filePairs, safeDestinationPath, safeIsCopyAction)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("CopyMoveService", "Copy/move operation failed", e)
            } finally {
                jobProgressMap.remove(safeJobId)
                try {
                    fileOperationsDao.deleteFilesForJob(safeJobId)
                } catch (_: Exception) {
                }
                if (wakeLock.isHeld) wakeLock.release()
                synchronized(stopLock) {
                    if (activeJobs.decrementAndGet() <= 0) {
                        stopForegroundService()
                        if (latestStartId != -1) {
                            stopSelf(latestStartId)
                        }
                    } else {
                        updateAggregatedNotification(force = true)
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        serviceScope.coroutineContext.cancelChildren()
        synchronized(stopLock) {
            stopForegroundService()
            stopSelf()
        }
    }

    private suspend fun copyMoveFiles(jobId: String, filePairs: List<Pair<String, String?>>, destinationPath: String, isCopyAction: Boolean) {
        val coroutineCtx = currentCoroutineContext()
        val files = filePairs.map { (path, destName) -> File(path) to destName }
        var totalFilesCount = 0
        for ((file, _) in files) {
            coroutineCtx.ensureActive()
            totalFilesCount += FileUtils.countTotalFiles(file)
        }

        var processedFilesCount = 0
        val pathsToScan = mutableSetOf<String>()
        var hadFailure = false

        jobProgressMap[jobId] = JobProgress(0, totalFilesCount, isCopyAction)
        updateAggregatedNotification(force = true)

        val progressCallback: (Int) -> Unit = { count ->
            processedFilesCount += count
            jobProgressMap[jobId] = JobProgress(processedFilesCount, totalFilesCount, isCopyAction)
            updateAggregatedNotification()
        }

        for ((file, customName) in files) {
            coroutineCtx.ensureActive()
            val targetName = customName ?: file.name
            val destinationFile = File(destinationPath, targetName)
            if (FileUtils.isSelfOrSubdirectory(file, destinationFile)) {
                continue // Skip if destination is the same as source or inside source directory
            }

            if (isCopyAction) {
                val ok = FileUtils.copyRecursively(
                    source = file,
                    destination = destinationFile,
                    overwrite = true,
                    progressCallback = progressCallback,
                    scanCallback = { dest ->
                        pathsToScan.add(dest.absolutePath)
                    },
                    isCancelled = { !coroutineCtx.isActive }
                )
                if (!ok && coroutineCtx.isActive) {
                    hadFailure = true
                    Log.w("CopyMoveService", "Failed to copy: ${file.absolutePath}")
                }
            } else {
                val ok = FileUtils.smartMove(
                    source = file,
                    destination = destinationFile,
                    overwrite = true,
                    progressCallback = progressCallback,
                    scanCallback = { src, dest ->
                        pathsToScan.add(src.absolutePath)
                        pathsToScan.add(dest.absolutePath)
                    },
                    isCancelled = { !coroutineCtx.isActive }
                )
                if (!ok && coroutineCtx.isActive) {
                    hadFailure = true
                    Log.w("CopyMoveService", "Failed or partially failed to move: ${file.absolutePath}")
                }
            }
        }

        if (hadFailure && coroutineCtx.isActive) {
            val errorNotification = NotificationCompat.Builder(this, COPY_MOVE_NOTIFICATION_CHANNEL_ID)
                .setContentTitle(getString(R.string.general_error_msg))
                .setContentText(if (isCopyAction) getString(R.string.copying_files) else getString(R.string.moving_files))
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setAutoCancel(true)
                .build()
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID + 1, errorNotification)
        }

        FileUtils.scanFiles(this, pathsToScan)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                COPY_MOVE_NOTIFICATION_CHANNEL_ID,
                getString(R.string.copy_move_files_notification_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(progress: Int, total: Int, isCopyAction: Boolean): Notification {
        val title = if (isCopyAction) {
            getString(R.string.copying_files)
        } else {
            getString(R.string.moving_files)
        }
        val contentText = if (isCopyAction) {
            getString(R.string.copying_files_progress, progress, total)
        } else {
            getString(R.string.moving_files_progress, progress, total)
        }

        return NotificationCompat.Builder(this, COPY_MOVE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setProgress(total, progress, false)
            .setOngoing(true)
            .build()
    }

    @Volatile
    private var lastNotifyTime = 0L

    private fun updateAggregatedNotification(force: Boolean = false) {
        val currentTime = System.currentTimeMillis()
        synchronized(stopLock) {
            if (!isForeground) return
            val snapshot = jobProgressMap.values.toList()
            if (snapshot.isEmpty()) return
            val total = snapshot.sumOf { it.total }
            val processed = snapshot.sumOf { it.processed }
            if (!force && currentTime - lastNotifyTime < 500 && processed < total && processed != 0) {
                return
            }
            lastNotifyTime = currentTime
            val allCopy = snapshot.all { it.isCopyAction }
            val allMove = snapshot.none { it.isCopyAction }
            val notification = if (allCopy || allMove) {
                createNotification(processed, total, allCopy)
            } else {
                NotificationCompat.Builder(this, COPY_MOVE_NOTIFICATION_CHANNEL_ID)
                    .setContentTitle("${getString(R.string.copying_files)} / ${getString(R.string.moving_files)}")
                    .setContentText("$processed / $total")
                    .setSmallIcon(R.drawable.ic_notification_icon)
                    .setProgress(total, processed, false)
                    .setOngoing(true)
                    .build()
            }
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundService() {
        if (!isForeground) return
        isForeground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.cancel(NOTIFICATION_ID)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}