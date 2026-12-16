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
import android.app.Service
import android.content.pm.ServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.constant.BroadcastConstants.DELETE_NOTIFICATION_CHANNEL_ID
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.DeletionSafetyHelper
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class DeleteFilesService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activeJobs = AtomicInteger(0)
    @Volatile
    private var latestStartId = -1

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = 23
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat() {
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, createNotification(0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, createNotification(0, 0))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        fileOperationsDao = FileOperationsDao(this)
        startForegroundCompat()
        val jobId = intent?.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
        if (jobId == null) {
            if (activeJobs.get() <= 0) {
                stopForegroundService()
                stopSelf(latestStartId)
            }
            return START_NOT_STICKY
        }

        activeJobs.incrementAndGet()
        serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:DeleteFilesWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val filesToDelete = fileOperationsDao.getFilesForJob(jobId).map { File(it) }
                deleteFiles(filesToDelete)
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                try {
                    fileOperationsDao.deleteFilesForJob(jobId)
                } catch (_: Exception) {
                }
                if (wakeLock.isHeld) wakeLock.release()
                if (activeJobs.decrementAndGet() <= 0) {
                    stopForegroundService()
                    if (latestStartId != -1) {
                        stopSelf(latestStartId)
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        serviceScope.cancel()
        stopForegroundService()
        stopSelf(startId)
    }

    private fun deleteFiles(files: List<File>) {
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
        fun countSafe(file: File) {
            if (isProtected(file)) return
            if (FileUtils.isSymbolicLink(file)) {
                totalFilesCount++
                updateNotification(0, totalFilesCount)
                return
            }
            if (file.isDirectory) {
                file.listFiles()?.forEach { countSafe(it) }
            }
            totalFilesCount++
            updateNotification(0, totalFilesCount)
        }
        safeRoots.forEach { countSafe(it) }
        updateNotification(0, totalFilesCount, true)

        var deletedFilesCount = 0
        val pathsToScan = mutableSetOf<String>()

        fun deleteSafe(currentFile: File) {
            if (isProtected(currentFile)) {
                android.util.Log.w("DeleteFilesService", "Refusing to delete protected path: ${currentFile.absolutePath}")
                return
            }
            if (FileUtils.isSymbolicLink(currentFile)) {
                pathsToScan.add(currentFile.absolutePath)
                if (currentFile.delete()) {
                    deletedFilesCount++
                    updateNotification(deletedFilesCount, totalFilesCount)
                }
                return
            }
            if (currentFile.isDirectory) {
                currentFile.listFiles()?.forEach { child ->
                    deleteSafe(child)
                }
            }
            pathsToScan.add(currentFile.absolutePath)
            if (currentFile.delete()) {
                deletedFilesCount++
                updateNotification(deletedFilesCount, totalFilesCount)
            }
        }

        for (file in safeRoots) {
            deleteSafe(file)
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

    private var lastNotifyTime = 0L

    private fun updateNotification(progress: Int, total: Int, force: Boolean = false) {
        val currentTime = System.currentTimeMillis()
        if (force || currentTime - lastNotifyTime >= 500 || progress == total) {
            lastNotifyTime = currentTime
            val notification = createNotification(progress, total)
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundService() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.cancel(NOTIFICATION_ID)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}