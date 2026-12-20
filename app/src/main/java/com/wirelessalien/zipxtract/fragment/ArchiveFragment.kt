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


import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.icu.text.DateFormat
import android.media.MediaScannerConnection
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.flowWithLifecycle
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import com.wirelessalien.zipxtract.activity.MainActivity
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.transition.MaterialSharedAxis
import com.wirelessalien.zipxtract.BuildConfig
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.helper.FileIconHelper
import com.wirelessalien.zipxtract.adapter.FileAdapter
import com.wirelessalien.zipxtract.constant.BroadcastConstants
import com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_EXTRACT_DIR_PATH
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.DeletionSafetyHelper
import com.wirelessalien.zipxtract.helper.HapticHelper
import com.wirelessalien.zipxtract.helper.OngoingTaskManager
import com.wirelessalien.zipxtract.helper.TaskType
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.RenameDialogHelper
import com.wirelessalien.zipxtract.constant.ServiceConstants.EXTRA_DESTINATION_PATH
import com.wirelessalien.zipxtract.constant.ServiceConstants.EXTRA_JOB_ID
import com.wirelessalien.zipxtract.constant.ServiceConstants.EXTRA_PASSWORD_TOKEN
import com.wirelessalien.zipxtract.constant.ServiceConstants.EXTRA_TASK_ID
import com.wirelessalien.zipxtract.databinding.BottomSheetOptionBinding
import com.wirelessalien.zipxtract.databinding.DialogFileInfoBinding
import com.wirelessalien.zipxtract.databinding.FragmentArchiveBinding
import com.wirelessalien.zipxtract.databinding.PasswordInputDialogBinding
import com.wirelessalien.zipxtract.databinding.ProgressDialogExtractBinding
import com.wirelessalien.zipxtract.helper.ChecksumUtils
import com.wirelessalien.zipxtract.helper.EncryptionCheckHelper
import com.wirelessalien.zipxtract.helper.ExtractionProgressDialogController
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import com.wirelessalien.zipxtract.helper.PathUtils
import com.wirelessalien.zipxtract.helper.Searchable
import com.wirelessalien.zipxtract.helper.StorageHelper
import com.wirelessalien.zipxtract.helper.ZipLimitOverrideHelper
import com.wirelessalien.zipxtract.model.FileItem
import com.wirelessalien.zipxtract.service.DeleteFilesService
import com.wirelessalien.zipxtract.service.ExtractArchiveService
import com.wirelessalien.zipxtract.service.ExtractCsArchiveService
import com.wirelessalien.zipxtract.service.ExtractMultipart7zService
import com.wirelessalien.zipxtract.service.ExtractMultipartZipService
import com.wirelessalien.zipxtract.service.ExtractRarService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date
import java.util.Locale

class ArchiveFragment : Fragment(), FileAdapter.OnItemClickListener, Searchable {

    private var _binding: FragmentArchiveBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: FileAdapter
    private val archiveExtensions = listOf(
        "rar",
        "r00",
        "001",
        "7z",
        "7z.001",
        "zip",
        "tar",
        "tgz",
        "tbz2",
        "txz",
        "gz",
        "bz2",
        "xz",
        "zst",
        "zstd",
        "lz4",
        "lzma",
        "sz",
        "iso",
        "cab"
    )
    private lateinit var eProgressDialogController: ExtractionProgressDialogController
    private val extractionProgressViewModel: com.wirelessalien.zipxtract.viewmodel.ExtractionProgressViewModel by activityViewModels()
    private var searchJob: Job? = null

    enum class SortBy {
        SORT_BY_NAME, SORT_BY_SIZE, SORT_BY_MODIFIED, SORT_BY_EXTENSION
    }

    private var isSearchActive: Boolean = false
    private lateinit var fileOperationsDao: FileOperationsDao

    private var sortBy: SortBy = SortBy.SORT_BY_NAME
    private var sortAscending: Boolean = true
    private lateinit var sharedPreferences: SharedPreferences
    private var currentQuery: String? = null
    private var currentFilterType: String? = null
    private var activeOutputPathSetter: ((String) -> Unit)? = null

    override fun onSearch(query: String, filterType: String?, isExitingSearch: Boolean) {
        searchFiles(query, filterType, isExitingSearch)
    }

    override fun getCurrentSearchQuery(): String? {
        return if (isSearchActive) currentQuery else null
    }

    private fun navigateToParentDir(parentDir: File) {
        val fragment = MainFragment().apply {
            arguments = Bundle().apply {
                putString(MainFragment.ARG_DIRECTORY_PATH, parentDir.absolutePath)
            }
        }
        if (!isAdded || parentFragmentManager.isStateSaved) return
        parentFragmentManager.beginTransaction()
            .replace(R.id.container, fragment)
            .commit()
        parentFragmentManager.executePendingTransactions()
        val mainActivity = activity as? MainActivity
        mainActivity?.selectTab(0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterTransition = MaterialSharedAxis(MaterialSharedAxis.Z, false)
        exitTransition = MaterialSharedAxis(MaterialSharedAxis.Z, true)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentArchiveBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        fileOperationsDao = FileOperationsDao(requireContext())
        parentFragmentManager.setFragmentResultListener("archive_output_path_picker", viewLifecycleOwner) { _, bundle ->
            val path = bundle.getString(PathPickerFragment.RESULT_PATH) ?: return@setFragmentResultListener
            activeOutputPathSetter?.invoke(path)
        }
        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
        sortBy = SortBy.valueOf(
            sharedPreferences.getString("sortBy", SortBy.SORT_BY_NAME.name)
                ?: SortBy.SORT_BY_NAME.name
        )
        sortAscending = sharedPreferences.getBoolean("sortAscending", true)

        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        adapter = FileAdapter(requireContext(), null, ArrayList())
        adapter.setOnItemClickListener(this)
        binding.recyclerView.adapter = adapter

        ViewCompat.setOnApplyWindowInsetsListener(binding.recyclerView) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(bottom = insets.bottom)
            windowInsets
        }

        extractProgressDialog()

        viewLifecycleOwner.lifecycleScope.launch {  
            EventBus.events  
                .flowWithLifecycle(viewLifecycleOwner.lifecycle, androidx.lifecycle.Lifecycle.State.STARTED)  
                .collect { event ->
                if (!isAdded) return@collect
                when (event) {
                    is AppEvent.ExtractionComplete -> {
                        HapticHelper.performConfirm(binding.root)
                        binding.linearProgressBar.visibility = View.GONE
                        eProgressDialogController.dismiss()
                        val dirPath = event.dirPath

                        if (dirPath.isNotEmpty()) {
                            Snackbar.make(
                                binding.root,
                                getString(R.string.open_folder),
                                Snackbar.LENGTH_LONG
                            )
                                .setAction(getString(R.string.ok)) {
                                    navigateToParentDir(File(dirPath))
                                }
                                .show()
                        } else {
                            Toast.makeText(
                                requireContext(),
                                getString(R.string.extraction_success),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    is AppEvent.ExtractionError -> {
                        binding.linearProgressBar.visibility = View.GONE
                        eProgressDialogController.dismiss()
                        Toast.makeText(requireContext(), event.errorMessage, Toast.LENGTH_SHORT).show()
                    }
                    is AppEvent.ExtractionCancelled -> {
                        binding.linearProgressBar.visibility = View.GONE
                        eProgressDialogController.dismiss()
                    }
                    is AppEvent.ExtractionLimitExceeded -> {
                        binding.linearProgressBar.visibility = View.GONE
                        eProgressDialogController.dismiss()
                        ZipLimitOverrideHelper.showOverrideDialog(
                            context = requireContext(),
                            fileOperationsDao = fileOperationsDao,
                            event = event,
                            onRetryStarted = {
                                eProgressDialogController.showNew(getString(R.string.extracting_progress, 0))
                            }
                        )
                    }
                    is AppEvent.ExtractionProgress -> {
                        val progress = event.progress
                        updateProgressBar(progress)
                        eProgressDialogController.updateProgress(progress, event.currentFile)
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
        viewLifecycleOwner.lifecycleScope.launch {
            loadArchiveFiles(null)
        }

        binding.swipeRefreshLayout.setOnRefreshListener {
            scanStorageAndLoadFiles()
        }
    }


    private suspend fun loadArchiveFiles(extension: String?, showShimmer: Boolean = true) {
        binding.emptySearchText.visibility = View.GONE
        if (showShimmer) {
            binding.shimmerViewContainer.startShimmer()
            binding.shimmerViewContainer.visibility = View.VISIBLE
            binding.recyclerView.visibility = View.GONE
        }

        val archiveFiles = withContext(Dispatchers.IO) {
            getArchiveFiles(null, extension)
        }
        adapter.updateFilesAndFilter(archiveFiles)

        if (showShimmer) {
            binding.shimmerViewContainer.stopShimmer()
            binding.shimmerViewContainer.visibility = View.GONE
        }
        val isEmpty = archiveFiles.isEmpty()
        binding.emptySearchText.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.recyclerView.visibility = if (isEmpty) View.GONE else View.VISIBLE
    }

    private fun searchFiles(query: String?, filterType: String? = null, isExitingSearch: Boolean = false) {
        binding.emptySearchText.visibility = View.GONE
        isSearchActive = !query.isNullOrEmpty()
        currentQuery = query
        currentFilterType = filterType

        if (query.isNullOrEmpty()) {
            isSearchActive = false
            updateAdapterWithFullList()
            return
        }

        binding.shimmerViewContainer.startShimmer()
        binding.shimmerViewContainer.visibility = View.VISIBLE
        binding.recyclerView.visibility = View.GONE

        adapter.updateFilesAndFilter(ArrayList())

        searchJob?.cancel()

        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            searchAllFiles(query, filterType)
                .flowOn(Dispatchers.IO)
                .catch { e ->
                    withContext(Dispatchers.Main) {
                        binding.shimmerViewContainer.stopShimmer()
                        binding.shimmerViewContainer.visibility = View.GONE
                        Toast.makeText(requireContext(), e.message, Toast.LENGTH_SHORT).show()
                    }
                }
                .collect { files ->
                    withContext(Dispatchers.Main) {
                        adapter.updateFilesAndFilter(ArrayList(files))
                        binding.shimmerViewContainer.stopShimmer()
                        binding.shimmerViewContainer.visibility = View.GONE
                        if (files.isEmpty()) {
                            binding.recyclerView.visibility = View.GONE
                            binding.emptySearchText.visibility = View.VISIBLE
                        } else {
                            binding.recyclerView.visibility = View.VISIBLE
                            binding.emptySearchText.visibility = View.GONE
                        }
                    }
                }
        }
    }

    private fun searchAllFiles(query: String?, filterType: String?): Flow<List<FileItem>> = flow {
        val results = when (filterType) {
            null, "All", "Archive" -> getArchiveFiles(query, null)
            else -> emptyList()
        }
        emit(results)
    }

    private fun getArchiveFiles(query: String? = null, extension: String? = null): ArrayList<FileItem> {
        val archiveFiles = ArrayList<FileItem>()
        val showHiddenFiles = sharedPreferences.getBoolean("show_hidden_files", false)
        val uri = MediaStore.Files.getContentUri("external")
        val context = requireContext()
        val projection = arrayOf(
            MediaStore.Files.FileColumns.DATA,
        )

        val selectionParts = mutableListOf<String>()
        val selectionArgs = mutableListOf<String>()

        if (extension != null) {
            selectionParts.add("${MediaStore.Files.FileColumns.DATA} LIKE ?")
            selectionArgs.add("%.$extension")
        } else {
            val extensionSelection = archiveExtensions.joinToString(" OR ") {
                "${MediaStore.Files.FileColumns.DATA} LIKE ?"
            }
            selectionParts.add("($extensionSelection)")
            selectionArgs.addAll(archiveExtensions.map { "%.$it" })
        }

        if (!query.isNullOrBlank()) {
            selectionParts.add("${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?")
            selectionArgs.add("%$query%")
        }

        val finalSelection = selectionParts.joinToString(" AND ")
        val finalSelectionArgs = selectionArgs.toTypedArray()

        val sortOrderColumn = when (sortBy) {
            SortBy.SORT_BY_NAME -> MediaStore.Files.FileColumns.DISPLAY_NAME
            SortBy.SORT_BY_SIZE -> MediaStore.Files.FileColumns.SIZE
            SortBy.SORT_BY_MODIFIED -> MediaStore.Files.FileColumns.DATE_MODIFIED
            SortBy.SORT_BY_EXTENSION -> MediaStore.Files.FileColumns.DISPLAY_NAME // Fallback for extension sort
        }
        val sortDirection = if (sortAscending) "ASC" else "DESC"
        val sortOrder = "$sortOrderColumn $sortDirection"

        try {
            context.contentResolver.query(
                uri,
                projection,
                finalSelection,
                finalSelectionArgs,
                sortOrder
            )?.use { cursor ->
                val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
                while (cursor.moveToNext()) {
                    val path = cursor.getString(dataColumn)

                    if (path != null && StorageHelper.isAndroidDataDir(path, context)) {
                        continue
                    }

                    if (path != null) {
                        val file = File(path)

                        if (!showHiddenFiles && file.name.startsWith(".")) continue

                        if (file.isFile && archiveExtensions.contains(file.extension.lowercase())) {
                            archiveFiles.add(FileItem.fromFile(file))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        if (sortBy == SortBy.SORT_BY_EXTENSION) {
            if (sortAscending) {
                archiveFiles.sortBy { it.file.extension }
            } else {
                archiveFiles.sortByDescending { it.file.extension }
            }
        }

        return archiveFiles
    }

    private fun scanStorageAndLoadFiles() {
        if (!isAdded) return

        binding.emptySearchText.visibility = View.GONE
        binding.shimmerViewContainer.startShimmer()
        binding.shimmerViewContainer.visibility = View.VISIBLE
        binding.recyclerView.visibility = View.GONE

        val externalStoragePath =
            Environment.getExternalStorageDirectory().absolutePath

        MediaScannerConnection.scanFile(
            context, arrayOf(externalStoragePath), null
        ) { _, _ ->

            activity?.runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread

                viewLifecycleOwner.lifecycleScope.launch {
                    if (!isAdded) return@launch

                    loadArchiveFiles(null, false)

                    val b = _binding ?: return@launch
                    b.shimmerViewContainer.stopShimmer()
                    b.shimmerViewContainer.visibility = View.GONE
                    b.swipeRefreshLayout.isRefreshing = false
                }
            }
        }
    }


    fun updateAdapterWithFullList() {
        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
        sortBy = SortBy.valueOf(
            sharedPreferences.getString("sortBy", SortBy.SORT_BY_NAME.name)
                ?: SortBy.SORT_BY_NAME.name
        )
        sortAscending = sharedPreferences.getBoolean("sortAscending", true)

        if (!isSearchActive) {
            viewLifecycleOwner.lifecycleScope.launch {
                loadArchiveFiles(null)
            }
        } else {
            searchFiles(currentQuery, currentFilterType)
        }
    }

    private fun extractProgressDialog() {
        eProgressDialogController = ExtractionProgressDialogController(
            context = requireContext(),
            layoutInflater = layoutInflater,
            onCancel = {
                cancelAllServices()
                eProgressDialogController.dismiss()
            },
            state = extractionProgressViewModel
        )
        if (OngoingTaskManager.isTaskRunning) {
            eProgressDialogController.restoreIfVisible()
        }
    }

    private fun showExtractionProgressDialog() {
        eProgressDialogController.showNew()
    }

    private fun cancelAllServices() {
        val intent = Intent(BroadcastConstants.ACTION_CANCEL_OPERATION)
        intent.setPackage(requireContext().packageName)
        requireContext().sendBroadcast(intent)
    }

    private fun updateProgressBar(progress: Int) {
        binding.linearProgressBar.progress = progress
        if (progress == 100) {
            binding.linearProgressBar.visibility = View.GONE
        } else {
            binding.linearProgressBar.visibility = View.VISIBLE
        }
    }

    override fun onItemClick(file: File, filePath: String) {
        if (!file.exists()) {
            Toast.makeText(requireContext(), getString(R.string.file_does_not_exist), Toast.LENGTH_SHORT).show()
            updateAdapterWithFullList()
            return
        }
        showBottomSheetOptions(filePath, file)
    }

    @SuppressLint("InflateParams")
    private fun showBottomSheetOptions(filePaths: String, file: File) {
        val binding = BottomSheetOptionBinding.inflate(layoutInflater)
        val bottomSheetDialog = BottomSheetDialog(requireContext())
        bottomSheetDialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        bottomSheetDialog.setContentView(binding.root)

        val buttons = listOf(binding.btnExtract)

        val defaultColor = binding.btnExtract.backgroundTintList
        val defaultTextColor = binding.btnExtract.textColors

        checkStorageForExtraction(
            binding.lowStorageWarning,
            file.parent ?: Environment.getExternalStorageDirectory().absolutePath,
            file.length(),
            buttons,
            defaultColor,
            defaultTextColor
        )

        var storageCheckJob: Job? = null
        binding.outputPathInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val path = s.toString()
                binding.outputPathDisplay.text = PathUtils.formatPath(path, requireContext())

                storageCheckJob?.cancel()
                storageCheckJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(1000)
                    checkStorageForExtraction(
                        binding.lowStorageWarning,
                        path,
                        file.length(),
                        buttons,
                        defaultColor,
                        defaultTextColor
                    )
                }
            }
        })

        binding.fileName.text = file.name

        val extractPath = sharedPreferences.getString(PREFERENCE_EXTRACT_DIR_PATH, null)
        val defaultPath = if (!extractPath.isNullOrEmpty()) {
            if (File(extractPath).isAbsolute) {
                extractPath
            } else {
                File(Environment.getExternalStorageDirectory(), extractPath).absolutePath
            }
        } else {
            file.parent ?: Environment.getExternalStorageDirectory().absolutePath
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
            PathPickerFragment.newInstance("archive_output_path_picker")
                .show(parentFragmentManager, "path_picker")
        }

        FileIconHelper.bindFileIcon(
            cardView = binding.cardView,
            fileIcon = binding.fileIcon,
            fileExtension = binding.fileExtension,
            name = file.name,
            isDirectory = false,
            file = file
        )

        binding.fileSize.text = bytesToString(file.length())

        val dateFormat = DateFormat.getDateTimeInstance(
            DateFormat.DEFAULT,
            DateFormat.SHORT,
            Locale.getDefault()
        )
        binding.fileDate.text = dateFormat.format(Date(file.lastModified()))

        binding.switchCreateSubfolder.isChecked = sharedPreferences.getBoolean(
            BroadcastConstants.PREFERENCE_EXTRACT_CREATE_SUBFOLDER,
            true
        )
        binding.btnCreateSubfolderInfo.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
                .setTitle(R.string.create_subfolder_info_title)
                .setMessage(R.string.create_subfolder_info_message)
                .setPositiveButton(R.string.ok, null)
                .show()
        }

        binding.btnExtract.setOnClickListener {
            val fileExtension = file.name.split('.').takeLast(2).joinToString(".").lowercase()
            val supportedExtensions = listOf("tar.bz2", "tar.gz", "tar.lz4", "tar.lzma", "tar.sz", "tar.xz", "tar.zstd", "tar.zst")
            val destinationPath = binding.outputPathInput.text.toString()
            val createSubfolder = binding.switchCreateSubfolder.isChecked

            if (supportedExtensions.any { fileExtension.endsWith(it) }) {
                startExtractionCsService(filePaths, destinationPath, createSubfolder)
                bottomSheetDialog.dismiss()
            } else {
                if (file.extension.lowercase() == "tar") {
                    startExtractionService(filePaths, null, destinationPath, createSubfolder)
                    bottomSheetDialog.dismiss()
                } else {
                    val loadingDialog = MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
                        .setMessage(getString(R.string.please_wait))
                        .setCancelable(false)
                        .create()
                    loadingDialog.show()

                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            val isMultipartZip = MultipartArchiveHelper.isMultipartZip(file)
                            val isMultipart7z = MultipartArchiveHelper.isMultipart7z(file)
                            val isMultipartRar = MultipartArchiveHelper.isMultipartRar(file)

                            val isEncrypted = EncryptionCheckHelper.isEncrypted(file)
                            withContext(Dispatchers.Main) {
                                if (isMultipartZip) {
                                    if (isEncrypted) showPasswordInputMultiZipDialog(filePaths, destinationPath, createSubfolder)
                                    else startMultiZipExtractionService(filePaths, null, destinationPath, createSubfolder)
                                } else if (isMultipart7z) {
                                    if (isEncrypted) showPasswordInputMulti7zDialog(filePaths, destinationPath, createSubfolder)
                                    else startMulti7zExtractionService(filePaths, null, destinationPath, createSubfolder)
                                } else if (isMultipartRar) {
                                    if (isEncrypted) showPasswordInputMultiRarDialog(filePaths, destinationPath, createSubfolder)
                                    else startRarExtractionService(filePaths, null, destinationPath, createSubfolder)
                                } else {
                                    if (file.extension.equals("rar", ignoreCase = true)) {
                                        if (isEncrypted) showPasswordInputMultiRarDialog(filePaths, destinationPath, createSubfolder)
                                        else startRarExtractionService(filePaths, null, destinationPath, createSubfolder)
                                    } else {
                                        if (isEncrypted) {
                                            showPasswordInputDialog(filePaths, destinationPath, createSubfolder)
                                        } else {
                                            startExtractionService(filePaths, null, destinationPath, createSubfolder)
                                        }
                                    }
                                }
                                bottomSheetDialog.dismiss()
                            }
                        } catch (e: Exception) {
                            e.printStackTrace()
                            withContext(Dispatchers.Main) {
                                Toast.makeText(requireContext(), R.string.general_error_msg, Toast.LENGTH_SHORT).show()
                            }
                        } finally {
                            withContext(Dispatchers.Main) {
                                loadingDialog.dismiss()
                            }
                        }
                    }
                }
            }
        }

        val previewExtensions = listOf("7z", "zip")

        if (file.extension.lowercase() in previewExtensions) {
            binding.btnPreviewArchive.visibility = View.VISIBLE
            binding.btnPreviewArchive.setOnClickListener {
                if (!isAdded || parentFragmentManager.isStateSaved) return@setOnClickListener
                val fragment = SevenZipFragment.newInstance(file.absolutePath)
                parentFragmentManager.beginTransaction()
                    .replace(R.id.container, fragment)
                    .addToBackStack(null)
                    .commit()
                bottomSheetDialog.dismiss()
            }
        }

        binding.btnFileInfo.setOnClickListener {
            showFileInfo(file)
            bottomSheetDialog.dismiss()
        }

        binding.btnShare.setOnClickListener {
            if (FileUtils.isInsideDataDir(requireContext(), file)) {
                Toast.makeText(requireContext(), getString(R.string.cannot_access_internal_path), Toast.LENGTH_SHORT).show()
                bottomSheetDialog.dismiss()
                return@setOnClickListener
            }
            val uri = try {
                FileProvider.getUriForFile(
                    requireContext().applicationContext,
                    "${BuildConfig.APPLICATION_ID}.provider",
                    file
                )
            } catch (_: IllegalArgumentException) {
                Toast.makeText(requireContext(), getString(R.string.general_error_msg), Toast.LENGTH_SHORT).show()
                bottomSheetDialog.dismiss()
                return@setOnClickListener
            }
            val mime: String = getMimeType(uri.toString())

            val intent = Intent(Intent.ACTION_SEND)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.type = mime
            intent.putExtra(Intent.EXTRA_STREAM, uri)

            startActivity(Intent.createChooser(intent, getString(R.string.share_file)))
            bottomSheetDialog.dismiss()
        }

        binding.btnOpenWith.setOnClickListener {
            if (FileUtils.isInsideDataDir(requireContext(), file)) {
                Toast.makeText(requireContext(), getString(R.string.cannot_access_internal_path), Toast.LENGTH_SHORT).show()
                bottomSheetDialog.dismiss()
                return@setOnClickListener
            }
            val uri = try {
                FileProvider.getUriForFile(
                    requireContext().applicationContext,
                    "${BuildConfig.APPLICATION_ID}.provider",
                    file
                )
            } catch (_: IllegalArgumentException) {
                Toast.makeText(requireContext(), getString(R.string.general_error_msg), Toast.LENGTH_SHORT).show()
                bottomSheetDialog.dismiss()
                return@setOnClickListener
            }
            val mime: String = getMimeType(uri.toString())

            // Open file with user selected app
            val intent = Intent(Intent.ACTION_VIEW)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.setDataAndType(uri, mime)

            startActivity(Intent.createChooser(intent, getString(R.string.open_with)))
            bottomSheetDialog.dismiss()
        }

        binding.btnRename.setOnClickListener {
            bottomSheetDialog.dismiss()
            RenameDialogHelper.showSingleRenameDialog(
                requireContext(),
                viewLifecycleOwner.lifecycleScope,
                file
            ) { newFile ->
                if (isSearchActive) {
                    val query = currentQuery.orEmpty()
                    val updatedList = adapter.files.mapNotNull { item ->
                        if (item.file == file) {
                            if (newFile.name.contains(query, ignoreCase = true) &&
                                archiveExtensions.any { newFile.name.endsWith(".$it", ignoreCase = true) }
                            ) {
                                FileItem.fromFile(newFile)
                            } else {
                                null
                            }
                        } else {
                            item
                        }
                    }
                    adapter.updateFilesAndFilter(updatedList)
                } else {
                    updateAdapterWithFullList()
                }
            }
        }

        binding.btnDelete.setOnClickListener {
            DeletionSafetyHelper.showDeleteConfirmationSheet(requireContext(), listOf(file)) {
                val appContext = requireContext().applicationContext
                val filesToDelete = arrayListOf(file.absolutePath)
                viewLifecycleOwner.lifecycleScope.launch {
                    val jobId = withContext(Dispatchers.IO) {
                        fileOperationsDao.addFilesForJob(filesToDelete)
                    }
                    if (!isAdded) return@launch
                    val intent = Intent(appContext, DeleteFilesService::class.java).apply {
                        putExtra(EXTRA_JOB_ID, jobId)
                    }
                    if (com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(requireContext(), intent)) {
                        val fileItem = adapter.files.find { it.file == file }
                        fileItem?.let {
                            adapter.removeFileItem(it)
                        }
                        HapticHelper.performConfirm(binding.root)
                    }
                }
                bottomSheetDialog.dismiss()
            }
        }

        bottomSheetDialog.show()
    }

    private fun getMimeType(url: String): String {
        val ext = MimeTypeMap.getFileExtensionFromUrl(url)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "text/plain"
    }

    private fun showPasswordInputDialog(file: String, destinationPath: String?, createSubfolder: Boolean = true) {
        val binding = PasswordInputDialogBinding.inflate(layoutInflater)

        MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(binding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = binding.passwordInput.text.toString()
                startExtractionService(file, password.ifBlank { null }, destinationPath, createSubfolder)
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                startExtractionService(file, null, destinationPath, createSubfolder)
            }
            .show()
    }

    private fun showPasswordInputMultiRarDialog(file: String, destinationPath: String?, createSubfolder: Boolean = true) {
        val binding = PasswordInputDialogBinding.inflate(layoutInflater)

        MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(binding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = binding.passwordInput.text.toString()
                startRarExtractionService(file, password.ifBlank { null }, destinationPath, createSubfolder)
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                startRarExtractionService(file, null, destinationPath, createSubfolder)
            }
            .show()
    }

    private fun showPasswordInputMulti7zDialog(file: String, destinationPath: String?, createSubfolder: Boolean = true) {
        val binding = PasswordInputDialogBinding.inflate(layoutInflater)

        MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(binding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = binding.passwordInput.text.toString()
                startMulti7zExtractionService(file, password.ifBlank { null }, destinationPath, createSubfolder)
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                startMulti7zExtractionService(file, null, destinationPath, createSubfolder)
            }
            .show()
    }

    private fun showPasswordInputMultiZipDialog(file: String, destinationPath: String?, createSubfolder: Boolean = true) {
        val binding = PasswordInputDialogBinding.inflate(layoutInflater)

        MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(binding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = binding.passwordInput.text.toString()
                startMultiZipExtractionService(file, password.ifBlank { null }, destinationPath, createSubfolder)
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                startMultiZipExtractionService(file, null, destinationPath, createSubfolder)
            }
            .show()
    }

    private fun launchExtractionService(
        serviceClass: Class<*>,
        file: String,
        password: String?,
        destinationPath: String?,
        createSubfolder: Boolean,
        includePassword: Boolean
    ) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.EXTRACTION, File(file).name, destinationPath) ?: return
        showExtractionProgressDialog()
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            var started = false
            try {
                val jobId = withContext(Dispatchers.IO) {
                    fileOperationsDao.addFilesForJob(listOf(file))
                }
                if (!isAdded) return@launch
                val intent = Intent(appContext, serviceClass).apply {
                    putExtra(EXTRA_JOB_ID, jobId)
                    if (includePassword) {
                        password?.takeIf { it.isNotEmpty() }?.let { putExtra(EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                    }
                    putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                    putExtra(com.wirelessalien.zipxtract.constant.ServiceConstants.EXTRA_CREATE_SUBFOLDER, createSubfolder)
                    putExtra(EXTRA_TASK_ID, taskId)
                }
                started = com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(requireContext(), intent)
            } finally {
                if (!started) {
                    if (::eProgressDialogController.isInitialized) {
                        eProgressDialogController.dismiss()
                    }
                    OngoingTaskManager.clearTask()
                }
            }
        }
    }

    private fun startExtractionService(file: String, password: String?, destinationPath: String?, createSubfolder: Boolean = true) {
        launchExtractionService(ExtractArchiveService::class.java, file, password, destinationPath, createSubfolder, includePassword = true)
    }

    private fun startExtractionCsService(file: String, destinationPath: String?, createSubfolder: Boolean = true) {
        launchExtractionService(ExtractCsArchiveService::class.java, file, null, destinationPath, createSubfolder, includePassword = false)
    }

    private fun startRarExtractionService(file: String, password: String?, destinationPath: String?, createSubfolder: Boolean = true) {
        launchExtractionService(ExtractRarService::class.java, file, password, destinationPath, createSubfolder, includePassword = true)
    }

    private fun startMulti7zExtractionService(file: String, password: String?, destinationPath: String?, createSubfolder: Boolean = true) {
        launchExtractionService(ExtractMultipart7zService::class.java, file, password, destinationPath, createSubfolder, includePassword = true)
    }

    private fun startMultiZipExtractionService(file: String, password: String?, destinationPath: String?, createSubfolder: Boolean = true) {
        launchExtractionService(ExtractMultipartZipService::class.java, file, password, destinationPath, createSubfolder, includePassword = true)
    }

    private fun showFileInfo(file: File) {
        val binding = DialogFileInfoBinding.inflate(LayoutInflater.from(requireContext()))
        val bottomSheetDialog = BottomSheetDialog(requireContext())
        bottomSheetDialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        bottomSheetDialog.setContentView(binding.root)

        binding.fileName.text = file.name
        binding.filePath.text = file.absolutePath
        val fileSizeText = bytesToString(file.length())
        binding.fileSize.text = fileSizeText
        val dateFormat = DateFormat.getDateTimeInstance(
            DateFormat.DEFAULT,
            DateFormat.SHORT,
            Locale.getDefault()
        )
        binding.lastModified.text = dateFormat.format(Date(file.lastModified()))

        val clipboardManager =
            requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        binding.fileName.setOnLongClickListener {
            val clip = ClipData.newPlainText("File Name", file.name)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(
                requireContext(),
                getString(R.string.copied_to_clipboard),
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        binding.btnCopyPath.setOnClickListener {
            val clip = ClipData.newPlainText("File Path", file.absolutePath)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(
                requireContext(),
                getString(R.string.copied_to_clipboard),
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.filePath.setOnLongClickListener {
            val clip = ClipData.newPlainText("File Path", file.absolutePath)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(
                requireContext(),
                getString(R.string.copied_to_clipboard),
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        binding.md5Checksum.setOnLongClickListener {
            val clip = ClipData.newPlainText("MD5", binding.md5Checksum.text)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(
                requireContext(),
                getString(R.string.copied_to_clipboard),
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        binding.sha1Checksum.setOnLongClickListener {
            val clip = ClipData.newPlainText("SHA1", binding.sha1Checksum.text)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(
                requireContext(),
                getString(R.string.copied_to_clipboard),
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        binding.sha256Checksum.setOnLongClickListener {
            val clip = ClipData.newPlainText("SHA256", binding.sha256Checksum.text)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(
                requireContext(),
                getString(R.string.copied_to_clipboard),
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        binding.okButton.setOnClickListener {
            bottomSheetDialog.dismiss()
        }

        val checksumJob = ChecksumUtils.calculateChecksums(file, binding, viewLifecycleOwner.lifecycleScope, requireContext())
        bottomSheetDialog.setOnDismissListener {
            checksumJob.cancel()
        }

        bottomSheetDialog.show()
    }

    private fun bytesToString(bytes: Long): String {
        val kilobyte = 1024
        val megabyte = kilobyte * 1024
        val gigabyte = megabyte * 1024

        return when {
            bytes < kilobyte -> "$bytes B"
            bytes < megabyte -> String.format(Locale.US, "%.2f KB", bytes.toFloat() / kilobyte)
            bytes < gigabyte -> String.format(Locale.US, "%.2f MB", bytes.toFloat() / megabyte)
            else -> String.format(Locale.US, "%.2f GB", bytes.toFloat() / gigabyte)
        }
    }

    private fun checkStorageForExtraction(
        warningTextView: TextView,
        path: String,
        requiredSize: Long,
        buttons: List<View>? = null,
        defaultColor: android.content.res.ColorStateList? = null,
        defaultTextColor: android.content.res.ColorStateList? = null
    ) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val stat = StatFs(path)
                val availableSize = stat.availableBytes
                val safeRequiredSize = (requiredSize * 1.1).toLong()

                if (availableSize < safeRequiredSize) {
                    val availableSizeStr = android.text.format.Formatter.formatFileSize(requireContext(), availableSize)
                    val requiredSizeStr = android.text.format.Formatter.formatFileSize(requireContext(), requiredSize)
                    val warningText = getString(R.string.low_storage_warning_dynamic, availableSizeStr, requiredSizeStr)
                    withContext(Dispatchers.Main) {
                        warningTextView.text = warningText
                        warningTextView.visibility = View.VISIBLE
                        val errorColor = MaterialColors.getColor(warningTextView, androidx.appcompat.R.attr.colorError)
                        val onErrorColor = MaterialColors.getColor(warningTextView, com.google.android.material.R.attr.colorOnError)
                        buttons?.forEach {
                            it.backgroundTintList = android.content.res.ColorStateList.valueOf(errorColor)
                            (it as? TextView)?.setTextColor(onErrorColor)
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        warningTextView.visibility = View.GONE
                        if (defaultColor != null) {
                            buttons?.forEach { it.backgroundTintList = defaultColor }
                        }
                        if (defaultTextColor != null) {
                            buttons?.forEach { (it as? TextView)?.setTextColor(defaultTextColor) }
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        searchJob?.cancel()
        if (::eProgressDialogController.isInitialized) {
            eProgressDialogController.dismissForLifecycle()
        }
        _binding?.recyclerView?.adapter = null
        _binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        searchJob?.cancel()
    }
}