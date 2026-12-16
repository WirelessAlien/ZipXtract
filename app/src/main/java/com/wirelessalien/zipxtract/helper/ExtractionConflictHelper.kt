/*
 *  Copyright (C) 2026  WirelessAlien <https://github.com/WirelessAlien>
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

package com.wirelessalien.zipxtract.helper

import android.app.Activity
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import androidx.core.app.NotificationCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.activity.MainActivity
import com.wirelessalien.zipxtract.constant.BroadcastConstants
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.databinding.DialogFileConflictBinding
import com.wirelessalien.zipxtract.service.ExtractionCancelledException
import com.wirelessalien.zipxtract.service.TrackedExtractionSession
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ExtractionConflictAction {
    SKIP,
    REPLACE,
    KEEP_BOTH,
    CANCEL
}

data class ExtractionConflictDecision(
    val action: ExtractionConflictAction,
    val applyToAll: Boolean = false
)

class ExtractionConflictRequest(
    val taskId: Long,
    val entryName: String,
    val targetPath: String,
    val isDirectory: Boolean,
    val isProtectedSource: Boolean,
    val deferred: CompletableDeferred<ExtractionConflictDecision> = CompletableDeferred()
) {
    private val presented = AtomicBoolean(false)

    fun tryMarkPresented(): Boolean = presented.compareAndSet(false, true)

    fun markDismissed() {
        presented.set(false)
    }
}

object ExtractionConflictBridge {
    const val ACTION_RESOLVE_EXTRACTION_CONFLICT =
        "com.wirelessalien.zipxtract.ACTION_RESOLVE_EXTRACTION_CONFLICT"
    private const val CONFLICT_NOTIFICATION_OFFSET = 1000

    private val pendingRequests = ConcurrentHashMap<Long, ExtractionConflictRequest>()
    private val fallbackTaskIdCounter = AtomicLong(-1L)

    fun resolveConflictTaskId(taskId: Long?): Long =
        if (taskId != null && taskId != 0L) taskId else fallbackTaskIdCounter.getAndDecrement()

    fun getPendingRequest(taskId: Long): ExtractionConflictRequest? = pendingRequests[taskId]

    fun cancelPendingForTask(taskId: Long) {
        pendingRequests.remove(taskId)?.deferred?.complete(
            ExtractionConflictDecision(ExtractionConflictAction.CANCEL)
        )
    }

    suspend fun awaitResolution(
        context: Context?,
        taskId: Long,
        entryName: String,
        targetFile: File,
        isDirectory: Boolean,
        isProtectedSource: Boolean
    ): ExtractionConflictDecision {
        val request = ExtractionConflictRequest(
            taskId = taskId,
            entryName = entryName,
            targetPath = targetFile.absolutePath,
            isDirectory = isDirectory,
            isProtectedSource = isProtectedSource
        )
        pendingRequests[taskId] = request

        EventBus.emit(
            AppEvent.ExtractionConflict(
                taskId = taskId,
                entryName = entryName,
                targetPath = targetFile.absolutePath,
                isDirectory = isDirectory,
                isProtectedSource = isProtectedSource
            )
        )

        context?.let { showConflictNotification(it, taskId, entryName) }

        return try {
            request.deferred.await()
        } finally {
            pendingRequests.remove(taskId)
            context?.let { cancelConflictNotification(it, taskId) }
        }
    }

    private fun showConflictNotification(context: Context, taskId: Long, entryName: String) {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_RESOLVE_EXTRACTION_CONFLICT
            putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            MainActivity.attachInternalNonce(context, this)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            conflictNotificationId(taskId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(
            context,
            BroadcastConstants.EXTRACTION_NOTIFICATION_CHANNEL_ID
        )
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(context.getString(R.string.conflict_notification_title))
            .setContentText(context.getString(R.string.conflict_notification_message, entryName))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        notificationManager.notify(
            conflictNotificationId(taskId),
            notification
        )
    }

    private fun cancelConflictNotification(context: Context, taskId: Long) {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        notificationManager.cancel(conflictNotificationId(taskId))
    }

    private fun conflictNotificationId(taskId: Long): Int =
        (taskId and 0x3FFFFFFFL).toInt() + CONFLICT_NOTIFICATION_OFFSET

    fun showPendingConflictDialogs(context: Context) {
        for (request in pendingRequests.values) {
            if (!request.deferred.isCompleted) {
                showConflictDialog(context, request)
                break
            }
        }
    }

    fun showConflictDialog(context: Context, request: ExtractionConflictRequest) {
        if (request.deferred.isCompleted) return
        if (context is Activity && (context.isFinishing || context.isDestroyed)) return
        if (!request.tryMarkPresented()) return
        val binding = DialogFileConflictBinding.inflate(LayoutInflater.from(context))
        val targetName = File(request.targetPath).name.ifEmpty { request.entryName }

        binding.textConflictTitle.setText(
            if (request.isDirectory) R.string.folder_conflict_dialog_title
            else R.string.conflict_dialog_title
        )
        binding.textConflictMessage.text = if (request.isProtectedSource) {
            context.getString(R.string.conflict_protected_source_message, targetName)
        } else if (request.isDirectory) {
            context.getString(R.string.folder_conflict_dialog_message, targetName)
        } else {
            context.getString(R.string.conflict_dialog_message, targetName)
        }

        if (request.isProtectedSource) {
            binding.btnReplace.isEnabled = false
            binding.btnReplace.visibility = View.GONE
        }

        val dialog = MaterialAlertDialogBuilder(context, R.style.MaterialDialog)
            .setView(binding.root)
            .setCancelable(true)
            .create()

        var resolved = false
        val lifecycleOwner = context as? LifecycleOwner
        val lifecycleObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                resolved = true
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
                request.markDismissed()
                owner.lifecycle.removeObserver(this)
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(lifecycleObserver)

        fun finishWith(action: ExtractionConflictAction) {
            if (resolved) return
            resolved = true
            val applyToAll = binding.checkboxDoForAll.isChecked
            dialog.dismiss()
            request.deferred.complete(ExtractionConflictDecision(action, applyToAll))
        }

        binding.btnSkip.setOnClickListener { finishWith(ExtractionConflictAction.SKIP) }
        binding.btnReplace.setOnClickListener {
            if (!request.isProtectedSource) {
                finishWith(ExtractionConflictAction.REPLACE)
            }
        }
        binding.btnKeepBoth.setOnClickListener { finishWith(ExtractionConflictAction.KEEP_BOTH) }

        dialog.setOnCancelListener {
            if (!resolved) {
                resolved = true
                request.deferred.complete(ExtractionConflictDecision(ExtractionConflictAction.CANCEL))
            }
        }
        dialog.setOnDismissListener {
            lifecycleOwner?.lifecycle?.removeObserver(lifecycleObserver)
            request.markDismissed()
        }

        dialog.show()
    }
}

/**
 * Per-job conflict state supporting fast-path non-conflicting writes, lazy user prompting,
 * folder remapping for Keep Both / Skip on directory conflicts, Apply-to-all decisions,
 * protected source-part guards, and recheck-before-writing.
 */
class ExtractionConflictState(
    private val createSubfolder: Boolean,
    private val protectedSourcePaths: Set<String> = emptySet(),
    private val conflictPrompt: suspend (
        entryName: String,
        targetFile: File,
        isDirectory: Boolean,
        isProtectedSource: Boolean
    ) -> ExtractionConflictDecision
) {
    private var applyToAllAction: ExtractionConflictAction? = null
    private val folderActionCache = HashMap<String, ExtractionConflictAction>()
    private val folderRemap = HashMap<String, String>()

    /**
     * Resolves the final target [File] for an archive entry with relative path [relativePath],
     * or returns `null` if the entry should be skipped.
     * Throws [ExtractionCancelledException] if the user cancels the conflict dialog.
     */
    suspend fun resolveTarget(
        destinationDir: File,
        destinationCanonical: String,
        relativePath: String,
        isDirectory: Boolean,
        session: TrackedExtractionSession
    ): File? {
        val normalizedRel = relativePath.replace('\\', '/').trim('/')
        if (normalizedRel.isEmpty()) return null

        if (!createSubfolder) {
            val mappedRel = applyFolderMappings(normalizedRel) ?: return null
            val target = resolveSafeChild(destinationDir, destinationCanonical, mappedRel, isDirectory)
                ?: return null

            if (isDirectory) {
                return resolveDirectoryConflict(destinationDir, destinationCanonical, mappedRel, target, session)
            }

            // Ensure ancestor directories exist and aren't blocked by an existing regular file
            val blockingAncestor = findBlockingFileAncestor(target.parentFile, destinationDir)
            if (blockingAncestor != null) {
                val ancestorRel = relativeTo(destinationCanonical, blockingAncestor) ?: blockingAncestor.name
                resolveFileVsFolderParent(destinationDir, destinationCanonical, ancestorRel, blockingAncestor, session)
                    ?: return null
                val remappedAfterAncestor = applyFolderMappings(normalizedRel) ?: return null
                val finalTarget = resolveSafeChild(destinationDir, destinationCanonical, remappedAfterAncestor, isDirectory = false)
                    ?: return null
                return resolveFileConflict(normalizedRel, finalTarget, session)
            }

            return resolveFileConflict(normalizedRel, target, session)
        }

        // Subfolder mode: destinationDir is newly created for this job
        val target = resolveSafeChild(destinationDir, destinationCanonical, normalizedRel, isDirectory)
            ?: return null
        if (isDirectory) {
            if (!session.ensureParentDirs(target)) return null
            if (!target.exists() && target.mkdirs()) {
                session.recordCreatedDir(target)
            }
            return target
        }
        if (!session.ensureParentDirs(target.parentFile)) return null
        return target
    }

    private suspend fun resolveDirectoryConflict(
        destinationDir: File,
        destinationCanonical: String,
        mappedRel: String,
        target: File,
        session: TrackedExtractionSession
    ): File? {
        if (!target.exists()) {
            if (!session.ensureParentDirs(target)) return null
            if (!target.exists() && target.mkdirs()) {
                session.recordCreatedDir(target)
            }
            return target
        }

        val cached = folderActionCache[mappedRel]
        if (cached == ExtractionConflictAction.SKIP) return null
        if (cached == ExtractionConflictAction.REPLACE) return target

        val isProtected = MultipartArchiveHelper.isProtectedSourceFile(target, protectedSourcePaths)
        val decision = decideAction(mappedRel, target, isDirectory = true, isProtectedSource = isProtected)

        return when (decision) {
            ExtractionConflictAction.CANCEL -> throw ExtractionCancelledException()
            ExtractionConflictAction.SKIP -> {
                folderActionCache[mappedRel] = ExtractionConflictAction.SKIP
                null
            }
            ExtractionConflictAction.REPLACE -> {
                if (!target.isDirectory) {
                    if (isProtected) {
                        folderActionCache[mappedRel] = ExtractionConflictAction.SKIP
                        return null
                    }
                    // Recheck before replacing file with directory
                    if (target.exists() && !target.delete()) return null
                    if (!target.mkdirs() && !target.isDirectory) return null
                    session.recordCreatedDir(target)
                }
                folderActionCache[mappedRel] = ExtractionConflictAction.REPLACE
                target
            }
            ExtractionConflictAction.KEEP_BOTH -> {
                val parent = target.parentFile ?: destinationDir
                val uniqueDir = FileUtils.getUniqueDestinationFile(parent, target.name, isDirectory = true)
                if (!session.ensureParentDirs(uniqueDir)) return null
                if (!uniqueDir.exists() && uniqueDir.mkdirs()) {
                    session.recordCreatedDir(uniqueDir)
                }
                val newRel = relativeTo(destinationCanonical, uniqueDir)
                if (newRel != null) {
                    folderRemap[mappedRel] = newRel
                }
                uniqueDir
            }
        }
    }

    private suspend fun resolveFileVsFolderParent(
        destinationDir: File,
        destinationCanonical: String,
        parentRel: String,
        existingFile: File,
        session: TrackedExtractionSession
    ): File? {
        val isProtected = MultipartArchiveHelper.isProtectedSourceFile(existingFile, protectedSourcePaths)
        val decision = decideAction(parentRel, existingFile, isDirectory = true, isProtectedSource = isProtected)
        return when (decision) {
            ExtractionConflictAction.CANCEL -> throw ExtractionCancelledException()
            ExtractionConflictAction.SKIP -> {
                folderActionCache[parentRel] = ExtractionConflictAction.SKIP
                null
            }
            ExtractionConflictAction.REPLACE -> {
                if (isProtected) return null
                if (existingFile.exists() && !existingFile.delete()) return null
                if (!existingFile.mkdirs() && !existingFile.isDirectory) return null
                session.recordCreatedDir(existingFile)
                folderActionCache[parentRel] = ExtractionConflictAction.REPLACE
                existingFile
            }
            ExtractionConflictAction.KEEP_BOTH -> {
                val parent = existingFile.parentFile ?: destinationDir
                val uniqueDir = FileUtils.getUniqueDestinationFile(parent, existingFile.name, isDirectory = true)
                if (!uniqueDir.exists() && uniqueDir.mkdirs()) {
                    session.recordCreatedDir(uniqueDir)
                }
                val newRel = relativeTo(destinationCanonical, uniqueDir)
                if (newRel != null) {
                    folderRemap[parentRel] = newRel
                }
                uniqueDir
            }
        }
    }

    private suspend fun resolveFileConflict(
        entryName: String,
        initialTarget: File,
        session: TrackedExtractionSession
    ): File? {
        // Fast path: no conflict on disk
        if (!initialTarget.exists()) {
            if (!session.ensureParentDirs(initialTarget.parentFile)) return null
            // Recheck right before returning
            if (!initialTarget.exists()) return initialTarget
        }

        val isProtected = MultipartArchiveHelper.isProtectedSourceFile(initialTarget, protectedSourcePaths)
        val decision = decideAction(
            entryName,
            initialTarget,
            isDirectory = initialTarget.isDirectory,
            isProtectedSource = isProtected
        )

        return when (decision) {
            ExtractionConflictAction.CANCEL -> throw ExtractionCancelledException()
            ExtractionConflictAction.SKIP -> null
            ExtractionConflictAction.REPLACE -> {
                // Recheck before writing: never overwrite a protected source part
                if (MultipartArchiveHelper.isProtectedSourceFile(initialTarget, protectedSourcePaths)) {
                    return null
                }
                if (initialTarget.exists()) {
                    // File.delete() removes files or empty directories without recursively wiping user data
                    if (!initialTarget.delete()) return null
                }
                if (!session.ensureParentDirs(initialTarget.parentFile)) return null
                initialTarget
            }
            ExtractionConflictAction.KEEP_BOTH -> {
                val parent = initialTarget.parentFile ?: return null
                if (!session.ensureParentDirs(parent)) return null
                FileUtils.getUniqueDestinationFile(parent, initialTarget.name, isDirectory = false)
            }
        }
    }

    private suspend fun decideAction(
        entryName: String,
        targetFile: File,
        isDirectory: Boolean,
        isProtectedSource: Boolean
    ): ExtractionConflictAction {
        val cachedAll = applyToAllAction
        if (cachedAll != null) {
            return if (isProtectedSource && cachedAll == ExtractionConflictAction.REPLACE) {
                ExtractionConflictAction.SKIP
            } else {
                cachedAll
            }
        }

        val decision = conflictPrompt(entryName, targetFile, isDirectory, isProtectedSource)
        if (decision.applyToAll && decision.action != ExtractionConflictAction.CANCEL) {
            applyToAllAction = decision.action
        }
        return if (isProtectedSource && decision.action == ExtractionConflictAction.REPLACE) {
            ExtractionConflictAction.SKIP
        } else {
            decision.action
        }
    }

    private fun findBlockingFileAncestor(
        startDir: File?,
        destinationDir: File
    ): File? {
        val destAbs = destinationDir.absolutePath
        var cursor = startDir
        while (cursor != null) {
            val abs = cursor.absolutePath
            if (abs == destAbs || !abs.startsWith(destAbs + File.separator)) {
                return null
            }
            if (cursor.exists() && !cursor.isDirectory) {
                return cursor
            }
            cursor = cursor.parentFile
        }
        return null
    }

    private fun applyFolderMappings(normalizedRel: String): String? {
        var current = normalizedRel
        val seen = HashSet<String>()
        while (seen.add(current)) {
            val segments = current.split('/')
            var prefix = ""
            var remappedPath: String? = null
            for (i in segments.indices) {
                prefix = if (prefix.isEmpty()) segments[i] else "$prefix/${segments[i]}"
                if (i < segments.size - 1 && folderActionCache[prefix] == ExtractionConflictAction.SKIP) {
                    return null
                }
                val remapped = folderRemap[prefix]
                if (remapped != null) {
                    remappedPath = if (i == segments.size - 1) {
                        remapped
                    } else {
                        val rest = segments.subList(i + 1, segments.size).joinToString("/")
                        "$remapped/$rest"
                    }
                    break
                }
            }
            if (remappedPath == null) {
                return current
            }
            current = remappedPath
        }
        return current
    }

    private fun resolveSafeChild(
        destinationDir: File,
        destinationCanonical: String,
        relativePath: String,
        isDirectory: Boolean
    ): File? {
        val candidate = File(destinationDir, relativePath)
        val candidateCanonical = try {
            candidate.canonicalPath
        } catch (_: Exception) {
            return null
        }
        val safePrefix = if (destinationCanonical.endsWith(File.separator)) {
            destinationCanonical
        } else {
            destinationCanonical + File.separator
        }
        val isAtRoot = candidateCanonical == destinationCanonical
        if ((!isAtRoot && !candidateCanonical.startsWith(safePrefix)) || (isAtRoot && !isDirectory)) {
            throw SecurityException("Zip Slip vulnerability detected: $relativePath")
        }
        return candidate
    }

    private fun relativeTo(baseCanonical: String, file: File): String? {
        val fileCanonical = try {
            file.canonicalPath
        } catch (_: Exception) {
            return null
        }
        return if (fileCanonical.startsWith(baseCanonical + File.separator)) {
            fileCanonical.substring(baseCanonical.length + 1).replace(File.separatorChar, '/')
        } else {
            null
        }
    }
}
