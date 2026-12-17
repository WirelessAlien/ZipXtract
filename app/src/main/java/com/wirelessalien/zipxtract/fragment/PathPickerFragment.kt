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
import android.content.DialogInterface
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.PopupMenu
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.view.ActionMode
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.adapter.FilePickerAdapter
import com.wirelessalien.zipxtract.databinding.DialogPathPickerBinding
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

class PathPickerFragment : BottomSheetDialogFragment(), FilePickerAdapter.OnItemClickListener,
    FilePickerAdapter.ActionModeProvider {

    override var actionMode: ActionMode? = null

    enum class SortBy {
        SORT_BY_NAME, SORT_BY_SIZE, SORT_BY_MODIFIED, SORT_BY_EXTENSION
    }

    private lateinit var sharedPreferences: SharedPreferences
    private var sortBy: SortBy = SortBy.SORT_BY_NAME
    private var sortAscending: Boolean = true
    private var fileLoadingJob: Job? = null

    interface PathPickerListener {
        fun onPathSelected(path: String)
    }

    private var _binding: DialogPathPickerBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: FilePickerAdapter
    private var currentPath: String = Environment.getExternalStorageDirectory().absolutePath
    private var listener: PathPickerListener? = null
    private var pathSelected = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogPathPickerBinding.inflate(inflater, container, false)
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
        sortBy = SortBy.valueOf(
            sharedPreferences.getString("sortBy", SortBy.SORT_BY_NAME.name)
                ?: SortBy.SORT_BY_NAME.name
        )
        sortAscending = sharedPreferences.getBoolean("sortAscending", true)

        // We use FilePickerAdapter but will filter out files, showing only directories
        adapter = FilePickerAdapter(requireContext(), ArrayList())
        adapter.setOnItemClickListener(this)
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
            pathSelected = true
            listener?.onPathSelected(currentPath)
            val requestKey = arguments?.getString(ARG_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
            setFragmentResult(requestKey, Bundle().apply {
                putString(RESULT_PATH, currentPath)
            })
            dismiss()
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

        binding.searchDirectoryInput.doAfterTextChanged { text ->
            adapter.filter(text?.toString())
        }

        binding.searchDirectoryInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(binding.searchDirectoryInput.windowToken, 0)
                binding.searchDirectoryInput.clearFocus()
                true
            } else {
                false
            }
        }

        val backCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        }
        (dialog as? ComponentDialog)?.onBackPressedDispatcher?.addCallback(viewLifecycleOwner, backCallback)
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
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.searchDirectoryInput.windowToken, 0)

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

        if (binding.searchDirectoryInput.text?.isNotEmpty() == true) {
            binding.searchDirectoryInput.text?.clear()
        }
        binding.searchDirectoryInput.clearFocus()
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.searchDirectoryInput.windowToken, 0)

        binding.shimmerViewContainer.startShimmer()
        binding.shimmerViewContainer.visibility = View.VISIBLE
        binding.recyclerView.visibility = View.GONE

        fileLoadingJob = viewLifecycleOwner.lifecycleScope.launch {
            val combinedList = withContext(Dispatchers.IO) {
                val file = File(path)
                val fileList = file.listFiles()?.toList() ?: emptyList()

                val directories = ArrayList<File>()

                fileList.forEach { f ->
                    if (f.isDirectory) {
                        directories.add(f)
                    }
                }

                // Sort files based on current criteria
                when (sortBy) {
                    SortBy.SORT_BY_NAME -> {
                        directories.sortBy { it.name }
                    }

                    SortBy.SORT_BY_SIZE -> {
                        directories.sortBy { it.length() }
                    }

                    SortBy.SORT_BY_MODIFIED -> {
                        directories.sortBy { getFileTimeOfCreation(it) }
                    }

                    SortBy.SORT_BY_EXTENSION -> {
                        directories.sortBy { it.extension }
                    }
                }

                if (!sortAscending) {
                    directories.reverse()
                }

                directories to FilePickerAdapter.buildMetaMap(directories)
            }

//            if (path == Environment.getExternalStorageDirectory().absolutePath) {
//                binding.btnAddFolder.visibility = View.GONE
//            } else {
//                binding.btnAddFolder.visibility = View.VISIBLE
//            }

            adapter.updateFilesAndFilter(combinedList.first, binding.searchDirectoryInput.text?.toString(), metaMap = combinedList.second)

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
        val bottomSheet =
            bottomSheetDialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        bottomSheet?.let { sheet ->
            val behavior = BottomSheetBehavior.from(sheet)
            sheet.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.isDraggable = false
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (!pathSelected && isAdded && activity?.isChangingConfigurations != true) {
            val requestKey = arguments?.getString(ARG_REQUEST_KEY) ?: DEFAULT_REQUEST_KEY
            setFragmentResult(requestKey, Bundle())
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        fileLoadingJob?.cancel()
    }

    override fun onItemClick(file: File, filePath: String) {
        if (file.isDirectory) {
            loadFiles(file.absolutePath)
        }
    }

    override fun startActionMode(position: Int) {
        // Not needed
    }

    override fun toggleSelection(position: Int) {
        // Not needed
    }

    override fun getSelectedItemCount(): Int {
        return 0
    }

    fun setPathPickerListener(listener: PathPickerListener) {
        this.listener = listener
    }

    companion object {
        const val DEFAULT_REQUEST_KEY = "path_picker_result"
        const val RESULT_PATH = "result_path"
        private const val ARG_REQUEST_KEY = "arg_request_key"
        private const val STATE_CURRENT_PATH = "state_current_path"

        fun newInstance(requestKey: String = DEFAULT_REQUEST_KEY): PathPickerFragment {
            return PathPickerFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_REQUEST_KEY, requestKey)
                }
            }
        }
    }
}
