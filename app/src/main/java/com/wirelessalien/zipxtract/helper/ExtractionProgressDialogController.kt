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

/**
 * Manages the extraction progress dialog and its collapsible tail-following file log.
 */
class ExtractionProgressDialogController(
    private val context: Context,
    layoutInflater: LayoutInflater,
    onCancel: () -> Unit
) {
    private val binding = ProgressDialogExtractBinding.inflate(layoutInflater)
    private val logBuffer = TailLogBuffer(maxLines = 100)
    private var isLogExpanded = false

    private val dialog: AlertDialog = MaterialAlertDialogBuilder(context, R.style.MaterialDialog)
        .setView(binding.root)
        .setCancelable(false)
        .create()

    init {
        binding.detailsToggleButton.setOnClickListener {
            isLogExpanded = !isLogExpanded
            binding.logContainer.visibility = if (isLogExpanded) View.VISIBLE else View.GONE
            binding.detailsToggleButton.setText(if (isLogExpanded) R.string.hide_details else R.string.show_details)
            if (isLogExpanded) {
                binding.logScrollView.post { binding.logScrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }

        binding.backgroundButton.setOnClickListener {
            dialog.dismiss()
        }

        binding.cancelButton.setOnClickListener {
            onCancel()
        }
    }

    val isShowing: Boolean
        get() = dialog.isShowing

    fun showNew(initialText: String = context.getString(R.string.extraction_ongoing)) {
        logBuffer.clear()
        binding.progressBar.isIndeterminate = false
        binding.progressBar.progress = 0
        binding.progressText.text = initialText
        binding.logTextView.text = context.getString(R.string.waiting_for_files)
        isLogExpanded = false
        binding.logContainer.visibility = View.GONE
        binding.detailsToggleButton.setText(R.string.show_details)
        dialog.show()
    }

    fun showExisting() {
        if (!dialog.isShowing) {
            dialog.show()
        }
    }

    fun dismiss() {
        if (dialog.isShowing) {
            dialog.dismiss()
        }
    }

    fun setIndeterminate(indeterminate: Boolean) {
        binding.progressBar.isIndeterminate = indeterminate
    }

    fun updateProgress(
        progress: Int,
        currentFile: String?,
        indeterminateOnComplete: Boolean = false
    ) {
        if (indeterminateOnComplete && progress == 100) {
            binding.progressBar.isIndeterminate = true
            binding.progressText.text = context.getString(R.string.extraction_ongoing)
        } else {
            binding.progressBar.isIndeterminate = false
            binding.progressBar.progress = progress
            binding.progressText.text = context.getString(R.string.extracting_progress, progress)
        }

        if (logBuffer.append(currentFile)) {
            val wasAtBottom = !binding.logScrollView.canScrollVertically(1)
            binding.logTextView.text = logBuffer.asText()
            if (isLogExpanded && wasAtBottom) {
                binding.logScrollView.post { binding.logScrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }
}
