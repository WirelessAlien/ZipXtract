package com.wirelessalien.zipxtract.helper

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.databinding.DialogFileConflictBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

object ConflictResolutionHelper {

    enum class ConflictAction {
        SKIP,
        REPLACE,
        KEEP_BOTH
    }

    /**
     * Resolves file conflicts for a list of source files to be copied or moved into destinationDir.
     * Returns a list of Pair<sourceFilePath, customDestinationName?> for files that should be processed.
     * For REPLACE, customDestinationName is null (original name).
     * For KEEP_BOTH, customDestinationName is a unique renamed file name.
     * For SKIP, the item is omitted.
     */
    internal fun partitionConflicts(
        files: List<File>,
        destinationDir: File
    ): Pair<MutableList<Pair<String, String?>>, MutableList<File>> {
        val nonConflicting = mutableListOf<Pair<String, String?>>()
        val conflicting = mutableListOf<File>()
        val seenTargetNames = mutableSetOf<String>()

        for (file in files) {
            val target = File(destinationDir, file.name)
            if (target.exists() || !seenTargetNames.add(file.name)) {
                conflicting.add(file)
            } else {
                nonConflicting.add(file.absolutePath to null)
            }
        }
        return nonConflicting to conflicting
    }

    fun resolveConflicts(
        context: Context,
        files: List<File>,
        destinationDir: File,
        scope: CoroutineScope,
        onFinished: (resolvedPairs: List<Pair<String, String?>>) -> Unit
    ) {
        scope.launch(Dispatchers.Main) {
            val (nonConflicting, conflicting) = withContext(Dispatchers.IO) {
                partitionConflicts(files, destinationDir)
            }

            if (conflicting.isEmpty()) {
                onFinished(nonConflicting)
                return@launch
            }

            val resolved = nonConflicting.toMutableList()
            var doForAllAction: ConflictAction? = null
            var currentIndex = 0

            suspend fun applyAction(file: File, action: ConflictAction) {
                when (action) {
                    ConflictAction.SKIP -> {
                        // Omit file from resolved
                    }
                    ConflictAction.REPLACE -> {
                        resolved.add(file.absolutePath to null)
                    }
                    ConflictAction.KEEP_BOTH -> {
                        val reservedNames = resolved.mapNotNull { it.second ?: File(it.first).name }.toSet()
                        val uniqueFile = withContext(Dispatchers.IO) {
                            FileUtils.getUniqueDestinationFile(
                                destinationDir,
                                file.name,
                                reservedNames,
                                isDirectory = file.isDirectory
                            )
                        }
                        resolved.add(file.absolutePath to uniqueFile.name)
                    }
                }
            }

            fun processNext() {
                scope.launch(Dispatchers.Main) {
                    while (currentIndex < conflicting.size) {
                        val currentFile = conflicting[currentIndex]

                        val actionToUse = doForAllAction
                        if (actionToUse != null) {
                            applyAction(currentFile, actionToUse)
                            currentIndex++
                            continue
                        }

                        if ((context as? Activity)?.let { !it.isFinishing && !it.isDestroyed } == false) {
                            return@launch
                        }

                        val binding = DialogFileConflictBinding.inflate(LayoutInflater.from(context))
                        binding.textConflictMessage.text = context.getString(R.string.conflict_dialog_message, currentFile.name)

                        var dialog: AlertDialog? = null
                        var handled = false

                        val handleChoice = { action: ConflictAction ->
                            if (!handled) {
                                handled = true
                                if (binding.checkboxDoForAll.isChecked) {
                                    doForAllAction = action
                                }
                                dialog?.dismiss()
                                scope.launch(Dispatchers.Main) {
                                    applyAction(currentFile, action)
                                    currentIndex++
                                    processNext()
                                }
                            }
                        }

                        binding.btnSkip.setOnClickListener {
                            handleChoice(ConflictAction.SKIP)
                        }

                        binding.btnReplace.setOnClickListener {
                            handleChoice(ConflictAction.REPLACE)
                        }

                        binding.btnKeepBoth.setOnClickListener {
                            handleChoice(ConflictAction.KEEP_BOTH)
                        }

                        dialog = MaterialAlertDialogBuilder(context, R.style.MaterialDialog)
                            .setView(binding.root)
                            .setCancelable(true)
                            .setOnCancelListener {
                                if (!handled) {
                                    handled = true
                                    onFinished(emptyList())
                                }
                            }
                            .create()

                        var completionHandle: DisposableHandle? = null
                        completionHandle = scope.coroutineContext[Job]?.invokeOnCompletion {
                            val openDialog = dialog ?: return@invokeOnCompletion
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                if (openDialog.isShowing) openDialog.dismiss()
                            } else {
                                Handler(Looper.getMainLooper()).post {
                                    if (openDialog.isShowing) openDialog.dismiss()
                                }
                            }
                        }
                        dialog.setOnDismissListener {
                            completionHandle?.dispose()
                        }

                        dialog.show()
                        return@launch
                    }

                    onFinished(resolved)
                }
            }

            processNext()
        }
    }
}
