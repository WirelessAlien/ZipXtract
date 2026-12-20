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
import com.wirelessalien.zipxtract.constant.BroadcastConstants.DELETE_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.NotificationIds
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.DeletionSafetyHelper
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class DeleteFilesService : Service() {

    private data class JobProgress(
        val processed: Int = 0,
        val total: Int = 0
    )

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("DeleteFilesService", "Unhandled coroutine exception", throwable)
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
        const val NOTIFICATION_ID = NotificationIds.DELETE_FILES_BASE
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        fileOperationsDao = FileOperationsDao(this)
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            createNotificationChannel()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, createNotification(0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, createNotification(0, 0))
            }
            isForeground = true
            true
        } catch (e: Exception) {
            val isNotAllowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            if (isNotAllowed || e is SecurityException) {
                Log.w("DeleteFilesService", "Failed to start foreground service", e)
                isForeground = false
                false
            } else {
                throw e
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val jobId = intent?.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        val safeJobId: String
        synchronized(stopLock) {
            latestStartId = startId
            if (!isForeground || activeJobs.get() <= 0) {
                if (!startForegroundCompat()) {
                    if (activeJobs.get() <= 0) {
                        stopSelf(startId)
                    }
                    return START_NOT_STICKY
                }
            }
            if (jobId == null) {
                if (activeJobs.get() <= 0) {
                    stopForegroundService()
                    stopSelf(latestStartId)
                }
                return START_NOT_STICKY
            }
            safeJobId = jobId
            activeJobs.incrementAndGet()
        }

        serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:DeleteFilesWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToDelete = fileOperationsDao.getFilesForJob(safeJobId).map { File(it) }
                deleteFiles(safeJobId, filesToDelete)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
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

    private suspend fun deleteFiles(jobId: String, files: List<File>) {
        val coroutineCtx = currentCoroutineContext()
        val isProtected = DeletionSafetyHelper.createProtectedPathChecker(this)
        val safeRoots = files.filter { file ->
            if (isProtected(file)) {
                android.util.Log.w("DeleteFilesService", "Refusing to delete protected path: ${file.absolutePath}")
                false
            } else {
                true
            }
        }

        var totalFilesCount = 0
        val countStack = ArrayDeque<File>()
        safeRoots.forEach { countStack.addLast(it) }
        while (countStack.isNotEmpty()) {
            coroutineCtx.ensureActive()
            val current = countStack.removeLast()
            if (isProtected(current)) continue
            totalFilesCount++
            jobProgressMap[jobId] = JobProgress(0, totalFilesCount)
            updateAggregatedNotification()
            if (!FileUtils.isSymbolicLink(current) && current.isDirectory) {
                current.listFiles()?.forEach { child ->
                    countStack.addLast(child)
                }
            }
        }
        jobProgressMap[jobId] = JobProgress(0, totalFilesCount)
        updateAggregatedNotification(force = true)

        var deletedFilesCount = 0
        val pathsToScan = mutableSetOf<String>()

        // Iterative post-order traversal (children before parent) without descending into symlinks.
        val traverseStack = ArrayDeque<Pair<File, Boolean>>()
        for (i in safeRoots.indices.reversed()) {
            traverseStack.addLast(safeRoots[i] to false)
        }
        while (traverseStack.isNotEmpty()) {
            coroutineCtx.ensureActive()
            val (currentFile, visited) = traverseStack.removeLast()
            if (isProtected(currentFile)) {
                android.util.Log.w("DeleteFilesService", "Refusing to delete protected path: ${currentFile.absolutePath}")
                continue
            }
            if (!visited && !FileUtils.isSymbolicLink(currentFile) && currentFile.isDirectory) {
                traverseStack.addLast(currentFile to true)
                val children = currentFile.listFiles()
                if (children != null) {
                    for (i in children.indices.reversed()) {
                        traverseStack.addLast(children[i] to false)
                    }
                }
            } else {
                pathsToScan.add(currentFile.absolutePath)
                if (currentFile.delete()) {
                    deletedFilesCount++
                    jobProgressMap[jobId] = JobProgress(deletedFilesCount, totalFilesCount)
                    updateAggregatedNotification()
                }
            }
        }

        FileUtils.scanFiles(this, pathsToScan)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                DELETE_NOTIFICATION_CHANNEL_ID,
                getString(R.string.delete_files_notification_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(progress: Int, total: Int): Notification {
        return NotificationCompat.Builder(this, DELETE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.delete_ongoing))
            .setContentText(getString(R.string.deleting_files, progress, total))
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
            if (!force && currentTime - lastNotifyTime < 500 && processed < total) {
                return
            }
            lastNotifyTime = currentTime
            val notification = createNotification(processed, total)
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