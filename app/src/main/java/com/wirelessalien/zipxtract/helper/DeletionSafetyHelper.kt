package com.wirelessalien.zipxtract.helper

import android.content.Context
import android.os.Build
import android.os.Environment
import android.view.LayoutInflater
import android.widget.Toast
import androidx.core.view.WindowCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.databinding.BottomSheetConfirmDeleteBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque
import java.util.Locale

object DeletionSafetyHelper {

    fun createProtectedPathChecker(context: Context?): (File) -> Boolean {
        val exactRoots = LinkedHashSet<String>()
        val subtrees = LinkedHashSet<String>()

        fun addCanonical(target: MutableSet<String>, pathFile: File?) {
            if (pathFile == null) return
            try {
                target.add(pathFile.canonicalPath)
            } catch (_: Exception) {
                target.add(pathFile.absolutePath)
            }
        }

        exactRoots.add("/")
        exactRoots.add("/storage")
        exactRoots.add("/storage/emulated")
        exactRoots.add("/storage/emulated/0")
        exactRoots.add("/sdcard")
        exactRoots.add("/mnt")
        exactRoots.add("/system")
        exactRoots.add("/data")
        exactRoots.add("/storage/emulated/0/Android")
        exactRoots.add("/storage/emulated/0/Android/data")
        exactRoots.add("/storage/emulated/0/Android/obb")
        exactRoots.add("/storage/emulated/0/Android/media")

        try {
            val extDir = Environment.getExternalStorageDirectory()
            if (extDir != null) {
                addCanonical(exactRoots, extDir)
                addCanonical(exactRoots, File(extDir, "Android"))
                addCanonical(exactRoots, File(extDir, "Android/data"))
                addCanonical(exactRoots, File(extDir, "Android/obb"))
                addCanonical(exactRoots, File(extDir, "Android/media"))
            }
        } catch (_: Throwable) {
        }

        if (context != null) {
            try {
                val sdCardPath = StorageHelper.getSdCardPath(context)
                if (!sdCardPath.isNullOrBlank()) {
                    val sdFile = File(sdCardPath)
                    addCanonical(exactRoots, sdFile)
                    addCanonical(exactRoots, File(sdFile, "Android"))
                    addCanonical(exactRoots, File(sdFile, "Android/data"))
                    addCanonical(exactRoots, File(sdFile, "Android/obb"))
                    addCanonical(exactRoots, File(sdFile, "Android/media"))
                }
            } catch (_: Throwable) {
            }

            try {
                val dataDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    context.dataDir
                } else {
                    context.filesDir.parentFile ?: context.filesDir
                }
                addCanonical(subtrees, dataDir)
            } catch (_: Throwable) {
            }
        }

        return { file -> isProtectedPath(file, exactRoots, subtrees) }
    }

    fun isProtectedPath(context: Context?, file: File): Boolean {
        return createProtectedPathChecker(context)(file)
    }

    fun isProtectedPath(
        file: File,
        protectedExactRoots: Set<String>,
        protectedSubtrees: Set<String>
    ): Boolean {
        // Symlinks are unlinked directly without descending, so check their own lexical path rather than their target.
        if (FileUtils.isSymbolicLink(file)) {
            val normalizedAbs = file.absoluteFile.normalize().path
            if (matchesProtectedPath(normalizedAbs, protectedExactRoots, protectedSubtrees)) {
                return true
            }
            val parent = file.parentFile
            if (parent != null) {
                val parentCanonical = try {
                    parent.canonicalPath
                } catch (_: Exception) {
                    return true // fail closed
                }
                val lexicalPath = if (parentCanonical == File.separator) {
                    File.separator + file.name
                } else {
                    parentCanonical + File.separator + file.name
                }
                if (matchesProtectedPath(lexicalPath, protectedExactRoots, protectedSubtrees)) {
                    return true
                }
            }
            return false
        }
        val canonical = try {
            file.canonicalPath
        } catch (_: Exception) {
            return true // fail closed
        }
        return matchesProtectedPath(canonical, protectedExactRoots, protectedSubtrees)
    }

    private fun matchesProtectedPath(
        path: String,
        protectedExactRoots: Set<String>,
        protectedSubtrees: Set<String>
    ): Boolean {
        val normalizedPath = if (path.length > 1) path.trimEnd(File.separatorChar) else path
        if (protectedExactRoots.contains(normalizedPath)) {
            return true
        }
        val pathPrefix = if (normalizedPath == File.separator) File.separator else normalizedPath + File.separator
        for (subtree in protectedSubtrees) {
            val normalizedSubtree = if (subtree.length > 1) subtree.trimEnd(File.separatorChar) else subtree
            val subtreePrefix = if (normalizedSubtree == File.separator) File.separator else normalizedSubtree + File.separator
            if (normalizedPath == normalizedSubtree ||
                normalizedPath.startsWith(subtreePrefix) ||
                normalizedSubtree.startsWith(pathPrefix)
            ) {
                return true
            }
        }
        return false
    }

    fun calculateTotalSize(files: List<File>, isCancelled: () -> Boolean = { false }): Long {
        var total = 0L
        val stack = ArrayDeque<File>()
        for (file in files) {
            stack.addLast(file)
        }
        while (stack.isNotEmpty()) {
            if (isCancelled()) return total
            val current = stack.removeLast()
            if (FileUtils.isSymbolicLink(current)) {
                continue
            }
            if (current.isFile) {
                total += current.length()
            } else if (current.isDirectory) {
                current.listFiles()?.forEach { child ->
                    stack.addLast(child)
                }
            }
        }
        return total
    }

    fun showDeleteConfirmationSheet(
        context: Context,
        files: List<File>,
        onConfirmed: () -> Unit
    ) {
        val isProtected = createProtectedPathChecker(context)
        if (files.any { isProtected(it) }) {
            Toast.makeText(
                context,
                context.getString(R.string.delete_protected_path_error),
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val binding = BottomSheetConfirmDeleteBinding.inflate(LayoutInflater.from(context))
        val dialog = BottomSheetDialog(context)
        dialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        dialog.setContentView(binding.root)

        val count = files.size
        val initialBytes = files.sumOf { if (!FileUtils.isSymbolicLink(it) && it.isFile) it.length() else 0L }
        val countLabel = if (count == 1) context.getString(R.string.item) else context.getString(R.string.items)

        fun updateSummary(bytes: Long) {
            val sizeString = bytesToString(bytes)
            binding.textDeleteSummary.text = if (count == 1 && files.isNotEmpty()) {
                "${files[0].name} \u2022 $sizeString"
            } else {
                context.getString(R.string.selection_status_format, count, countLabel, sizeString)
            }
        }

        binding.textDeleteTitle.text = context.getString(R.string.delete_confirmation_title, count, countLabel)
        updateSummary(initialBytes)

        val hasDirectories = files.any { !FileUtils.isSymbolicLink(it) && it.isDirectory }
        var sizeJob: Job? = null
        if (hasDirectories) {
            sizeJob = CoroutineScope(Dispatchers.IO).launch {
                val recursiveBytes = calculateTotalSize(files) { !isActive }
                withContext(Dispatchers.Main) {
                    if (isActive && dialog.isShowing) {
                        updateSummary(recursiveBytes)
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            sizeJob?.cancel()
        }

        binding.btnCancelDelete.setOnClickListener {
            dialog.dismiss()
        }

        binding.btnConfirmDelete.setOnClickListener {
            dialog.dismiss()
            onConfirmed()
        }

        dialog.show()
    }

    fun showArchiveDeleteConfirmationSheet(
        context: Context,
        count: Int,
        totalBytes: Long,
        onConfirmed: () -> Unit
    ) {
        val binding = BottomSheetConfirmDeleteBinding.inflate(LayoutInflater.from(context))
        val dialog = BottomSheetDialog(context)
        dialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        dialog.setContentView(binding.root)

        val sizeString = bytesToString(totalBytes)
        val countLabel = if (count == 1) context.getString(R.string.item) else context.getString(R.string.items)

        binding.textDeleteTitle.text = context.getString(R.string.delete_confirmation_title, count, countLabel)
        binding.textDeleteSummary.text = context.getString(R.string.selection_status_format, count, countLabel, sizeString)

        binding.btnCancelDelete.setOnClickListener {
            dialog.dismiss()
        }

        binding.btnConfirmDelete.setOnClickListener {
            dialog.dismiss()
            onConfirmed()
        }

        dialog.show()
    }

    private fun bytesToString(bytes: Long): String {
        val kilobyte = 1000
        val megabyte = kilobyte * 1000
        val gigabyte = megabyte * 1000

        return when {
            bytes < kilobyte -> "$bytes B"
            bytes < megabyte -> String.format(Locale.US, "%.2f KB", bytes.toFloat() / kilobyte)
            bytes < gigabyte -> String.format(Locale.US, "%.2f MB", bytes.toFloat() / megabyte)
            else -> String.format(Locale.US, "%.2f GB", bytes.toFloat() / gigabyte)
        }
    }
}
