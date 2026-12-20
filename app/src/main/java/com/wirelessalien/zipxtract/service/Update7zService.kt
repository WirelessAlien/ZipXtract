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
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.pm.ServiceInfo
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.constant.BroadcastConstants
import com.wirelessalien.zipxtract.constant.NotificationIds
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.FileOperationsDao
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
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IOutCreateCallback
import net.sf.sevenzipjbinding.IOutItem7z
import net.sf.sevenzipjbinding.ISequentialInStream
import net.sf.sevenzipjbinding.PropID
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
import java.util.concurrent.ConcurrentHashMap

class Update7zService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("Update7zService", "Unhandled coroutine exception", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)

    private lateinit var fileOperationsDao: FileOperationsDao

    companion object {
        const val NOTIFICATION_ID = NotificationIds.UPDATE_7Z_BASE
    }

    private val jobLock = Any()
    @Volatile
    private var updateJob: Job? = null
    @Volatile
    private var isForeground = false
    private lateinit var notificationManager: NotificationManager
    private lateinit var notificationBuilder: NotificationCompat.Builder
    private var totalSize: Long = 0
    private var lastProgress = -1

    private val cancelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BroadcastConstants.ACTION_CANCEL_OPERATION) {
                val targetId = intent.getIntExtra(BroadcastConstants.EXTRA_TARGET_NOTIFICATION_ID, -1)
                if (targetId != -1 && targetId != NOTIFICATION_ID) return
                updateJob?.cancel()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        fileOperationsDao = FileOperationsDao(this)
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        ContextCompat.registerReceiver(
            this,
            cancelReceiver,
            IntentFilter(BroadcastConstants.ACTION_CANCEL_OPERATION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notificationBuilder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notificationBuilder.build())
            }
            isForeground = true
            true
        } catch (e: Exception) {
            val isNotAllowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            if (isNotAllowed || e is SecurityException) {
                Log.w("Update7zService", "Failed to start foreground service", e)
                isForeground = false
                false
            } else {
                throw e
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(jobLock) {
            if (updateJob?.isCompleted == false) {
                if (!isForeground) {
                    notificationBuilder = createNotificationBuilder()
                    startForegroundCompat()
                }
                val rejectedAddJobId = intent?.getStringExtra(ServiceConstants.EXTRA_ITEMS_TO_ADD_JOB_ID)
                val rejectedRemoveJobId = intent?.getStringExtra(ServiceConstants.EXTRA_ITEMS_TO_REMOVE_JOB_ID)
                if (rejectedAddJobId != null || rejectedRemoveJobId != null) {
                    serviceScope.launch {
                        try {
                            rejectedAddJobId?.let { fileOperationsDao.deleteFilesForJob(it) }
                            rejectedRemoveJobId?.let { fileOperationsDao.deleteFilesForJob(it) }
                        } catch (_: Exception) {
                        }
                    }
                }
                return START_NOT_STICKY
            }
        }
        lastProgress = -1
        notificationBuilder = createNotificationBuilder()
        if (!startForegroundCompat()) {
            EventBus.emit(AppEvent.ArchiveError(getString(R.string.fgs_start_not_allowed)))
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val archivePath = intent?.getStringExtra(ServiceConstants.EXTRA_ARCHIVE_PATH) ?: run {
            stopForegroundService()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val itemsToAddJobId = intent.getStringExtra(ServiceConstants.EXTRA_ITEMS_TO_ADD_JOB_ID)
        val itemsToRemoveJobId = intent.getStringExtra(ServiceConstants.EXTRA_ITEMS_TO_REMOVE_JOB_ID)
        val updateMode = SevenZUpdateMode.fromName(intent.getStringExtra(ServiceConstants.EXTRA_UPDATE_MODE))
        val password = intent.getStringExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN)
            ?.takeIf { it.isNotBlank() }
            ?.let { com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.consume(it) }
            ?.takeIf { it.isNotEmpty() }

        var launchedJob: Job? = null
        launchedJob = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZipXtract:Update7zWakeLock")
            wakeLock.acquire(60 * 60 * 1000L /*1 hour*/)
            try {
                val itemsToAdd = itemsToAddJobId?.let { fileOperationsDao.getFilePairsForJob(it) }
                val itemsToRemovePaths = itemsToRemoveJobId?.let { fileOperationsDao.getFilesForJob(it) }

                update7zFile(archivePath, itemsToAdd, itemsToRemovePaths, updateMode, password)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Update7zService", "Error updating 7z archive", e)
                EventBus.emit(AppEvent.ArchiveError(e.message ?: getString(R.string.error_updating_archive)))
            } finally {
                try {
                    itemsToAddJobId?.let { fileOperationsDao.deleteFilesForJob(it) }
                    itemsToRemoveJobId?.let { fileOperationsDao.deleteFilesForJob(it) }
                } catch (_: Exception) {
                }
                if (wakeLock.isHeld) wakeLock.release()
                val shouldStop = synchronized(jobLock) {
                    if (updateJob === launchedJob) {
                        updateJob = null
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
            updateJob = launchedJob
        }
        launchedJob.start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        updateJob?.cancel()
        serviceScope.coroutineContext.cancelChildren()
        EventBus.emit(AppEvent.ArchiveError(getString(R.string.error_updating_archive)))
        stopForegroundService()
        stopSelf()
    }

    private fun update7zFile(
        archivePath: String,
        itemsToAdd: List<Pair<String, String?>>?,
        itemsToRemovePaths: List<String>?,
        updateMode: SevenZUpdateMode,
        password: String?
    ) {
        val closeables = ArrayList<Closeable>()
        var tmpFile: File? = null
        var success = false
        var errorMessage: String? = null
        var opened = false
        var headerEncrypted = false
        val openStreams = ConcurrentHashMap<Int, Closeable>()
        var cancelled = false
        try {
            val inStream = RandomAccessFileInStream(RandomAccessFile(archivePath, "r"))
            closeables.add(inStream)
            // The open callback supplies the password, needed when file names (headers) are encrypted.
            val openCallback = object : IArchiveOpenCallback, ICryptoGetTextPassword {
                override fun setTotal(files: Long?, bytes: Long?) {}
                override fun setCompleted(files: Long?, bytes: Long?) {}
                override fun cryptoGetTextPassword(): String? {
                    // Only asked for while opening when the file names (headers) are encrypted.
                    headerEncrypted = true
                    return password
                }
            }
            val inArchive = SevenZip.openInArchive(null, inStream, openCallback)
            opened = true
            closeables.add(inArchive)

            // Items with encrypted data need the password; a wrong one would corrupt the updated archive.
            val hasEncrypted = SevenZUpdateSupport.hasEncryptedItems(inArchive)
            if (hasEncrypted) {
                if (password == null) throw MissingPasswordException()
                val verifiedByHeader = headerEncrypted && !SevenZUpdateSupport.hasNonZeroEncryptedItem(inArchive)
                if (!verifiedByHeader && !SevenZUpdateSupport.verifyPassword(inArchive, password)) {
                    throw WrongPasswordException()
                }
            }
            val updatePassword = SevenZUpdateSupport.effectivePassword(
                password, hasEncrypted, headerEncrypted
            )
            val outArchive = inArchive.connectedOutArchive7z
            // Keep the file names encrypted in the updated archive.
            if (headerEncrypted && updatePassword != null) outArchive.setHeaderEncryption(true)

            val itemsToRemoveIndices = mutableListOf<Int>()
            if (itemsToRemovePaths != null) {
                val normalizedItemsToRemovePaths = itemsToRemovePaths.map { it.replace("\\", "/") }
                for (i in 0 until inArchive.numberOfItems) {
                    val itemPath = (inArchive.getProperty(i, PropID.PATH) as? String).orEmpty().replace("\\", "/")
                    for (pathToRemove in normalizedItemsToRemovePaths) {
                        if (itemPath == pathToRemove || itemPath.startsWith("$pathToRemove/")) {
                            itemsToRemoveIndices.add(i)
                            break
                        }
                    }
                }
            }
            var filesToAdd = if (itemsToAdd != null) {
                SevenZUpdateSupport.collectFilesToAdd(itemsToAdd)
            } else {
                emptyList()
            }
            if (itemsToAdd != null) {
                val existingItems = (0 until inArchive.numberOfItems).map { i ->
                    SevenZExistingItem(
                        i,
                        (inArchive.getProperty(i, PropID.PATH) as? String).orEmpty(),
                        inArchive.getProperty(i, PropID.IS_FOLDER) as? Boolean ?: false,
                        (inArchive.getProperty(i, PropID.LAST_MODIFICATION_TIME) as? java.util.Date)?.time
                    )
                }
                val plan = SevenZUpdatePlanner.plan(
                    updateMode,
                    existingItems,
                    filesToAdd.map { SevenZSourceEntry(it.second, it.first.lastModified(), it.first.isDirectory) },
                    roots = itemsToAdd.filter { File(it.first).isDirectory }.mapNotNull { it.second },
                    sourcePaths = getSourcePaths(itemsToAdd)
                )
                for (index in plan.removeIndices) {
                    if (index !in itemsToRemoveIndices) itemsToRemoveIndices.add(index)
                }
                filesToAdd = plan.addSourceIndices.map { filesToAdd[it] }
            }
            itemsToRemoveIndices.sort()

            val numToAdd = filesToAdd.size
            if (itemsToRemoveIndices.isEmpty() && numToAdd == 0) {
                inArchive.close()
                closeables.remove(inArchive)
                inStream.close()
                closeables.remove(inStream)
                success = true
            } else {
                val stagingDir = File(archivePath).parentFile ?: cacheDir
                tmpFile = File.createTempFile(".7z-update-", ".tmp", stagingDir)
                val outStream = RandomAccessFileOutStream(RandomAccessFile(tmpFile, "rw"))
                closeables.add(outStream)

                val newCount = inArchive.numberOfItems - itemsToRemoveIndices.size + numToAdd

                outArchive.updateItems(outStream, newCount, object : IOutCreateCallback<IOutItem7z>, ICryptoGetTextPassword {
                override fun cryptoGetTextPassword(): String? = updatePassword
                override fun setOperationResult(p0: Boolean) {
                    // Defer stream cleanup until updateItems returns to avoid closing active
                    // streams when callbacks complete out of order.
                }
                override fun setTotal(size: Long) {
                    totalSize = size
                }

                override fun setCompleted(completed: Long) {
                    if (updateJob?.isActive == false) {
                        throw ExtractionCancelledException()
                    }
                    val progress = if (totalSize == 0L) 0 else (completed * 100 / totalSize).toInt()
                    if (progress > lastProgress) {
                        lastProgress = progress
                        updateNotification(progress)
                        sendProgressBroadcast(progress)
                    }
                }

                override fun getItemInformation(
                    index: Int,
                    outItemFactory: OutItemFactory<IOutItem7z>
                ): IOutItem7z {
                    if (index >= inArchive.numberOfItems - itemsToRemoveIndices.size) {
                        // This is a new item
                        val addItemIndex = index - (inArchive.numberOfItems - itemsToRemoveIndices.size)
                        val (file, pathInArchive) = filesToAdd[addItemIndex]
                        val outItem = outItemFactory.createOutItem()
                        outItem.propertyPath = pathInArchive
                        outItem.propertyLastModificationTime = java.util.Date(file.lastModified())
                        if (file.isDirectory) {
                            outItem.propertyIsDir = true
                            outItem.dataSize = 0L
                        } else {
                            outItem.dataSize = file.length()
                        }
                        return outItem
                    }

                    var oldIndex = index
                    var removedCount = 0
                    for (removedIndex in itemsToRemoveIndices) {
                        if (oldIndex + removedCount >= removedIndex) {
                            removedCount++
                        }
                    }
                    oldIndex += removedCount

                    return outItemFactory.createOutItem(oldIndex)
                }

                override fun getStream(index: Int): ISequentialInStream? {
                    if (index >= inArchive.numberOfItems - itemsToRemoveIndices.size) {
                        val addItemIndex = index - (inArchive.numberOfItems - itemsToRemoveIndices.size)
                        val (file, _) = filesToAdd[addItemIndex]
                        if (file.isDirectory || com.wirelessalien.zipxtract.helper.FileUtils.isSymbolicLink(file)) return null
                        if (file.isFile) {
                            return try {
                                val stream = LazyRandomAccessFileInStream(file)
                                openStreams.put(index, stream)?.close()
                                stream
                            } catch (ex: FileNotFoundException) {
                                throw SevenZipException("File not found", ex)
                            }
                        }
                    }
                    return null
                }
            })

                inArchive.close()
                closeables.remove(inArchive)
                inStream.close()
                closeables.remove(inStream)
                outStream.close()
                closeables.remove(outStream)

                if (updateJob?.isActive == false) throw ExtractionCancelledException()

                SevenZUpdateSupport.replaceSafely(tmpFile, File(archivePath))

                success = true
            }
        } catch (e: CancellationException) {
            cancelled = true
            EventBus.emit(AppEvent.ArchiveCancelled(null))
            throw e
        } catch (e: Exception) {
            if (ExtractionSupport.isCancelled(e) || updateJob?.isActive == false) {
                cancelled = true
                EventBus.emit(AppEvent.ArchiveCancelled(null))
            } else {
                e.printStackTrace()
                errorMessage = resolveErrorMessage(e, File(archivePath), opened, headerEncrypted, password)
            }
        } finally {
            for ((_, stream) in openStreams) {
                try {
                    stream.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            openStreams.clear()
            for (i in closeables.indices.reversed()) {
                try {
                    closeables[i].close()
                } catch (e: Exception) {
                    success = false
                }
            }
            tmpFile?.delete()
            if (cancelled) {
                stopForegroundService()
            }
        }

        if (cancelled) {
            return
        }

        if (success) {
            showCompletionNotification(File(archivePath))
            EventBus.emit(AppEvent.ArchiveComplete(null))
        } else {
            val message = errorMessage ?: getString(R.string.error_updating_archive)
            showErrorNotification(message)
            EventBus.emit(AppEvent.ArchiveError(message))
        }
        stopForegroundService()
    }

    private fun resolveErrorMessage(
        e: Exception,
        archiveFile: File,
        opened: Boolean,
        headerEncrypted: Boolean,
        password: String?
    ): String = when {
        e is MissingPasswordException -> getString(R.string.password_cannot_be_empty)
        e is WrongPasswordException -> getString(R.string.wrong_password)
        e is ArchiveBackupPreservedException ->
            "${getString(R.string.error_updating_archive)} (${e.backupFile.absolutePath})"
        ExtractionSupport.failureOf(e) == ExtractFailure.WRONG_PASSWORD -> getString(R.string.wrong_password)
        ExtractionSupport.failureOf(e) == ExtractFailure.DAMAGED -> getString(R.string.archive_damaged)
        !opened && e is SevenZipException && ExtractionSupport.hasSevenZipSignature(archiveFile) -> {
            if (headerEncrypted && password == null) {
                getString(R.string.password_cannot_be_empty)
            } else {
                getString(R.string.archive_open_failed_encrypted)
            }
        }
        else -> e.message ?: getString(R.string.error_updating_archive)
    }

    private fun getSourcePaths(itemsToAdd: List<Pair<String, String?>>): Set<String> {
        val paths = HashSet<String>()
        for ((path, name) in itemsToAdd) {
            if (name == null) continue
            val baseName = name.replace("\\", "/").trim('/')
            if (baseName.isEmpty()) continue
            val file = File(path)
            if (!file.exists() || com.wirelessalien.zipxtract.helper.FileUtils.isSymbolicLink(file)) continue
            paths.add(baseName)
            if (file.isDirectory) {
                val rootPathLen = file.absolutePath.length
                val stack = ArrayDeque<File>()
                stack.addLast(file)
                while (stack.isNotEmpty()) {
                    val entry = stack.removeLast()
                    if (com.wirelessalien.zipxtract.helper.FileUtils.isSymbolicLink(entry)) continue
                    val relativePath = entry.absolutePath.substring(rootPathLen)
                        .removePrefix(File.separator)
                        .replace("\\", "/")
                    if (relativePath.isNotEmpty()) paths.add("$baseName/$relativePath")
                    if (entry.isDirectory) {
                        val children = entry.listFiles() ?: continue
                        for (i in children.indices.reversed()) {
                            stack.addLast(children[i])
                        }
                    }
                }
            }
        }
        return paths
    }

    override fun onDestroy() {
        super.onDestroy()
        if (updateJob?.isActive == true) {
            EventBus.emit(AppEvent.ArchiveCancelled(null))
        }
        updateJob?.cancel()
        serviceScope.cancel()
        try {
            unregisterReceiver(cancelReceiver)
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                BroadcastConstants.ARCHIVE_NOTIFICATION_CHANNEL_ID,
                getString(R.string.update_archive_service),
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotificationBuilder(): NotificationCompat.Builder {
        val cancelIntent = Intent(BroadcastConstants.ACTION_CANCEL_OPERATION)
            .setPackage(packageName)
            .putExtra(BroadcastConstants.EXTRA_TARGET_NOTIFICATION_ID, NOTIFICATION_ID)
        val cancelPendingIntent = PendingIntent.getBroadcast(
            this,
            NOTIFICATION_ID,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, BroadcastConstants.ARCHIVE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.updating_archive))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setProgress(100, 0, true)
            .setOngoing(true)
            .addAction(R.drawable.ic_close, getString(R.string.cancel), cancelPendingIntent)
    }

    private var lastNotifyTime = 0L

    private fun updateNotification(progress: Int) {
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastNotifyTime >= 500 || progress == 100 || progress == 0) {
            lastNotifyTime = currentTime
            notificationBuilder.setProgress(100, progress, false)
                .setContentText("$progress%")
            notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
        }
    }

    private fun sendProgressBroadcast(progress: Int) {
        EventBus.emit(AppEvent.ArchiveProgress(progress))
    }

    private fun stopForegroundService() {
        synchronized(this) {
            if (!isForeground) return
            isForeground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            notificationManager.cancel(NOTIFICATION_ID)
        }
    }

    private fun showCompletionNotification(file: File) {
        val notification = NotificationCompat.Builder(this, BroadcastConstants.ARCHIVE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.archive_updated))
            .setContentText(file.name)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${file.name} - ${file.parent}"))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID + 1, notification)
    }

    private fun showErrorNotification(error: String) {
        val notification = NotificationCompat.Builder(this, BroadcastConstants.ARCHIVE_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.error))
            .setContentText(error)
            .setStyle(NotificationCompat.BigTextStyle().bigText(error))
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID + 2, notification)
    }
}