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

package com.wirelessalien.zipxtract.fragment

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.databinding.BottomSheetNewArchiveBinding
import com.wirelessalien.zipxtract.helper.OngoingTask
import com.wirelessalien.zipxtract.helper.OngoingTaskManager
import com.wirelessalien.zipxtract.helper.TaskStatus
import com.wirelessalien.zipxtract.helper.TaskType
import kotlinx.coroutines.launch

class NewArchiveBottomSheetDialogFragment : BottomSheetDialogFragment() {

    interface NewArchiveListener {
        fun onCreateZip()
        fun onCreate7z()
        fun onCreateTar()
        fun onCancelOngoing()
        fun onExpandOngoing(task: OngoingTask)
    }

    private var _binding: BottomSheetNewArchiveBinding? = null
    private val binding get() = _binding!!
    private var listener: NewArchiveListener? = null

    fun setListener(listener: NewArchiveListener) {
        this.listener = listener
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        if (listener == null) {
            listener = (parentFragment as? NewArchiveListener) ?: (context as? NewArchiveListener)
        }
    }

    override fun onDetach() {
        super.onDetach()
        if (listener === parentFragment || listener === context) {
            listener = null
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetNewArchiveBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(bottom = insets.bottom)
            windowInsets
        }

        binding.cardCreateZip.setOnClickListener {
            val currentListener = listener
            if (currentListener != null) {
                currentListener.onCreateZip()
            } else {
                parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(EXTRA_ACTION to ACTION_CREATE_ZIP))
            }
            dismiss()
        }

        binding.cardCreate7z.setOnClickListener {
            val currentListener = listener
            if (currentListener != null) {
                currentListener.onCreate7z()
            } else {
                parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(EXTRA_ACTION to ACTION_CREATE_7Z))
            }
            dismiss()
        }

        binding.cardCreateTar.setOnClickListener {
            val currentListener = listener
            if (currentListener != null) {
                currentListener.onCreateTar()
            } else {
                parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(EXTRA_ACTION to ACTION_CREATE_TAR))
            }
            dismiss()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                OngoingTaskManager.currentTask.collect { task ->
                    updateOngoingProcessUI(task)
                }
            }
        }
    }

    private fun updateOngoingProcessUI(task: OngoingTask?) {
        val isRunning = task?.status == TaskStatus.RUNNING
        val cardAlpha = if (isRunning) 0.5f else 1.0f
        binding.cardCreateZip.isEnabled = !isRunning
        binding.cardCreateZip.alpha = cardAlpha
        binding.cardCreate7z.isEnabled = !isRunning
        binding.cardCreate7z.alpha = cardAlpha
        binding.cardCreateTar.isEnabled = !isRunning
        binding.cardCreateTar.alpha = cardAlpha

        if (task == null || task.status == TaskStatus.ERROR || task.status == TaskStatus.CANCELLED) {
            binding.cardOngoingProcess.visibility = View.GONE
            return
        }

        binding.cardOngoingProcess.visibility = View.VISIBLE
        val title = when (task.type) {
            TaskType.EXTRACTION -> getString(R.string.task_extracting, task.name)
            TaskType.ARCHIVE -> getString(R.string.task_archiving, task.name)
        }

        when (task.status) {
            TaskStatus.RUNNING -> {
                binding.ongoingTaskName.text = title
                if (task.progress in 1..99) {
                    binding.ongoingCircularProgress.isIndeterminate = false
                    binding.ongoingCircularProgress.progress = task.progress
                    binding.ongoingTaskProgress.text = "${task.progress}%"
                } else {
                    binding.ongoingCircularProgress.isIndeterminate = true
                    binding.ongoingTaskProgress.text = if (task.progress == 100) "100%" else getString(R.string.in_progress)
                }

                if (!task.currentFile.isNullOrBlank()) {
                    binding.ongoingCurrentFile.visibility = View.VISIBLE
                    binding.ongoingCurrentFile.text = task.currentFile
                } else {
                    binding.ongoingCurrentFile.visibility = View.GONE
                }

                binding.btnOngoingCancel.visibility = View.VISIBLE
                binding.btnOngoingCancel.text = getString(R.string.cancel)
                binding.btnOngoingCancel.setOnClickListener {
                    val currentListener = listener
                    if (currentListener != null) {
                        currentListener.onCancelOngoing()
                    } else {
                        parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(EXTRA_ACTION to ACTION_CANCEL_ONGOING))
                    }
                }

                binding.btnOngoingExpand.visibility = View.VISIBLE
                binding.btnOngoingExpand.text = getString(R.string.expand)
                binding.btnOngoingExpand.setOnClickListener {
                    val currentListener = listener
                    if (currentListener != null) {
                        currentListener.onExpandOngoing(task)
                    } else {
                        parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(EXTRA_ACTION to ACTION_EXPAND_ONGOING))
                    }
                    dismiss()
                }

                binding.cardOngoingProcess.setOnClickListener {
                    val currentListener = listener
                    if (currentListener != null) {
                        currentListener.onExpandOngoing(task)
                    } else {
                        parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(EXTRA_ACTION to ACTION_EXPAND_ONGOING))
                    }
                    dismiss()
                }
            }
            TaskStatus.COMPLETED -> {
                binding.ongoingTaskName.text = getString(R.string.task_completed, task.name)
                binding.ongoingCircularProgress.isIndeterminate = false
                binding.ongoingCircularProgress.progress = 100
                binding.ongoingTaskProgress.text = getString(R.string.tap_to_open_folder)
                binding.ongoingCurrentFile.visibility = View.GONE

                binding.btnOngoingCancel.visibility = View.VISIBLE
                binding.btnOngoingCancel.text = getString(R.string.btn_close)
                binding.btnOngoingCancel.setOnClickListener {
                    OngoingTaskManager.clearTask()
                }

                binding.btnOngoingExpand.visibility = View.VISIBLE
                binding.btnOngoingExpand.text = getString(R.string.btn_open)
                binding.btnOngoingExpand.setOnClickListener {
                    val currentListener = listener
                    if (currentListener != null) {
                        currentListener.onExpandOngoing(task)
                    } else {
                        parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(EXTRA_ACTION to ACTION_EXPAND_ONGOING))
                    }
                    dismiss()
                }

                binding.cardOngoingProcess.setOnClickListener {
                    val currentListener = listener
                    if (currentListener != null) {
                        currentListener.onExpandOngoing(task)
                    } else {
                        parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(EXTRA_ACTION to ACTION_EXPAND_ONGOING))
                    }
                    dismiss()
                }
            }
            TaskStatus.ERROR, TaskStatus.CANCELLED -> {
                binding.cardOngoingProcess.visibility = View.GONE
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val REQUEST_KEY = "NewArchiveBottomSheetResult"
        const val EXTRA_ACTION = "action"
        const val ACTION_CREATE_ZIP = "create_zip"
        const val ACTION_CREATE_7Z = "create_7z"
        const val ACTION_CREATE_TAR = "create_tar"
        const val ACTION_CANCEL_ONGOING = "cancel_ongoing"
        const val ACTION_EXPAND_ONGOING = "expand_ongoing"

        fun newInstance(): NewArchiveBottomSheetDialogFragment {
            return NewArchiveBottomSheetDialogFragment()
        }
    }
}
