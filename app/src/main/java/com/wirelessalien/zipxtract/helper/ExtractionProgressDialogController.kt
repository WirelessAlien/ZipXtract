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

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.databinding.ProgressDialogExtractBinding
import com.wirelessalien.zipxtract.viewmodel.ExtractionProgressViewModel

/**
 * Manages the extraction progress dialog and its collapsible tail-following file log.
 */
class ExtractionProgressDialogController(
    private val context: Context,
    layoutInflater: LayoutInflater,
    onCancel: () -> Unit,
    private val state: ExtractionProgressViewModel = ExtractionProgressViewModel()
) {
    private val binding = ProgressDialogExtractBinding.inflate(layoutInflater)

    private val dialog: AlertDialog = MaterialAlertDialogBuilder(context, R.style.MaterialDialog)
        .setView(binding.root)
        .setCancelable(false)
        .create()

    init {
        binding.detailsToggleButton.setOnClickListener {
            state.isLogExpanded = !state.isLogExpanded
            applyLogExpansion()
        }

        binding.backgroundButton.setOnClickListener {
            state.isDialogVisible = false
            dialog.dismiss()
        }

        binding.cancelButton.setOnClickListener {
            state.isDialogVisible = false
            onCancel()
        }
    }

    private fun applyLogExpansion() {
        binding.logContainer.visibility = if (state.isLogExpanded) View.VISIBLE else View.GONE
        binding.detailsToggleButton.setText(if (state.isLogExpanded) R.string.hide_details else R.string.show_details)
        if (state.isLogExpanded) {
            binding.logScrollView.post { binding.logScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    val isShowing: Boolean
        get() = dialog.isShowing

    fun showNew(initialText: String = context.getString(R.string.extraction_ongoing)) {
        state.logBuffer.clear()
        state.progress = 0
        state.isIndeterminate = false
        state.indeterminateOnComplete = false
        state.isLogExpanded = false
        state.initialText = initialText
        state.isDialogVisible = true

        binding.progressBar.isIndeterminate = false
        binding.progressBar.progress = 0
        binding.progressText.text = initialText
        binding.logTextView.text = context.getString(R.string.waiting_for_files)
        applyLogExpansion()
        dialog.show()
    }

    fun showExisting() {
        state.isDialogVisible = true
        restoreStateToViews()
        if (!dialog.isShowing) {
            dialog.show()
        }
    }

    fun restoreIfVisible() {
        if (state.isDialogVisible && !dialog.isShowing) {
            restoreStateToViews()
            dialog.show()
        }
    }

    private fun restoreStateToViews() {
        if (state.indeterminateOnComplete && state.progress == 100) {
            binding.progressBar.isIndeterminate = true
            binding.progressText.text = context.getString(R.string.extraction_ongoing)
        } else {
            binding.progressBar.isIndeterminate = state.isIndeterminate
            binding.progressBar.progress = state.progress
            binding.progressText.text = if (state.progress > 0) {
                context.getString(R.string.extracting_progress, state.progress)
            } else {
                state.initialText ?: context.getString(R.string.extraction_ongoing)
            }
        }
        val logText = state.logBuffer.asText()
        binding.logTextView.text = logText.ifEmpty { context.getString(R.string.waiting_for_files) }
        applyLogExpansion()
    }

    fun dismiss() {
        state.isDialogVisible = false
        if (dialog.isShowing) {
            dialog.dismiss()
        }
    }

    fun dismissForLifecycle() {
        if (dialog.isShowing) {
            dialog.dismiss()
        }
    }

    fun setIndeterminate(indeterminate: Boolean) {
        state.isIndeterminate = indeterminate
        binding.progressBar.isIndeterminate = indeterminate
    }

    fun updateProgress(
        progress: Int,
        currentFile: String?,
        indeterminateOnComplete: Boolean = false
    ) {
        state.progress = progress
        state.indeterminateOnComplete = indeterminateOnComplete
        if (indeterminateOnComplete && progress == 100) {
            state.isIndeterminate = true
            binding.progressBar.isIndeterminate = true
            binding.progressText.text = context.getString(R.string.extraction_ongoing)
        } else {
            state.isIndeterminate = false
            binding.progressBar.isIndeterminate = false
            binding.progressBar.progress = progress
            binding.progressText.text = context.getString(R.string.extracting_progress, progress)
        }

        if (state.logBuffer.append(currentFile)) {
            val wasAtBottom = !binding.logScrollView.canScrollVertically(1)
            binding.logTextView.text = state.logBuffer.asText()
            if (state.isLogExpanded && wasAtBottom) {
                binding.logScrollView.post { binding.logScrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }
}
