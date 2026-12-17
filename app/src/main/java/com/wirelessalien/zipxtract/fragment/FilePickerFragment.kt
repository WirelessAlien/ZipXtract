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

import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.view.ActionMode
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.adapter.FilePickerAdapter
import com.wirelessalien.zipxtract.databinding.DialogFilePickerBinding
import com.wirelessalien.zipxtract.helper.StorageHelper
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

class FilePickerFragment : BottomSheetDialogFragment(), FilePickerAdapter.OnItemClickListener, FilePickerAdapter.ActionModeProvider {

    override var actionMode: ActionMode? = null

    enum class SortBy {
        SORT_BY_NAME, SORT_BY_SIZE, SORT_BY_MODIFIED, SORT_BY_EXTENSION
    }

    private lateinit var sharedPreferences: SharedPreferences
    private var sortBy: SortBy = SortBy.SORT_BY_NAME
    private var sortAscending: Boolean = true
    private var fileLoadingJob: Job? = null


    interface FilePickerListener {
        fun onFilesSelected(files: List<File>)
    }

    private var _binding: DialogFilePickerBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: FilePickerAdapter
    private var currentPath: String = Environment.getExternalStorageDirectory().absolutePath
    private var listener: FilePickerListener? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogFilePickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CURRENT_PATH, currentPath)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        fileLoadingJob?.cancel()
        _binding?.recyclerView?.adapter = null
        _binding = null
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        isCancelable = false
        savedInstanceState?.getString(STATE_CURRENT_PATH)?.let {
            currentPath = it
        }

        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
        sortBy = SortBy.valueOf(sharedPreferences.getString("sortBy", SortBy.SORT_BY_NAME.name) ?: SortBy.SORT_BY_NAME.name)
        sortAscending = sharedPreferences.getBoolean("sortAscending", true)

        adapter = FilePickerAdapter(requireContext(), ArrayList())
        adapter.setOnItemClickListener(this)
        adapter.setActionModeProvider(this)
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, windowInsets ->
            val sysInsets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val extraImeBottom = (imeInsets.bottom - sysInsets.bottom).coerceAtLeast(0)
            v.updatePadding(bottom = extraImeBottom)
            windowInsets
        }

        binding.btnBackTop.setOnClickListener {
            handleBackNavigation()
        }
        binding.btnCancel.setOnClickListener {
            dismiss()
        }
        binding.btnSelect.setOnClickListener {
            val selectedFiles = adapter.getSelectedItems()
            if (selectedFiles.isNotEmpty()) {
                deliverSelection(selectedFiles)
            }
            dismiss()
        }
        binding.btnAddFolder.setOnClickListener {
            val folder = File(currentPath)
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(R.string.add_folder_confirmation_title))
                .setMessage(getString(R.string.add_folder_confirmation_message, folder.name))
                .setNegativeButton(resources.getString(R.string.cancel)) { dialog, _ ->
                    dialog.dismiss()
                }
                .setPositiveButton(resources.getString(R.string.add)) { _, _ ->
                    deliverSelection(listOf(folder))
                    dismiss()
                }
                .show()
        }

        binding.storageChip.setOnLongClickListener {
            showStoragePopupMenu(it)
            true
        }

        binding.storageChip.setOnClickListener {
            val sdCardPath = StorageHelper.getSdCardPath(requireContext())
            val basePath = Environment.getExternalStorageDirectory().absolutePath
            val currentPathToCheck = currentPath

            val targetPath = if (sdCardPath != null && currentPathToCheck.startsWith(sdCardPath)) {
                sdCardPath
            } else {
                basePath
            }
            if (currentPathToCheck != targetPath) {
                loadFiles(targetPath)
            }
        }

        loadFiles(currentPath)
        updateCurrentPathChip()
        updateSelectedCount()

        val backCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        }
        (dialog as? ComponentDialog)?.onBackPressedDispatcher?.addCallback(viewLifecycleOwner, backCallback)
    }

    private fun updateSelectedCount() {
        val selectedCount = adapter.getSelectedItems().size
        if (selectedCount > 0) {
            binding.btnSelect.text = getString(R.string.select_files, selectedCount)
        } else {
            binding.btnSelect.text = getString(R.string.add)
        }
    }

    private fun showStoragePopupMenu(view: View) {
        val popup = PopupMenu(requireContext(), view)
        val internalStorage = getString(R.string.internal_storage)
        val sdCardString = getString(R.string.sd_card)
        val sdCardPath = StorageHelper.getSdCardPath(requireContext())

        popup.menu.add(0, 1, 0, internalStorage)
        if (sdCardPath != null) {
            popup.menu.add(0, 2, 1, sdCardString)
        }

        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                1 -> {
                    loadFiles(Environment.getExternalStorageDirectory().absolutePath)
                    true
                }
                2 -> {
                    if (sdCardPath != null) loadFiles(sdCardPath)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun updateCurrentPathChip() {
        val internalStorage = getString(R.string.internal_storage)
        val sdCardString = getString(R.string.sd_card)
        val sdCardPath = StorageHelper.getSdCardPath(requireContext())
        val basePath = Environment.getExternalStorageDirectory().absolutePath
        val isSdCard = sdCardPath != null && currentPath.startsWith(sdCardPath)

        // Update storageChip text based on current root
        if (isSdCard) {
            binding.storageChip.text = sdCardString
        } else {
            binding.storageChip.text = internalStorage
        }
        binding.storageChip.isChipIconVisible = true

        val displayPath = when {
            currentPath.startsWith(basePath) -> currentPath.replace(basePath, internalStorage)
            isSdCard -> currentPath.replace(sdCardPath, sdCardString)
            else -> currentPath
        }.split("/").filter { it.isNotEmpty() }

        binding.chipGroupPath.removeAllViews()

        var pathAccumulator = ""

        for ((index, part) in displayPath.withIndex()) {
            if (index == 0) {
                if (part == internalStorage) pathAccumulator = basePath
                else if (part == sdCardString && isSdCard) pathAccumulator = sdCardPath
                else pathAccumulator = "/$part"

                continue
            } else {
                pathAccumulator = if (pathAccumulator.endsWith("/")) "$pathAccumulator$part" else "$pathAccumulator/$part"
            }

            binding.chipGroupPath.addView(com.wirelessalien.zipxtract.helper.PathUtils.createBreadcrumbSeparator(requireContext()))

            val chip = LayoutInflater.from(requireContext()).inflate(R.layout.custom_chip, binding.chipGroupPath, false) as Chip
            chip.text = part

            val finalPathForChip = pathAccumulator

            chip.setOnClickListener {
                loadFiles(finalPathForChip)
            }
            binding.chipGroupPath.addView(chip)
        }

        binding.horizontalScrollView.post {
            binding.horizontalScrollView.fullScroll(View.FOCUS_RIGHT)
        }
    }

    private fun handleBackNavigation() {
        val sdCardPath = StorageHelper.getSdCardPath(requireContext())
        val basePath = Environment.getExternalStorageDirectory().absolutePath
        val currentFile = File(currentPath)
        val baseFile = File(basePath)
        val isAtInternalRoot = currentFile.absolutePath == baseFile.absolutePath
        val isAtSdCardRoot = sdCardPath != null && currentFile.absolutePath == File(sdCardPath).absolutePath

        if (isAtInternalRoot || isAtSdCardRoot) {
            dismiss()
            return
        }
        val parent = currentFile.parentFile
        if (parent != null && parent.canRead() &&
            (parent.absolutePath.startsWith(baseFile.absolutePath) || (sdCardPath != null && parent.absolutePath.startsWith(File(sdCardPath).absolutePath)))) {
            loadFiles(parent.absolutePath)
        } else {
            dismiss()
        }
    }

    private fun getFileTimeOfCreation(file: File): Long {
        return if (file.exists()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attr = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                attr.lastModifiedTime().toMillis()
            } else {
                file.lastModified()
            }
        } else {
            0L
        }
    }

    private fun loadFiles(path: String) {
        fileLoadingJob?.cancel()

        currentPath = path
        updateCurrentPathChip()

        binding.shimmerViewContainer.startShimmer()
        binding.shimmerViewContainer.visibility = View.VISIBLE
        binding.recyclerView.visibility = View.GONE

        fileLoadingJob = viewLifecycleOwner.lifecycleScope.launch {
            val combinedList = withContext(Dispatchers.IO) {
                val file = File(path)
                val fileList = file.listFiles()?.toList() ?: emptyList()

                val files = ArrayList<File>()
                val directories = ArrayList<File>()

                fileList.forEach { f ->
                    if (f.isDirectory) {
                        directories.add(f)
                    } else {
                        files.add(f)
                    }
                }

                // Sort files based on current criteria
                when (sortBy) {
                    SortBy.SORT_BY_NAME -> {
                        directories.sortBy { it.name }
                        files.sortBy { it.name }
                    }
                    SortBy.SORT_BY_SIZE -> {
                        directories.sortBy { it.length() }
                        files.sortBy { it.length() }
                    }
                    SortBy.SORT_BY_MODIFIED -> {
                        directories.sortBy { getFileTimeOfCreation(it) }
                        files.sortBy { getFileTimeOfCreation(it) }
                    }
                    SortBy.SORT_BY_EXTENSION -> {
                        directories.sortBy { it.extension }
                        files.sortBy { it.extension }
                    }
                }

                if (!sortAscending) {
                    directories.reverse()
                    files.reverse()
                }

                val resultList = ArrayList<File>()
                resultList.addAll(directories)
                resultList.addAll(files)
                resultList to FilePickerAdapter.buildMetaMap(resultList)
            }

            val sdCardPath = StorageHelper.getSdCardPath(requireContext())
            if (path == Environment.getExternalStorageDirectory().absolutePath || (sdCardPath != null && path == sdCardPath)) {
                binding.btnAddFolder.visibility = View.GONE
            } else {
                binding.btnAddFolder.visibility = View.VISIBLE
            }

            adapter.updateFilesAndFilter(combinedList.first, metaMap = combinedList.second)

            binding.shimmerViewContainer.stopShimmer()
            binding.shimmerViewContainer.visibility = View.GONE
            binding.recyclerView.visibility = View.VISIBLE
        }
    }

    override fun onStart() {
        super.onStart()
        val bottomSheetDialog = dialog as? BottomSheetDialog
        bottomSheetDialog?.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        val bottomSheet = bottomSheetDialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        bottomSheet?.let { sheet ->
            val behavior = BottomSheetBehavior.from(sheet)
            sheet.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.isDraggable = false
        }
    }

    private fun deliverSelection(files: List<File>) {
        listener?.onFilesSelected(files)
        val requestKey = arguments?.getString(ARG_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
        val result = Bundle().apply {
            putStringArrayList(RESULT_PATHS, ArrayList(files.map { it.absolutePath }))
        }
        setFragmentResult(requestKey, result)
    }

    override fun onDestroy() {
        super.onDestroy()
        fileLoadingJob?.cancel()
    }

    override fun onItemClick(file: File, filePath: String) {
        if (file.isDirectory) {
            loadFiles(file.absolutePath)
        } else {
            toggleSelection(adapter.files.indexOf(file))
        }
    }

    override fun startActionMode(position: Int) {
        // Not needed
    }

    override fun toggleSelection(position: Int) {
        updateSelectedCount()
    }

    override fun getSelectedItemCount(): Int {
        return adapter.getSelectedItems().size
    }


    fun setFilePickerListener(listener: FilePickerListener) {
        this.listener = listener
    }

    companion object {
        const val DEFAULT_REQUEST_KEY = "file_picker_result"
        const val RESULT_PATHS = "result_paths"
        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val STATE_CURRENT_PATH = "state_current_path"

        fun newInstance(requestKey: String = DEFAULT_REQUEST_KEY): FilePickerFragment {
            return FilePickerFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_REQUEST_KEY, requestKey)
                }
            }
        }
    }
}
