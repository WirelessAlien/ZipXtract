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
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ActionMode
import androidx.core.content.ContextCompat
import androidx.core.view.MenuHost
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.adapter.ArchiveItemAdapter
import com.wirelessalien.zipxtract.constant.BroadcastConstants
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.databinding.BottomSheetOptionBinding
import com.wirelessalien.zipxtract.databinding.DialogUpdateModeBinding
import com.wirelessalien.zipxtract.databinding.FragmentSevenZipBinding
import com.wirelessalien.zipxtract.databinding.ItemUpdateModeBinding
import com.wirelessalien.zipxtract.databinding.PasswordInputDialogBinding
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.DeletionSafetyHelper
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.FileIconHelper
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.HapticHelper
import com.wirelessalien.zipxtract.helper.OngoingTaskManager
import com.wirelessalien.zipxtract.helper.PathUtils
import com.wirelessalien.zipxtract.helper.TaskType
import com.wirelessalien.zipxtract.helper.ZipLimitOverrideHelper
import com.wirelessalien.zipxtract.service.ExtractArchiveService
import com.wirelessalien.zipxtract.service.SevenZUpdateMode
import com.wirelessalien.zipxtract.service.SevenZUpdateSupport
import com.wirelessalien.zipxtract.service.Update7zService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Date

class SevenZipFragment : Fragment(), ArchiveItemAdapter.OnItemClickListener, FilePickerFragment.FilePickerListener, ArchiveItemAdapter.OnFileLongClickListener {

    private var actionMode: ActionMode? = null

    data class ArchiveItem(
        val path: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Date?,
        val isEncrypted: Boolean
    )

    private data class RawEntry(
        val path: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Date?,
        val isEncrypted: Boolean
    )

    private var _binding: FragmentSevenZipBinding? = null
    private val binding get() = _binding!!
    private lateinit var fileOperationsDao: FileOperationsDao
    private var archivePath: String? = null
    private lateinit var adapter: ArchiveItemAdapter
    private var randomAccessFile: RandomAccessFile? = null
    private var inStream: RandomAccessFileInStream? = null
    private var inArchive: IInArchive? = null
    class SevenZipStateViewModel : androidx.lifecycle.ViewModel() {
        @Volatile
        var archivePassword: String? = null
    }

    private lateinit var stateViewModel: SevenZipStateViewModel
    private var archivePassword: String?
        get() = if (::stateViewModel.isInitialized) stateViewModel.archivePassword else null
        set(value) {
            if (::stateViewModel.isInitialized) stateViewModel.archivePassword = value
        }
    private var passwordPromptedForUpdate = false
    private var activeOutputPathSetter: ((String) -> Unit)? = null
    private var cachedEntries: List<RawEntry> = emptyList()
    private var currentPath: String = ""
    private var currentSearchQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        stateViewModel = androidx.lifecycle.ViewModelProvider(this)[SevenZipStateViewModel::class.java]
        arguments?.let {
            archivePath = it.getString(ARG_ARCHIVE_PATH)
        }
        savedInstanceState?.let {
            currentPath = it.getString("state_current_path", "")
            currentSearchQuery = it.getString("state_current_search_query", "")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("state_current_path", currentPath)
        outState.putString("state_current_search_query", currentSearchQuery)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSevenZipBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        fileOperationsDao = FileOperationsDao(requireContext())

        val activity = activity as AppCompatActivity
        activity.supportActionBar?.setDisplayHomeAsUpEnabled(true)
        activity.supportActionBar?.title = File(archivePath ?: "Archive").name
        activity.findViewById<View>(R.id.tabLayout)?.visibility = View.GONE

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        })

        binding.cancelBtn.setOnClickListener {
            parentFragmentManager.popBackStack()
        }

        binding.btnExtractSelected.setOnClickListener {
            val selectedItems = adapter.getSelectedItems()
            if (selectedItems.isNotEmpty()) {
                showBottomSheetOptions(selectedItems)
            }
        }

        adapter = ArchiveItemAdapter(requireContext(), emptyList())
        adapter.setOnItemClickListener(this)
        adapter.setOnFileLongClickListener(this)
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter

        val initialBottomMargin = (binding.bottomBar.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val initialRightMargin = (binding.bottomBar.layoutParams as ViewGroup.MarginLayoutParams).rightMargin

        var systemBarBottom = 0
        ViewCompat.setOnApplyWindowInsetsListener(binding.recyclerView) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            systemBarBottom = insets.bottom
            _binding?.let { b ->
                v.updatePadding(bottom = systemBarBottom + b.bottomBar.height + initialBottomMargin)
            }
            windowInsets
        }
        binding.bottomBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            _binding?.let { b ->
                b.recyclerView.updatePadding(bottom = systemBarBottom + b.bottomBar.height + initialBottomMargin)
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomBar) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.layoutParams = (v.layoutParams as ViewGroup.MarginLayoutParams).apply {
                bottomMargin = initialBottomMargin + insets.bottom
                rightMargin = initialRightMargin + insets.right
            }
            windowInsets
        }

        binding.searchArchiveInput.doAfterTextChanged { text ->
            val query = text?.toString()?.trim() ?: ""
            if (query != currentSearchQuery) {
                currentSearchQuery = query
                applySearchFilter()
            }
        }

        binding.searchArchiveInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(binding.searchArchiveInput.windowToken, 0)
                binding.searchArchiveInput.clearFocus()
                true
            } else {
                false
            }
        }

        openArchiveAndLoad()

        parentFragmentManager.setFragmentResultListener("sevenzip_output_path_picker", viewLifecycleOwner) { _, bundle ->
            val path = bundle.getString(PathPickerFragment.RESULT_PATH) ?: return@setFragmentResultListener
            activeOutputPathSetter?.invoke(path)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            EventBus.events
                .flowWithLifecycle(viewLifecycleOwner.lifecycle, Lifecycle.State.STARTED)
                .collect { event ->
                when (event) {
                    is AppEvent.ArchiveProgress -> {
                        binding.progressBar.progress = event.progress
                    }
                    is AppEvent.ArchiveComplete -> {
                        passwordPromptedForUpdate = false
                        binding.progressBar.visibility = View.GONE
                        HapticHelper.performConfirm(binding.root)
                        Toast.makeText(requireContext(),
                            getString(R.string.archive_updated_successfully), Toast.LENGTH_SHORT).show()
                        openArchiveAndLoad(askPasswordOnFailure = false)
                    }
                    is AppEvent.ArchiveCancelled -> {
                        passwordPromptedForUpdate = false
                        binding.progressBar.visibility = View.GONE
                    }
                    is AppEvent.ArchiveError -> {
                        if (passwordPromptedForUpdate) {
                            archivePassword = null
                            passwordPromptedForUpdate = false
                        }
                        binding.progressBar.visibility = View.GONE
                        Toast.makeText(
                            requireContext(),
                            event.errorMessage?.takeIf { it.isNotBlank() } ?: getString(R.string.error_updating_archive),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    is AppEvent.ExtractionLimitExceeded -> {
                        ZipLimitOverrideHelper.showOverrideDialog(
                            context = requireContext(),
                            fileOperationsDao = fileOperationsDao,
                            event = event
                        )
                    }
                    is AppEvent.ExtractionConflict -> {
                        com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
                            .getPendingRequest(event.taskId)
                            ?.let { request ->
                                com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
                                    .showConflictDialog(requireContext(), request)
                            }
                    }
                    else -> {}
                }
            }
        }

        parentFragmentManager.setFragmentResultListener(
            FilePickerFragment.DEFAULT_REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            val paths = bundle.getStringArrayList(FilePickerFragment.RESULT_PATHS).orEmpty()
            if (paths.isNotEmpty()) {
                onFilesSelected(paths.map { File(it) })
            }
        }

        binding.fabAddFile.setOnClickListener {
            val filePicker = FilePickerFragment.newInstance()
            filePicker.show(parentFragmentManager, "file_picker")
        }
        updateCurrentPathChip()

        val menuHost: MenuHost = requireActivity()
        menuHost.addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                menu.clear()
            }

            override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                return if (menuItem.itemId == android.R.id.home) {
                    handleBackNavigation()
                    true
                } else {
                    false
                }
            }
        }, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    private fun updateCurrentPathChip() {
        binding.chipGroupPath.removeAllViews()
        val pathParts = currentPath.split("/").filter { it.isNotEmpty() }
        var cumulativePath = ""

        // root chip
        val rootChip = LayoutInflater.from(requireContext()).inflate(R.layout.custom_chip, binding.chipGroupPath, false) as Chip
        rootChip.text = "/"
        rootChip.setOnClickListener {
            loadArchiveItems("")
        }
        binding.chipGroupPath.addView(rootChip)

        for (part in pathParts) {
            cumulativePath += if (cumulativePath.isEmpty()) part else "/$part"
            binding.chipGroupPath.addView(com.wirelessalien.zipxtract.helper.PathUtils.createBreadcrumbSeparator(requireContext()))
            val chip = LayoutInflater.from(requireContext()).inflate(R.layout.custom_chip, binding.chipGroupPath, false) as Chip
            chip.text = part
            val pathToLoad = cumulativePath
            chip.setOnClickListener {
                loadArchiveItems(pathToLoad)
            }
            binding.chipGroupPath.addView(chip)
        }

        binding.horizontalScrollView.post {
            binding.horizontalScrollView.fullScroll(View.FOCUS_RIGHT)
        }
    }

    // The open callback supplies the password, needed when file names (headers) are encrypted.
    private fun openArchiveAndLoad(askPasswordOnFailure: Boolean = true) {
        val path = archivePath ?: return
        binding.progressBar.visibility = View.VISIBLE
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    closeArchive()
                    val raf = RandomAccessFile(path, "r")
                    randomAccessFile = raf
                    val stream = RandomAccessFileInStream(raf)
                    inStream = stream
                    val openCallback = object : IArchiveOpenCallback, ICryptoGetTextPassword {
                        override fun setTotal(files: Long?, bytes: Long?) {}
                        override fun setCompleted(files: Long?, bytes: Long?) {}
                        override fun cryptoGetTextPassword(): String = archivePassword.orEmpty()
                    }
                    val archive = SevenZip.openInArchive(null, stream, openCallback)
                    inArchive = archive

                    val count = archive.numberOfItems
                    val entries = ArrayList<RawEntry>(count)
                    for (i in 0 until count) {
                        val rawPath = archive.getStringProperty(i, PropID.PATH) ?: ""
                        val normalized = rawPath.replace("\\", "/")
                        val isDir = java.lang.Boolean.TRUE == archive.getProperty(i, PropID.IS_FOLDER)
                        val size = archive.getProperty(i, PropID.SIZE) as? Long ?: 0L
                        val lastModified = archive.getProperty(i, PropID.LAST_MODIFICATION_TIME) as? Date
                        val isEncrypted = archive.getProperty(i, PropID.ENCRYPTED) as? Boolean ?: false
                        entries.add(RawEntry(normalized, isDir, size, lastModified, isEncrypted))
                    }
                    cachedEntries = entries
                }
                binding.progressBar.visibility = View.GONE
                if (currentSearchQuery.isNotEmpty()) {
                    applySearchFilter()
                } else {
                    loadArchiveItems(currentPath)
                }
            } catch (e: Exception) {
                binding.progressBar.visibility = View.GONE
                e.printStackTrace()
                if (isAdded) {
                    if (askPasswordOnFailure) {
                        showArchivePasswordDialog(e.message)
                    } else {
                        archivePassword = null
                        Toast.makeText(
                            requireContext(),
                            getString(R.string.error_opening_archive, e.message),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun showArchivePasswordDialog(openError: String?) {
        val dialogBinding = PasswordInputDialogBinding.inflate(layoutInflater)
        MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(dialogBinding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                archivePassword = dialogBinding.passwordInput.text.toString().ifEmpty { null }
                openArchiveAndLoad(askPasswordOnFailure = false)
            }
            .setNegativeButton(getString(R.string.cancel)) { _, _ ->
                Toast.makeText(
                    requireContext(),
                    getString(R.string.error_opening_archive, openError),
                    Toast.LENGTH_LONG
                ).show()
            }
            .show()
    }

    private fun closeArchive() {
        try {
            inArchive?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            inArchive = null
        }
        try {
            inStream?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            inStream = null
        }
        try {
            randomAccessFile?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            randomAccessFile = null
        }
    }

    private fun loadArchiveItems(path: String) {
        currentPath = path
        updateCurrentPathChip()

        if (currentSearchQuery.isNotEmpty()) {
            applySearchFilter()
            return
        }

        adapter.isSearchMode = false
        binding.horizontalScrollView.visibility = View.VISIBLE
        binding.emptyView.visibility = View.GONE
        binding.recyclerView.visibility = View.VISIBLE

        val normalizedCurrentPath = currentPath.trimEnd('/')
        val children = mutableMapOf<String, ArchiveItem>()

        for (entry in cachedEntries) {
            val itemPath = entry.path.trim('/')
            val matches = if (normalizedCurrentPath.isEmpty()) {
                itemPath.isNotEmpty()
            } else {
                itemPath.startsWith("$normalizedCurrentPath/")
            }
            if (matches) {
                val relativePath = if (normalizedCurrentPath.isEmpty()) {
                    itemPath
                } else {
                    itemPath.substring(normalizedCurrentPath.length + 1)
                }
                if (relativePath.isEmpty()) continue

                val separatorIndex = relativePath.indexOf('/')
                if (separatorIndex > -1) {
                    // It's in a subdirectory. We only care about the subdirectory itself.
                    val dirName = relativePath.substring(0, separatorIndex)
                    if (dirName.isEmpty()) continue
                    val dirPath = if (normalizedCurrentPath.isEmpty()) dirName else "$normalizedCurrentPath/$dirName"
                    if (!children.containsKey(dirPath)) {
                        children[dirPath] = ArchiveItem(dirPath, true, 0, null, false)
                    }
                } else {
                    // It's a direct child file or an empty directory entry
                    if (!children.containsKey(itemPath)) {
                        children[itemPath] = ArchiveItem(itemPath, entry.isDirectory, entry.size, entry.lastModified, entry.isEncrypted)
                    }
                }
            }
        }
        val items = children.values.toList().sortedBy { it.path }
        binding.emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        binding.recyclerView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        adapter.updateItems(items)
    }

    private fun applySearchFilter() {
        if (currentSearchQuery.isEmpty()) {
            adapter.isSearchMode = false
            binding.horizontalScrollView.visibility = View.VISIBLE
            loadArchiveItems(currentPath)
            return
        }

        adapter.isSearchMode = true
        binding.horizontalScrollView.visibility = View.GONE

        val filtered = cachedEntries.filter { entry ->
            val name = entry.path.removeSuffix("/").substringAfterLast('/')
            name.contains(currentSearchQuery, ignoreCase = true) || entry.path.contains(currentSearchQuery, ignoreCase = true)
        }.map { entry ->
            ArchiveItem(entry.path, entry.isDirectory, entry.size, entry.lastModified, entry.isEncrypted)
        }.sortedWith(compareBy({ !it.isDirectory }, { it.path.lowercase() }))

        if (filtered.isEmpty()) {
            binding.emptyView.visibility = View.VISIBLE
            binding.recyclerView.visibility = View.GONE
        } else {
            binding.emptyView.visibility = View.GONE
            binding.recyclerView.visibility = View.VISIBLE
        }
        adapter.updateItems(filtered)
    }

    override fun onItemClick(item: ArchiveItem) {
        if (actionMode != null) {
            val position = adapter.itemCount.let { count ->
                (0 until count).firstOrNull { adapter.getItem(it) == item }
            }
            if (position != null) {
                toggleSelection(position)
            }
        } else {
            if (item.isDirectory) {
                if (currentSearchQuery.isNotEmpty()) {
                    binding.searchArchiveInput.text?.clear()
                }
                loadArchiveItems(item.path)
            } else {
                showBottomSheetOptions(listOf(item))
            }
        }
    }

    override fun onFileLongClick(item: ArchiveItem, view: View) {
        HapticHelper.performLongPress(view)
        if (actionMode == null) {
            actionMode = (activity as AppCompatActivity).startSupportActionMode(actionModeCallback)
        }
        val position = adapter.itemCount.let { count ->
            (0 until count).firstOrNull { adapter.getItem(it) == item }
        }
        if (position != null) {
            toggleSelection(position, view)
        }
    }

    private fun toggleSelection(position: Int, view: View? = null) {
        if (view != null) {
            HapticHelper.performContextClick(view)
        }
        adapter.toggleSelection(position)
        updateActionModeTitle()
    }

    private fun updateActionModeTitle() {
        val selectedItems = adapter.getSelectedItems()
        val count = selectedItems.size
        if (count == 0) {
            actionMode?.finish()
            updateBottomBar(false)
        } else {
            val totalBytes = selectedItems.sumOf { it.size }
            val sizeString = bytesToString(totalBytes)
            val countLabel = if (count == 1) getString(R.string.item) else getString(R.string.items)
            actionMode?.title = getString(R.string.selection_status_format, count, countLabel, sizeString)
            actionMode?.invalidate()
            updateBottomBar(true)
        }
    }

    private fun updateBottomBar(inActionMode: Boolean) {
        if (inActionMode) {
            binding.fabAddFile.visibility = View.GONE
            binding.cancelBtn.visibility = View.GONE
            binding.btnExtractSelected.visibility = View.VISIBLE
        } else {
            binding.fabAddFile.visibility = View.VISIBLE
            binding.cancelBtn.visibility = View.VISIBLE
            binding.btnExtractSelected.visibility = View.GONE
        }
    }

    private val actionModeCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean {
            mode?.menuInflater?.inflate(R.menu.menu_archive_action, menu)
            updateBottomBar(true)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean {
            return false
        }

        override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean {
            return when (item?.itemId) {
                R.id.menu_action_extract_selected -> {
                    val selectedItems = adapter.getSelectedItems()
                    if (selectedItems.isNotEmpty()) {
                        showBottomSheetOptions(selectedItems)
                    }
                    true
                }
                R.id.menu_action_select_all -> {
                    adapter.selectAll()
                    updateActionModeTitle()
                    HapticHelper.performConfirm(view)
                    true
                }
                R.id.menu_action_invert_selection -> {
                    adapter.invertSelection()
                    val count = adapter.getSelectedItems().size
                    if (count == 0) {
                        actionMode?.finish()
                    } else {
                        updateActionModeTitle()
                    }
                    HapticHelper.performConfirm(view)
                    true
                }
                R.id.menu_action_delete -> {
                    val selectedItems = adapter.getSelectedItems()
                    val totalSize = selectedItems.sumOf { it.size }
                    DeletionSafetyHelper.showArchiveDeleteConfirmationSheet(
                        requireContext(),
                        selectedItems.size,
                        totalSize
                    ) {
                        val pathsToRemove = selectedItems.map { it.path }
                        ensureUpdatePassword {
                            binding.progressBar.visibility = View.VISIBLE
                            val appContext = requireContext().applicationContext
                            viewLifecycleOwner.lifecycleScope.launch {
                                val jobId = withContext(Dispatchers.IO) {
                                    fileOperationsDao.addFilesForJob(pathsToRemove)
                                }
                                if (!isAdded) return@launch
                                val intent = Intent(appContext, Update7zService::class.java).apply {
                                    putExtra(ServiceConstants.EXTRA_ARCHIVE_PATH, archivePath)
                                    putExtra(ServiceConstants.EXTRA_ITEMS_TO_REMOVE_JOB_ID, jobId)
                                    archivePassword?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                                }
                                if (!com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(requireContext(), intent)) {
                                    binding.progressBar.visibility = View.GONE
                                }
                                mode?.finish()
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        override fun onDestroyActionMode(mode: ActionMode?) {
            actionMode = null
            adapter.clearSelection()
            updateBottomBar(false)
        }
    }

    override fun onFilesSelected(files: List<File>) {
        val options = listOf(
            Triple(SevenZUpdateMode.ADD_REPLACE, R.string.update_mode_add_replace, R.string.update_mode_add_replace_desc),
            Triple(SevenZUpdateMode.UPDATE_ADD, R.string.update_mode_update_add, R.string.update_mode_update_add_desc),
            Triple(SevenZUpdateMode.FRESHEN, R.string.update_mode_freshen, R.string.update_mode_freshen_desc),
            Triple(SevenZUpdateMode.SYNCHRONIZE, R.string.update_mode_synchronize, R.string.update_mode_synchronize_desc)
        )
        val dialogBinding = DialogUpdateModeBinding.inflate(layoutInflater)
        val context = requireContext()
        val colorPrimary = MaterialColors.getColor(dialogBinding.root, androidx.appcompat.R.attr.colorPrimary)
        val colorOutline = MaterialColors.getColor(dialogBinding.root, com.google.android.material.R.attr.colorOutlineVariant)
        val colorSelectedBg = MaterialColors.getColor(dialogBinding.root, com.google.android.material.R.attr.colorSecondaryContainer)
        val colorUnselectedBg = MaterialColors.getColor(dialogBinding.root, com.google.android.material.R.attr.colorSurface)
        val selectedStrokePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1.5f, resources.displayMetrics).toInt()
        val unselectedStrokePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, resources.displayMetrics).toInt()

        var selectedMode = SevenZUpdateMode.ADD_REPLACE
        val itemBindings = mutableListOf<Pair<SevenZUpdateMode, ItemUpdateModeBinding>>()

        fun updateSelection(mode: SevenZUpdateMode) {
            selectedMode = mode
            itemBindings.forEach { (itemMode, itemBinding) ->
                val isSelected = itemMode == mode
                itemBinding.updateModeRadio.isChecked = isSelected
                itemBinding.updateModeCard.strokeColor = if (isSelected) colorPrimary else colorOutline
                itemBinding.updateModeCard.strokeWidth = if (isSelected) selectedStrokePx else unselectedStrokePx
                itemBinding.updateModeCard.setCardBackgroundColor(if (isSelected) colorSelectedBg else colorUnselectedBg)
            }
        }

        options.forEach { (mode, titleRes, descRes) ->
            val itemBinding = ItemUpdateModeBinding.inflate(layoutInflater, dialogBinding.updateModeContainer, false)
            itemBinding.updateModeTitle.setText(titleRes)
            itemBinding.updateModeDescription.setText(descRes)
            itemBinding.updateModeCard.setOnClickListener {
                updateSelection(mode)
            }
            itemBindings.add(mode to itemBinding)
            dialogBinding.updateModeContainer.addView(itemBinding.root)
        }
        updateSelection(selectedMode)

        MaterialAlertDialogBuilder(context, R.style.MaterialDialog)
            .setTitle(getString(R.string.update_mode))
            .setView(dialogBinding.root)
            .setNegativeButton(resources.getString(R.string.cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .setPositiveButton(resources.getString(R.string.add)) { _, _ ->
                addFilesToArchive(files, selectedMode)
            }
            .show()
    }

    private fun addFilesToArchive(files: List<File>, updateMode: SevenZUpdateMode) {
        ensureUpdatePassword { startAddFiles(files, updateMode) }
    }

    // An archive with encrypted data needs its password to be updated; names alone may not have prompted for it.
    private fun ensureUpdatePassword(onReady: () -> Unit) {
        val hasEncrypted = if (cachedEntries.isNotEmpty()) {
            cachedEntries.any { it.isEncrypted }
        } else {
            inArchive?.let { SevenZUpdateSupport.hasEncryptedItems(it) } == true
        }
        val needsPassword = archivePassword == null && hasEncrypted
        if (!needsPassword) {
            onReady()
            return
        }
        val dialogBinding = PasswordInputDialogBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(dialogBinding.root)
            .setPositiveButton(getString(R.string.ok), null)
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
        // Set after show() so an empty password keeps the dialog open.
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val entered = dialogBinding.passwordInput.text.toString()
            if (entered.isEmpty()) {
                dialogBinding.passwordInput.error = getString(R.string.password_cannot_be_empty)
            } else {
                archivePassword = entered
                passwordPromptedForUpdate = true
                dialog.dismiss()
                onReady()
            }
        }
    }

    private fun startAddFiles(files: List<File>, updateMode: SevenZUpdateMode) {
        viewLifecycleOwner.lifecycleScope.launch {
            val loadingDialog = MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
                .setMessage(getString(R.string.please_wait))
                .setCancelable(false)
                .create()
            loadingDialog.show()

            try {
                binding.progressBar.visibility = View.VISIBLE
                val filePairs = withContext(Dispatchers.IO) {
                    files.map { it.absolutePath to (if (currentPath.isEmpty()) it.name else "$currentPath/${it.name}") }
                }
                val jobId = withContext(Dispatchers.IO) {
                    fileOperationsDao.addFilePairsForJob(filePairs)
                }

                if (!isAdded) return@launch

                val intent = Intent(requireContext(), Update7zService::class.java).apply {
                    putExtra(ServiceConstants.EXTRA_ARCHIVE_PATH, archivePath)
                    putExtra(ServiceConstants.EXTRA_ITEMS_TO_ADD_JOB_ID, jobId)
                    putExtra(ServiceConstants.EXTRA_UPDATE_MODE, updateMode.name)
                    archivePassword?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                }
                if (!com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(requireContext(), intent)) {
                    binding.progressBar.visibility = View.GONE
                }
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(requireContext(), R.string.general_error_msg, Toast.LENGTH_SHORT).show()
                binding.progressBar.visibility = View.GONE
            } finally {
                loadingDialog.dismiss()
            }
        }
    }

    private fun showBottomSheetOptions(items: List<ArchiveItem>) {
        if (items.isEmpty()) return
        val binding = BottomSheetOptionBinding.inflate(layoutInflater)
        val bottomSheetDialog = BottomSheetDialog(requireContext())
        bottomSheetDialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        bottomSheetDialog.setContentView(binding.root)

        val totalSize = items.sumOf { it.size }
        val fileSizeText = bytesToString(totalSize)
        binding.fileSize.text = fileSizeText

        val dateFormat = java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.DEFAULT,
            java.text.DateFormat.SHORT,
            java.util.Locale.getDefault()
        )

        if (items.size == 1) {
            val item = items.first()
            binding.fileName.text = item.path.removeSuffix("/").substringAfterLast('/')
            binding.fileDate.text = item.lastModified?.let { dateFormat.format(it) } ?: ""
            val itemName = item.path.removeSuffix("/").substringAfterLast('/')
            FileIconHelper.bindFileIcon(
                cardView = binding.cardView,
                fileIcon = binding.fileIcon,
                fileExtension = binding.fileExtension,
                name = itemName,
                isDirectory = item.isDirectory,
                file = null
            )
            binding.btnExtract.text = getString(R.string.extract)
        } else {
            val countLabel = if (items.size == 1) getString(R.string.item) else getString(R.string.items)
            binding.fileName.text = getString(R.string.selection_status_format, items.size, countLabel, fileSizeText)
            binding.fileDate.text = ""
            val containerColor = resolveThemeColor(com.google.android.material.R.attr.colorPrimaryContainer)
            val onContainerColor = resolveThemeColor(com.google.android.material.R.attr.colorOnPrimaryContainer)
            binding.cardView.setCardBackgroundColor(containerColor)
            binding.fileIcon.setImageResource(R.drawable.ic_unarchive)
            binding.fileIcon.imageTintList = ColorStateList.valueOf(onContainerColor)
            binding.fileIcon.visibility = View.VISIBLE
            binding.fileExtension.visibility = View.GONE
            binding.btnExtract.text = getString(R.string.extract_selected)
        }

        binding.btnPreviewArchive.visibility = View.GONE
        binding.actionButtonsRow.visibility = View.GONE
        binding.btnShare.visibility = View.GONE
        binding.btnOpenWith.visibility = View.GONE
        binding.btnFileInfo.visibility = View.GONE
        binding.btnRename.visibility = View.GONE
        binding.btnDelete.visibility = View.GONE
        binding.lowStorageWarning.visibility = View.GONE

        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
        val extractPath = sharedPreferences.getString(BroadcastConstants.PREFERENCE_EXTRACT_DIR_PATH, null)
        val defaultPath = if (!extractPath.isNullOrEmpty()) {
            if (File(extractPath).isAbsolute) {
                extractPath
            } else {
                File(android.os.Environment.getExternalStorageDirectory(), extractPath).absolutePath
            }
        } else {
            archivePath?.let { File(it).parent } ?: android.os.Environment.getExternalStorageDirectory().absolutePath
        }

        binding.outputPathInput.setText(defaultPath)
        binding.outputPathDisplay.text = PathUtils.formatPath(defaultPath, requireContext())

        activeOutputPathSetter = { path ->
            binding.outputPathInput.setText(path)
            binding.outputPathDisplay.text = PathUtils.formatPath(path, requireContext())
        }
        bottomSheetDialog.setOnDismissListener {
            activeOutputPathSetter = null
        }

        binding.outputPathLayout.setEndIconOnClickListener {
            PathPickerFragment.newInstance("sevenzip_output_path_picker")
                .show(parentFragmentManager, "path_picker")
        }
        
        binding.outputPathInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val path = s.toString()
                binding.outputPathDisplay.text = PathUtils.formatPath(path, requireContext())
            }
        })

        binding.btnExtract.setOnClickListener {
            val destinationPath = binding.outputPathInput.text.toString()
            val hasEncrypted = items.any { item ->
                item.isEncrypted || (item.isDirectory && cachedEntries.any {
                    it.isEncrypted && it.path.startsWith("${item.path.removeSuffix("/")}/")
                })
            }
            if (hasEncrypted && archivePassword.isNullOrEmpty()) {
                showPasswordInputDialog(items, destinationPath)
            } else {
                startExtractionService(items, archivePassword, destinationPath)
            }
            bottomSheetDialog.dismiss()
            actionMode?.finish()
        }

        bottomSheetDialog.show()
    }

    private fun showPasswordInputDialog(items: List<ArchiveItem>, destinationPath: String) {
        val binding = PasswordInputDialogBinding.inflate(layoutInflater)

        MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(binding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = binding.passwordInput.text.toString()
                startExtractionService(items, password.ifBlank { null }, destinationPath)
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                startExtractionService(items, null, destinationPath)
            }
            .show()
    }

    private fun startExtractionService(items: List<ArchiveItem>, password: String?, destinationPath: String) {
        val path = archivePath ?: return
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.EXTRACTION, File(path).name, destinationPath) ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            var serviceStarted = false
            try {
                val jobId = withContext(Dispatchers.IO) {
                    fileOperationsDao.addFilesForJob(listOf(path))
                }

                if (!isAdded) return@launch

                val itemsToExtract = ArrayList<String>()
                items.forEach { itemsToExtract.add(it.path) }

                val createSubfolder = PreferenceManager.getDefaultSharedPreferences(requireContext())
                    .getBoolean(BroadcastConstants.PREFERENCE_EXTRACT_CREATE_SUBFOLDER, true)
                val intent = Intent(requireContext(), ExtractArchiveService::class.java).apply {
                    putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                    password?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                    putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, destinationPath)
                    putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, createSubfolder)
                    putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
                    putStringArrayListExtra(ServiceConstants.EXTRA_ITEMS_TO_EXTRACT, itemsToExtract)
                }
                serviceStarted = com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(requireContext(), intent)
            } finally {
                if (!serviceStarted) {
                    OngoingTaskManager.clearTask()
                }
            }
        }
    }

    private fun resolveThemeColor(attr: Int): Int {
        val typedValue = TypedValue()
        requireContext().theme.resolveAttribute(attr, typedValue, true)
        return if (typedValue.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
            typedValue.data
        } else {
            ContextCompat.getColor(requireContext(), typedValue.resourceId)
        }
    }

    private fun bytesToString(bytes: Long): String {
        val kilobyte = 1024
        val megabyte = kilobyte * 1024
        val gigabyte = megabyte * 1024

        return when {
            bytes < kilobyte -> "$bytes B"
            bytes < megabyte -> String.format(java.util.Locale.US, "%.2f KB", bytes.toFloat() / kilobyte)
            bytes < gigabyte -> String.format(java.util.Locale.US, "%.2f MB", bytes.toFloat() / megabyte)
            else -> String.format(java.util.Locale.US, "%.2f GB", bytes.toFloat() / gigabyte)
        }
    }

    private fun handleBackNavigation() {
        if (binding.searchArchiveInput.text?.isNotEmpty() == true) {
            binding.searchArchiveInput.text?.clear()
            val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(binding.searchArchiveInput.windowToken, 0)
            return
        }
        if (currentPath.isNotEmpty()) {
            currentPath = currentPath.substringBeforeLast('/', "")
            loadArchiveItems(currentPath)
        } else {
            parentFragmentManager.popBackStack()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        actionMode?.finish()
        val activity = activity as? AppCompatActivity
        activity?.findViewById<View>(R.id.tabLayout)?.visibility = View.VISIBLE
        activity?.supportActionBar?.setDisplayHomeAsUpEnabled(false)
        activity?.supportActionBar?.title = getString(R.string.app_name)
        _binding?.recyclerView?.adapter = null
        _binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        closeArchive()
    }

    companion object {
        private const val ARG_ARCHIVE_PATH = "archive_path"

        @JvmStatic
        fun newInstance(archivePath: String) =
            SevenZipFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_ARCHIVE_PATH, archivePath)
                }
            }
    }
}