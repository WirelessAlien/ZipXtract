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

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.icu.text.DateFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.FileObserver
import android.os.FileObserver.CREATE
import android.os.FileObserver.DELETE
import android.os.FileObserver.DELETE_SELF
import android.os.FileObserver.MODIFY
import android.os.FileObserver.MOVED_FROM
import android.os.FileObserver.MOVED_TO
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.flowWithLifecycle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ActionMode
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.FragmentTransaction
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.transition.MaterialSharedAxis
import com.wirelessalien.zipxtract.BuildConfig
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.activity.SettingsActivity
import com.wirelessalien.zipxtract.adapter.FileAdapter
import com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_ARCHIVE_DIR_PATH
import com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_EXTRACT_DIR_PATH
import com.wirelessalien.zipxtract.helper.AppEvent
import com.wirelessalien.zipxtract.helper.ConflictResolutionHelper
import com.wirelessalien.zipxtract.helper.DeletionSafetyHelper
import com.wirelessalien.zipxtract.helper.EventBus
import com.wirelessalien.zipxtract.helper.HapticHelper
import com.wirelessalien.zipxtract.helper.OngoingTask
import com.wirelessalien.zipxtract.helper.OngoingTaskManager
import com.wirelessalien.zipxtract.helper.TaskStatus
import com.wirelessalien.zipxtract.helper.TaskType
import com.wirelessalien.zipxtract.helper.ZipLimitOverrideHelper
import androidx.lifecycle.repeatOnLifecycle
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.constant.ServiceConstants.EXTRA_DESTINATION_PATH
import com.wirelessalien.zipxtract.databinding.BottomSheetCompressorArchiveBinding
import com.wirelessalien.zipxtract.databinding.BottomSheetOptionBinding
import com.wirelessalien.zipxtract.databinding.BottomSheetStorageSelectionBinding
import com.wirelessalien.zipxtract.databinding.DialogFileInfoBinding
import com.wirelessalien.zipxtract.databinding.FragmentMainBinding
import com.wirelessalien.zipxtract.databinding.ItemStorageSelectionBinding
import com.wirelessalien.zipxtract.databinding.LayoutPermissionRequestBinding
import com.wirelessalien.zipxtract.databinding.PasswordInputDialogBinding
import com.wirelessalien.zipxtract.databinding.ProgressDialogArchiveBinding
import com.wirelessalien.zipxtract.helper.ChecksumUtils
import com.wirelessalien.zipxtract.helper.EncryptionCheckHelper
import com.wirelessalien.zipxtract.helper.ExtractionProgressDialogController
import com.wirelessalien.zipxtract.helper.FileIconHelper
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.MimeTypeHelper
import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import com.wirelessalien.zipxtract.helper.PathUtils
import com.wirelessalien.zipxtract.helper.RenameDialogHelper
import com.wirelessalien.zipxtract.helper.Searchable
import com.wirelessalien.zipxtract.helper.StorageHelper
import com.wirelessalien.zipxtract.helper.SupportPromptDelegate
import com.wirelessalien.zipxtract.model.FileItem
import com.wirelessalien.zipxtract.service.Archive7zService
import com.wirelessalien.zipxtract.service.ArchiveSplitZipService
import com.wirelessalien.zipxtract.service.ArchiveTarService
import com.wirelessalien.zipxtract.service.ArchiveZipService
import com.wirelessalien.zipxtract.service.CompressCsArchiveService
import com.wirelessalien.zipxtract.service.CopyMoveService
import com.wirelessalien.zipxtract.service.DeleteFilesService
import com.wirelessalien.zipxtract.service.ExtractArchiveService
import com.wirelessalien.zipxtract.service.ExtractCsArchiveService
import com.wirelessalien.zipxtract.service.ExtractMultipart7zService
import com.wirelessalien.zipxtract.service.ExtractMultipartZipService
import com.wirelessalien.zipxtract.service.ExtractRarService
import com.wirelessalien.zipxtract.viewmodel.FileOperationViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.compressors.CompressorStreamFactory
import java.io.File
import java.nio.file.Files
import java.util.Date
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

class MainFragment : Fragment(), FileAdapter.OnItemClickListener, FileAdapter.OnFileLongClickListener, Searchable {

    enum class SortBy {
        SORT_BY_NAME, SORT_BY_SIZE, SORT_BY_MODIFIED, SORT_BY_EXTENSION
    }

    private lateinit var sharedPreferences: SharedPreferences
    private lateinit var adapter: FileAdapter
    private var isSearchActive: Boolean = false
    private var currentQuery: String? = null
    private var sortBy: SortBy = SortBy.SORT_BY_NAME
    private var sortAscending: Boolean = true
    private var currentPath: String? = null
    var actionMode: ActionMode? = null
    private val selectedFiles = mutableListOf<File>()
    private var fileObserver: FileObserver? = null
    private var isObserving: Boolean = false
    private var searchHandler: Handler? = Handler(Looper.getMainLooper())
    private lateinit var eProgressDialogController: ExtractionProgressDialogController
    private lateinit var aProgressDialog: AlertDialog
    private lateinit var aProgressText: TextView
    private val fileOperationViewModel: FileOperationViewModel by activityViewModels()
    private val extractionProgressViewModel: com.wirelessalien.zipxtract.viewmodel.ExtractionProgressViewModel by activityViewModels()
    private lateinit var aProgressBar: LinearProgressIndicator
    private var _binding: FragmentMainBinding? = null
    private val binding get() = _binding!!
    private var fileLoadingJob: Job? = null
    private var storageInfoJob: Job? = null
    private var searchJob: Job? = null
    private var actionModeTitleJob: Job? = null
    private lateinit var fileOperationsDao: FileOperationsDao

    private var isLowStorage: Boolean = false

    override fun onSearch(query: String, filterType: String?, isExitingSearch: Boolean) {
        searchFiles(query, filterType, isExitingSearch)
    }

    override fun getCurrentSearchQuery(): String? {
        return if (isSearchActive) currentQuery else null
    }

    private val pendingFileEvents = mutableListOf<Pair<Int, File>>()
    @Volatile
    private var processEventsJob: Job? = null
    private var pendingCopyMovePaths: ArrayList<String>? = null
    private var pendingIsCopyAction: Boolean = false
    private var activeOutputPathSetter: ((String) -> Unit)? = null

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            // Permission granted
        } else {
            // Permission denied
            Toast.makeText(requireContext(), getString(R.string.permission_denied), Toast.LENGTH_SHORT).show()
        }
    }

    private fun unselectAllFiles() {
        selectedFiles.clear()
        adapter.clearSelection()
        updateActionModeTitle()
        actionMode?.finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterTransition = MaterialSharedAxis(MaterialSharedAxis.Z, true)
        exitTransition = MaterialSharedAxis(MaterialSharedAxis.Z, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!NotificationManagerCompat.from(requireContext()).areNotificationsEnabled()) {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMainBinding.inflate(inflater, container, false)

        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
        val isDialogShown = sharedPreferences.getBoolean("isInfoDialogShown", false)

        if (!isDialogShown) {
            showInfoDialog()
        }
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
        sortBy = SortBy.valueOf(sharedPreferences.getString("sortBy", SortBy.SORT_BY_NAME.name) ?: SortBy.SORT_BY_NAME.name)
        sortAscending = sharedPreferences.getBoolean("sortAscending", true)

        if (savedInstanceState != null) {
            pendingCopyMovePaths = savedInstanceState.getStringArrayList("pending_copy_move_paths")
            pendingIsCopyAction = savedInstanceState.getBoolean("pending_is_copy_action", false)
            pendingArchiveType = savedInstanceState.getString("pending_archive_type")
        }

        parentFragmentManager.setFragmentResultListener(REQUEST_KEY_FILE_PICKER, viewLifecycleOwner) { _, bundle ->
            val paths = bundle.getStringArrayList(FilePickerFragment.RESULT_PATHS).orEmpty()
            val archiveType = pendingArchiveType
            pendingArchiveType = null
            if (paths.isNotEmpty() && archiveType != null) {
                val createFragment: (String) -> Fragment = when (archiveType) {
                    "7Z" -> { jobId -> SevenZOptionDialogFragment.newInstance(jobId) }
                    "TAR" -> { jobId -> TarOptionsDialogFragment.newInstance(jobId) }
                    else -> { jobId -> ZipOptionDialogFragment.newInstance(jobId) }
                }
                launchArchiveWithJob(paths, createFragment)
            }
        }

        parentFragmentManager.setFragmentResultListener("main_copy_move_path_picker", viewLifecycleOwner) { _, bundle ->
            val paths = pendingCopyMovePaths
            val isCopy = pendingIsCopyAction
            pendingCopyMovePaths = null
            val path = bundle.getString(PathPickerFragment.RESULT_PATH) ?: return@setFragmentResultListener
            if (paths.isNullOrEmpty()) return@setFragmentResultListener
            val filesToCopyMove = paths.map { File(it) }
            val ctx = context ?: return@setFragmentResultListener
            val destinationDir = File(path)
            ConflictResolutionHelper.resolveConflicts(
                ctx,
                filesToCopyMove,
                destinationDir,
                scope = viewLifecycleOwner.lifecycleScope
            ) { resolvedPairs ->
                if (resolvedPairs.isEmpty()) {
                    Toast.makeText(ctx, R.string.operation_cancelled_all_skipped, Toast.LENGTH_SHORT).show()
                    return@resolveConflicts
                }
                val appContext = ctx.applicationContext
                viewLifecycleOwner.lifecycleScope.launch {
                    val jobId = withContext(Dispatchers.IO) {
                        fileOperationsDao.addFilePairsForJob(resolvedPairs)
                    }
                    if (!isAdded) return@launch
                    val intent = Intent(appContext, CopyMoveService::class.java).apply {
                        putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                        putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, path)
                        putExtra(ServiceConstants.EXTRA_IS_COPY_ACTION, isCopy)
                    }
                    com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(ctx, intent)
                }
            }
        }

        parentFragmentManager.setFragmentResultListener("main_output_path_picker", viewLifecycleOwner) { _, bundle ->
            val path = bundle.getString(PathPickerFragment.RESULT_PATH) ?: return@setFragmentResultListener
            activeOutputPathSetter?.invoke(path)
        }

        fileOperationsDao = FileOperationsDao(requireContext())
        adapter = FileAdapter(requireContext(), this, ArrayList())
        adapter.setOnItemClickListener(this)
        adapter.setOnFileLongClickListener(this)
        binding.recyclerView.adapter = adapter

        ViewCompat.setOnApplyWindowInsetsListener(binding.recyclerView) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(bottom = insets.bottom)
            windowInsets
        }

        val initialMarginBottom = (binding.mainFab.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val initialMarginRight = (binding.mainFab.layoutParams as ViewGroup.MarginLayoutParams).rightMargin
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainFab) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = initialMarginBottom + insets.bottom
                rightMargin = initialMarginRight + insets.right
            }
            windowInsets
        }

        currentPath = arguments?.getString("path") ?: arguments?.getString(ARG_DIRECTORY_PATH)
        searchHandler = Handler(Looper.getMainLooper())

        if (!checkStoragePermissions()) {
            showPermissionRequestLayout()
        } else {
            initRecyclerView()
        }

        binding.internalStorageChip.setOnLongClickListener {
            showStorageSelectionBottomSheet()
            true
        }

        binding.internalStorageChip.setOnClickListener {
            val sdCardPath = StorageHelper.getSdCardPath(requireContext())
            val basePath = Environment.getExternalStorageDirectory().absolutePath
            val currentPathToCheck = currentPath ?: basePath

            val targetPath = if (sdCardPath != null && currentPathToCheck.startsWith(sdCardPath)) {
                sdCardPath
            } else {
                basePath
            }
            if (currentPathToCheck != targetPath) {
                if (parentFragmentManager.backStackEntryCount > 0) {
                    val firstEntry = parentFragmentManager.getBackStackEntryAt(0)
                    parentFragmentManager.popBackStackImmediate(firstEntry.id, FragmentManager.POP_BACK_STACK_INCLUSIVE)
                }
                val fragment = MainFragment().apply {
                    arguments = Bundle().apply {
                        putString("path", targetPath)
                    }
                }
                if (!isAdded || parentFragmentManager.isStateSaved) return@setOnClickListener
                parentFragmentManager.beginTransaction()
                    .replace(R.id.container, fragment)
                    .commit()
            }
        }

        updateStorageInfo(currentPath ?: Environment.getExternalStorageDirectory().absolutePath)
        startFileObserver()

        extractProgressDialog()
        archiveProgressDialog()

        viewLifecycleOwner.lifecycleScope.launch {  
            EventBus.events  
                .flowWithLifecycle(viewLifecycleOwner.lifecycle, androidx.lifecycle.Lifecycle.State.STARTED)  
                .collect { event ->
                if (!isAdded) return@collect
                when (event) {
                    is AppEvent.ExtractionComplete -> {
                        HapticHelper.performConfirm(binding.root)
                        binding.progressBar.visibility = View.GONE
                        val dirPath = event.dirPath
                        Log.d("MainFragment", "onReceive: $dirPath")
                        val currentDirPath = currentPath ?: Environment.getExternalStorageDirectory().absolutePath
                        if (dirPath == currentDirPath) {
                            refreshAfterRename()
                        }
                        if (dirPath.isNotEmpty() && dirPath != currentDirPath) {
                            Snackbar.make(binding.root, getString(R.string.open_folder), Snackbar.LENGTH_LONG)
                                .setAnchorView(binding.mainFab)
                                .setAction(getString(R.string.ok)) {
                                    navigateToPath(dirPath)
                                }
                                .show()
                        } else {
                            Toast.makeText(requireContext(), getString(R.string.extraction_success), Toast.LENGTH_SHORT).show()
                        }
                        unselectAllFiles()
                        eProgressDialogController.dismiss()
                        eProgressDialogController.setIndeterminate(false)
                    }
                    is AppEvent.ExtractionConflict -> {
                        com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
                            .getPendingRequest(event.taskId)
                            ?.let { request ->
                                com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
                                    .showConflictDialog(requireContext(), request)
                            }
                    }
                    is AppEvent.ExtractionError -> {
                        binding.progressBar.visibility = View.GONE
                        unselectAllFiles()
                        eProgressDialogController.dismiss()
                        eProgressDialogController.setIndeterminate(false)
                        Toast.makeText(requireContext(), event.errorMessage, Toast.LENGTH_SHORT).show()
                    }
                    is AppEvent.ExtractionCancelled -> {
                        binding.progressBar.visibility = View.GONE
                        unselectAllFiles()
                        eProgressDialogController.dismiss()
                        eProgressDialogController.setIndeterminate(false)
                    }
                    is AppEvent.ExtractionLimitExceeded -> {
                        binding.progressBar.visibility = View.GONE
                        unselectAllFiles()
                        eProgressDialogController.dismiss()
                        eProgressDialogController.setIndeterminate(false)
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
                        eProgressDialogController.updateProgress(
                            progress = progress,
                            currentFile = event.currentFile,
                            indeterminateOnComplete = true
                        )
                    }
                    is AppEvent.ArchiveComplete -> {
                        HapticHelper.performConfirm(binding.root)
                        binding.progressBar.visibility = View.GONE
                        val dirPath = event.dirPath
                        if (dirPath != null) {
                            Snackbar.make(binding.root, getString(R.string.open_folder), Snackbar.LENGTH_LONG)
                                .setAnchorView(binding.mainFab)
                                .setAction(getString(R.string.ok)) {
                                    navigateToPath(dirPath)
                                }
                                .show()
                        } else {
                            Toast.makeText(requireContext(), getString(R.string.archive_success), Toast.LENGTH_SHORT).show()
                        }
                        unselectAllFiles()
                        aProgressDialog.dismiss()
                        aProgressBar.isIndeterminate = false
                    }
                    is AppEvent.ArchiveError -> {
                        binding.progressBar.visibility = View.GONE
                        unselectAllFiles()
                        aProgressDialog.dismiss()
                        aProgressBar.isIndeterminate = false
                        Toast.makeText(requireContext(), event.errorMessage ?: getString(R.string.general_error_msg), Toast.LENGTH_SHORT).show()
                    }
                    is AppEvent.ArchiveCancelled -> {
                        binding.progressBar.visibility = View.GONE
                        unselectAllFiles()
                        aProgressDialog.dismiss()
                        aProgressBar.isIndeterminate = false
                    }
                    is AppEvent.ArchiveProgress -> {
                        val progress = event.progress
                        updateProgressBar(progress)
                        if (progress == 100) {
                            aProgressBar.isIndeterminate = true
                        } else {
                            aProgressBar.progress = progress
                            aProgressText.text = getString(R.string.compressing_progress, progress)
                        }
                    }
                }
            }
        }

        binding.mainFab.setOnClickListener {
            showNewArchiveBottomSheet()
        }

        parentFragmentManager.setFragmentResultListener(
            NewArchiveBottomSheetDialogFragment.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, result ->
            when (result.getString(NewArchiveBottomSheetDialogFragment.EXTRA_ACTION)) {
                NewArchiveBottomSheetDialogFragment.ACTION_CREATE_ZIP -> showZipOptionsDialog()
                NewArchiveBottomSheetDialogFragment.ACTION_CREATE_7Z -> show7zOptionsDialog()
                NewArchiveBottomSheetDialogFragment.ACTION_CREATE_TAR -> showTarOptionsDialog()
                NewArchiveBottomSheetDialogFragment.ACTION_CANCEL_ONGOING -> cancelOngoingTask()
                NewArchiveBottomSheetDialogFragment.ACTION_EXPAND_ONGOING -> {
                    OngoingTaskManager.currentTask.value?.let { expandOngoingTask(it) }
                }
            }
        }

        parentFragmentManager.setFragmentResultListener(
            MultiRenameBottomSheetDialogFragment.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, result ->
            if (result.getBoolean(MultiRenameBottomSheetDialogFragment.EXTRA_RENAMED, false)) {
                refreshAfterRename()
            }
        }

        binding.swipeRefreshLayout.setOnRefreshListener {
            updateStorageInfo(currentPath ?: Environment.getExternalStorageDirectory().absolutePath)
            if (isSearchActive) {
                searchFiles(currentQuery)
            } else {
                updateAdapterWithFullList()
            }
        }

        SupportPromptDelegate.maybeShow(requireActivity(), sharedPreferences, checkStoragePermissions())

        updateCurrentPathChip()

        handleOpenWithIntent()

        binding.storageWarningText.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(requireContext(), getString(R.string.general_error_msg), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleOpenWithIntent() {
        val jobId = arguments?.getString(ARG_JOB_ID)
        val archiveType = arguments?.getString(ARG_ARCHIVE_TYPE)
        val outputDirPath = arguments?.getString(ARG_OUTPUT_DIR_PATH)

        if (jobId != null && archiveType != null) {
            viewLifecycleOwner.lifecycleScope.launch {
                val filePathsStringList = withContext(Dispatchers.IO) {
                    fileOperationsDao.getFilesForJob(jobId)
                }
                val validFilePaths = withContext(Dispatchers.IO) {
                    filePathsStringList.filter { File(it).exists() }
                }

                if (validFilePaths.isEmpty()) {
                    Toast.makeText(requireContext(),
                        getString(R.string.no_valid_files_found_to_archive), Toast.LENGTH_LONG).show()
                    // Clear arguments even if no valid files, to prevent re-processing
                    arguments?.remove(ARG_JOB_ID)
                    arguments?.remove(ARG_ARCHIVE_TYPE)
                    arguments?.remove(ARG_OUTPUT_DIR_PATH)
                    updateAdapterWithFullList()
                    return@launch
                }

                val fragmentManager = parentFragmentManager
                val transaction = fragmentManager.beginTransaction()
                transaction.setTransition(FragmentTransaction.TRANSIT_FRAGMENT_OPEN)

                val newFragment = when (archiveType) {
                    "ZIP" -> ZipOptionDialogFragment.newInstance(jobId, outputDirPath)
                    "7Z" -> SevenZOptionDialogFragment.newInstance(jobId, outputDirPath)
                    "TAR" -> TarOptionsDialogFragment.newInstance(jobId, outputDirPath)
                    else -> null
                }

                newFragment?.let {
                    if (isAdded && !fragmentManager.isStateSaved) {
                        transaction.add(android.R.id.content, it).addToBackStack(null)
                        transaction.commit()
                    }
                } ?: Toast.makeText(requireContext(),
                    getString(R.string.invalid_archive_type), Toast.LENGTH_SHORT).show()

                arguments?.remove(ARG_JOB_ID)
                arguments?.remove(ARG_ARCHIVE_TYPE)
                arguments?.remove(ARG_OUTPUT_DIR_PATH)

                delay(1000)
                if (isAdded && view != null) {
                    if (filePathsStringList.size > 1) {
                        unselectAllFiles()
                    }
                    updateAdapterWithFullList()
                }
            }
        }
    }

    private fun showPermissionRequestLayout() {
        val permissionBinding = LayoutPermissionRequestBinding.inflate(layoutInflater)
        binding.root.removeAllViews()
        binding.root.addView(permissionBinding.root)

        permissionBinding.btnGrantAccess.setOnClickListener {
            requestForStoragePermissions()
        }

        permissionBinding.tvPrivacyPolicy.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, "https://sites.google.com/view/privacy-policy-zipxtract/home".toUri())
            startActivity(intent)
        }
    }

    private fun updateCurrentPathChip() {
        val internalStorage = getString(R.string.internal_storage)
        val sdCardString = getString(R.string.sd_card)
        val sdCardPath = StorageHelper.getSdCardPath(requireContext())
        val basePath = Environment.getExternalStorageDirectory().absolutePath
        val currentPath = currentPath ?: basePath
        val isSdCard = sdCardPath != null && currentPath.startsWith(sdCardPath)

        // Update internalStorageChip text based on current root
        if (isSdCard) {
            binding.internalStorageChip.text = sdCardString
        } else {
            binding.internalStorageChip.text = internalStorage
        }
        binding.internalStorageChip.isChipIconVisible = true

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

            binding.chipGroupPath.addView(PathUtils.createBreadcrumbSeparator(requireContext()))

            val chip = LayoutInflater.from(requireContext()).inflate(R.layout.custom_chip, binding.chipGroupPath, false) as Chip
            chip.text = part

            val finalPathForChip = pathAccumulator

            chip.setOnClickListener {
                navigateToPath(finalPathForChip)
            }
            binding.chipGroupPath.addView(chip)
        }

        binding.horizontalScrollView.post {
            binding.horizontalScrollView.fullScroll(View.FOCUS_RIGHT)
        }
    }

    private fun showStorageSelectionBottomSheet() {
        val binding = BottomSheetStorageSelectionBinding.inflate(layoutInflater)
        val bottomSheetDialog = BottomSheetDialog(requireContext())
        bottomSheetDialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        bottomSheetDialog.setContentView(binding.root)

        val internalPath = Environment.getExternalStorageDirectory().absolutePath
        val sdCardPath = StorageHelper.getSdCardPath(requireContext())
        val currentPath = currentPath ?: internalPath

        // Internal Storage Item
        configureStorageItem(
            binding.internalStorageItem,
            internalPath,
            getString(R.string.internal_storage),
            R.drawable.ic_mobile,
            currentPath.startsWith(internalPath) && (sdCardPath == null || !currentPath.startsWith(sdCardPath))
        ) {
            parentFragmentManager.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
            navigateToPath(internalPath)
            bottomSheetDialog.dismiss()
        }

        // SD Card Item
        if (sdCardPath != null) {
            binding.sdCardItem.root.visibility = View.VISIBLE
            configureStorageItem(
                binding.sdCardItem,
                sdCardPath,
                getString(R.string.sd_card),
                R.drawable.ic_sd_card,
                currentPath.startsWith(sdCardPath)
            ) {
                parentFragmentManager.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
                navigateToPath(sdCardPath)
                bottomSheetDialog.dismiss()
            }
        } else {
            binding.sdCardItem.root.visibility = View.GONE
        }

        bottomSheetDialog.show()
    }

    private fun configureStorageItem(
        itemBinding: ItemStorageSelectionBinding,
        path: String,
        title: String,
        iconRes: Int,
        isSelected: Boolean,
        onClick: () -> Unit
    ) {
        itemBinding.title.text = title
        itemBinding.icon.setImageResource(iconRes)
        itemBinding.root.setOnClickListener { onClick() }

        // Highlight if selected
        if (isSelected) {
            val colorSurfaceVariant = MaterialColors.getColor(itemBinding.root, com.google.android.material.R.attr.colorSurfaceVariant)
            itemBinding.cardView.setCardBackgroundColor(colorSurfaceVariant)
        } else {
            itemBinding.cardView.setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
        }

        // Calculate storage stats
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val stat = StatFs(path)
                val totalBytes = stat.totalBytes
                val availableBytes = stat.availableBytes
                val usedBytes = totalBytes - availableBytes

                val totalSizeStr = android.text.format.Formatter.formatFileSize(requireContext(), totalBytes)
                val availableSizeStr = android.text.format.Formatter.formatFileSize(requireContext(), availableBytes)

                val progress = if (totalBytes > 0) ((usedBytes.toDouble() / totalBytes) * 100).toInt() else 0

                withContext(Dispatchers.Main) {
                    itemBinding.progressBar.progress = progress
                    itemBinding.stats.text = getString(R.string.storage_info_format, availableSizeStr, totalSizeStr)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun navigateToPath(path: String) {
        if (!isAdded || parentFragmentManager.isStateSaved) return
        val fragment = MainFragment().apply {
            arguments = Bundle().apply {
                putString("path", path)
            }
        }
        parentFragmentManager.beginTransaction()
            .replace(R.id.container, fragment)
            .addToBackStack(null)
            .commit()
    }

    private fun updateStorageInfo(path: String) {
        storageInfoJob?.cancel()
        storageInfoJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Determine which storage volume the path belongs to
                val sdCardPath = StorageHelper.getSdCardPath(requireContext())
                val rootPath = if (sdCardPath != null && path.startsWith(sdCardPath)) {
                    sdCardPath
                } else {
                    Environment.getExternalStorageDirectory().absolutePath
                }

                val stat = StatFs(rootPath)
                val totalSize = stat.totalBytes
                val availableSize = stat.availableBytes
//                val usedSize = totalSize - availableSize

//                val progress = if (totalSize > 0) ((usedSize.toDouble() / totalSize) * 100).toInt() else 0
                val availablePercentage = if (totalSize > 0) ((availableSize.toDouble() / totalSize) * 100).toInt() else 0

                val totalSizeStr = android.text.format.Formatter.formatFileSize(requireContext(), totalSize)
                val availableSizeStr = android.text.format.Formatter.formatFileSize(requireContext(), availableSize)

                isLowStorage = availablePercentage < 10

                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        if (isLowStorage) {
                            binding.storageWarningText.text = "\u26A0 " + getString(R.string.storage_info_format, availableSizeStr, totalSizeStr)
                            binding.storageWarningText.visibility = View.VISIBLE
                        } else {
                            binding.storageWarningText.visibility = View.GONE
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                isLowStorage = false
                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        binding.storageWarningText.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun showNewArchiveBottomSheet() {
        val sheet = NewArchiveBottomSheetDialogFragment.newInstance()
        sheet.setListener(object : NewArchiveBottomSheetDialogFragment.NewArchiveListener {
            override fun onCreateZip() {
                showZipOptionsDialog()
            }

            override fun onCreate7z() {
                show7zOptionsDialog()
            }

            override fun onCreateTar() {
                showTarOptionsDialog()
            }

            override fun onCancelOngoing() {
                cancelOngoingTask()
            }

            override fun onExpandOngoing(task: OngoingTask) {
                expandOngoingTask(task)
            }
        })
        sheet.show(parentFragmentManager, "newArchiveSheet")
    }

    private fun expandOngoingTask(task: OngoingTask) {
        if (task.status == TaskStatus.COMPLETED) {
            task.outputDir?.let { dir -> navigateToPath(dir) }
            OngoingTaskManager.clearTask()
        } else {
            when (task.type) {
                TaskType.EXTRACTION -> {
                    if (::eProgressDialogController.isInitialized) {
                        eProgressDialogController.showExisting()
                    }
                }
                TaskType.ARCHIVE -> {
                    if (::aProgressDialog.isInitialized && !aProgressDialog.isShowing) {
                        aProgressDialog.show()
                    }
                }
            }
        }
    }

    private fun cancelOngoingTask() {
        cancelAllServices()
        if (::eProgressDialogController.isInitialized) eProgressDialogController.dismiss()
        if (::aProgressDialog.isInitialized && aProgressDialog.isShowing) aProgressDialog.dismiss()
        OngoingTaskManager.clearTask()
    }

    private fun showInfoDialog() {
        MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(getString(R.string.info_tip))
            .setMessage(getString(R.string.info_tip_description))
            .setPositiveButton(getString(R.string.ok)) { dialog, _ ->
                sharedPreferences.edit {
                    putBoolean("isInfoDialogShown", true)
                }
                dialog.dismiss()
            }
            .show()
    }

    private var pendingArchiveType: String? = null

    private fun show7zOptionsDialog() {
        prepareArchiveAndShowDialog("7Z") { jobId -> SevenZOptionDialogFragment.newInstance(jobId) }
    }

    private fun showTarOptionsDialog() {
        prepareArchiveAndShowDialog("TAR") { jobId -> TarOptionsDialogFragment.newInstance(jobId) }
    }

    private fun showZipOptionsDialog() {
        prepareArchiveAndShowDialog("ZIP") { jobId -> ZipOptionDialogFragment.newInstance(jobId) }
    }

    private fun prepareArchiveAndShowDialog(archiveType: String, createFragment: (String) -> Fragment) {
        if (getSelectedItemCount() == 0) {
            pendingArchiveType = archiveType
            val filePicker = FilePickerFragment.newInstance(REQUEST_KEY_FILE_PICKER)
            filePicker.show(parentFragmentManager, "filePicker")
        } else {
            launchArchiveWithSelectedFiles(createFragment)
        }
    }

    private fun launchArchiveWithSelectedFiles(createFragment: (String) -> Fragment) {
        viewLifecycleOwner.lifecycleScope.launch {
            val loadingDialog = MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
                .setMessage(getString(R.string.please_wait))
                .setCancelable(false)
                .create()
            loadingDialog.show()

            try {
                val selectedFiles = adapter.getSelectedFilesPaths()
                if (selectedFiles.isEmpty()) {
                    Toast.makeText(requireContext(), R.string.no_files_to_archive, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val jobId = withContext(Dispatchers.IO) {
                    fileOperationsDao.addFilesForJob(selectedFiles)
                }

                if (!isAdded || parentFragmentManager.isStateSaved) return@launch

                val fragmentManager = parentFragmentManager
                val newFragment = createFragment(jobId)

                // Show the fragment fullscreen.
                val transaction = fragmentManager.beginTransaction()
                transaction.setTransition(FragmentTransaction.TRANSIT_FRAGMENT_OPEN)
                transaction.add(android.R.id.content, newFragment)
                    .addToBackStack(null)
                    .commit()

                actionMode?.finish()
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(requireContext(), R.string.general_error_msg, Toast.LENGTH_SHORT).show()
            } finally {
                loadingDialog.dismiss()
            }
        }
    }

    private fun launchArchiveWithJob(filePaths: List<String>, createFragment: (String) -> Fragment) {
        viewLifecycleOwner.lifecycleScope.launch {
            val loadingDialog = MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
                .setMessage(getString(R.string.please_wait))
                .setCancelable(false)
                .create()
            loadingDialog.show()

            try {
                val jobId = withContext(Dispatchers.IO) {
                    fileOperationsDao.addFilesForJob(filePaths)
                }

                if (!isAdded || parentFragmentManager.isStateSaved) return@launch

                val fragmentManager = parentFragmentManager
                val newFragment = createFragment(jobId)

                // Show the fragment fullscreen.
                val transaction = fragmentManager.beginTransaction()
                transaction.setTransition(FragmentTransaction.TRANSIT_FRAGMENT_OPEN)
                transaction.add(android.R.id.content, newFragment)
                    .addToBackStack(null)
                    .commit()

                actionMode?.finish()
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(requireContext(), R.string.general_error_msg, Toast.LENGTH_SHORT).show()
            } finally {
                loadingDialog.dismiss()
            }
        }
    }

    private fun archiveProgressDialog() {
        val binding = ProgressDialogArchiveBinding.inflate(layoutInflater)
        aProgressBar = binding.progressBar
        aProgressText = binding.progressText

        binding.backgroundButton.setOnClickListener {
            aProgressDialog.dismiss()
        }

        binding.cancelButton.setOnClickListener {
            cancelOngoingTask()
        }

        aProgressDialog = MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setView(binding.root)
            .setCancelable(false)
            .create()
    }

    private fun extractProgressDialog() {
        eProgressDialogController = ExtractionProgressDialogController(
            context = requireContext(),
            layoutInflater = layoutInflater,
            onCancel = { cancelOngoingTask() },
            state = extractionProgressViewModel
        )
        if (OngoingTaskManager.isTaskRunning) {
            eProgressDialogController.restoreIfVisible()
        }
    }

    private fun cancelAllServices() {
        val intent = Intent(com.wirelessalien.zipxtract.constant.BroadcastConstants.ACTION_CANCEL_OPERATION)
        intent.setPackage(requireContext().packageName)
        requireContext().sendBroadcast(intent)
    }

    override fun onFileLongClick(file: File, view: View) {
        val position = adapter.indexOfFile(file)
        if (position != -1) {
            startActionMode(position)
        }
    }

    override fun onItemClick(file: File, filePath: String) {
        if (actionMode != null) {
            val position = adapter.indexOfFile(file)
            if (position != -1) {
                toggleSelection(position)
                if (getSelectedItemCount() == 0) {
                    actionMode?.finish()
                }
            }
        } else {
            if (!file.exists()) {
                Toast.makeText(requireContext(), getString(R.string.file_does_not_exist), Toast.LENGTH_SHORT).show()
                updateAdapterWithFullList()
                return
            }
            if (file.isDirectory) {
                if (isSearchActive) {
                    searchFiles(query = "", isExitingSearch = true)
                }
                navigateToPath(file.absolutePath)
            } else {
                if (file.extension.equals("tar", ignoreCase = true)) {
                    showCompressorArchiveDialog(filePath, file)
                } else {
                    showBottomSheetOptions(filePath, file)
                }
            }
        }
    }

    fun startActionMode(position: Int) {
        if (actionMode == null) {
            actionMode = (activity as AppCompatActivity).startSupportActionMode(object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean {
                    requireActivity().menuInflater.inflate(R.menu.menu_action, menu)
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean {
                    return true
                }

                override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean {
                    return when (item?.itemId) {
                        R.id.menu_action_select_all -> {
                            selectAllFiles()
                            true
                        }
                        R.id.menu_action_invert_selection -> {
                            invertSelection()
                            true
                        }
                        R.id.m_archive_7z -> {
                            show7zOptionsDialog()
                            true
                        }

                        R.id.m_archive_zip -> {
                            showZipOptionsDialog()
                            true
                        }

                        R.id.m_archive_tar -> {
                            showTarOptionsDialog()
                            true
                        }

                        R.id.menu_action_unselect_all -> {
                            unselectAllFiles()
                            actionMode?.finish() // Destroy the action mode
                            true
                        }

                        R.id.menu_action_copy_to -> {
                            startCopyMoveAction(isCopy = true)
                            true
                        }

                        R.id.menu_action_move_to -> {
                            startCopyMoveAction(isCopy = false)
                            true
                        }

                        R.id.menu_action_rename -> {
                            startRenameAction()
                            true
                        }

                        R.id.menu_action_delete -> {
                            deleteSelectedFiles()
                            true
                        }
                        else -> false
                    }
                }

                override fun onDestroyActionMode(mode: ActionMode?) {
                    actionModeTitleJob?.cancel()
                    actionMode = null
                    selectedFiles.clear()
                    adapter.clearSelection()
                }
            })
        }

        toggleSelection(position)
        updateActionModeTitle()
    }


    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingCopyMovePaths?.let {
            outState.putStringArrayList("pending_copy_move_paths", it)
            outState.putBoolean("pending_is_copy_action", pendingIsCopyAction)
        }
        outState.putString("pending_archive_type", pendingArchiveType)
    }

    private fun startCopyMoveAction(isCopy: Boolean) {
        val filesToCopyMove = selectedFiles.toList()
        actionMode?.finish()
        if (filesToCopyMove.isEmpty()) return

        pendingCopyMovePaths = ArrayList(filesToCopyMove.map { it.absolutePath })
        pendingIsCopyAction = isCopy
        PathPickerFragment.newInstance("main_copy_move_path_picker")
            .show(parentFragmentManager, "pathPicker")
    }

    private fun deleteSelectedFiles() {
        val filesToDelete = selectedFiles.toList()
        DeletionSafetyHelper.showDeleteConfirmationSheet(requireContext(), filesToDelete) {
            actionMode?.finish()
            unselectAllFiles()
            executeDelete(filesToDelete)
        }
    }

    private fun refreshAfterRename() {
        if (isSearchActive) {
            searchFiles(currentQuery)
        } else {
            updateAdapterWithFullList()
        }
    }

    private fun startRenameAction() {
        val filesToRename = selectedFiles.toList()
        actionMode?.finish()
        if (filesToRename.isEmpty()) return

        if (filesToRename.size == 1) {
            RenameDialogHelper.showSingleRenameDialog(
                requireContext(),
                viewLifecycleOwner.lifecycleScope,
                filesToRename.first()
            ) {
                refreshAfterRename()
            }
        } else {
            val sheet = MultiRenameBottomSheetDialogFragment.newInstance(filesToRename)
            sheet.setOnBatchRenameListener {
                refreshAfterRename()
            }
            sheet.show(parentFragmentManager, MultiRenameBottomSheetDialogFragment.TAG)
        }
    }

    fun toggleSelection(position: Int) {
        val file = adapter.getItem(position)?.file ?: return
        if (selectedFiles.contains(file)) {
            selectedFiles.remove(file)
        } else {
            selectedFiles.add(file)
        }
        adapter.toggleSelection(position)
        updateActionModeTitle()
    }

    fun getSelectedItemCount(): Int {
        return selectedFiles.size
    }

    private fun updateActionModeTitle() {
        actionModeTitleJob?.cancel()
        val selectedItemCount = getSelectedItemCount()
        if (selectedItemCount == 0) {
            actionMode?.finish()
            return
        }
        val filesSnapshot = selectedFiles.toList()
        val countLabel = if (selectedItemCount == 1) getString(R.string.item) else getString(R.string.items)
        actionModeTitleJob = viewLifecycleOwner.lifecycleScope.launch {
            val totalBytes = withContext(Dispatchers.IO) {
                filesSnapshot.sumOf { if (it.isFile) it.length() else 0L }
            }
            if (!isAdded || _binding == null) return@launch
            val sizeString = bytesToString(totalBytes)
            actionMode?.title = getString(R.string.selection_status_format, selectedItemCount, countLabel, sizeString)
        }
    }

    private fun updateProgressBar(progress: Int) {
        binding.progressBar.progress = progress
        if (progress == 100) {
            binding.progressBar.visibility = View.GONE
        } else {
            binding.progressBar.visibility = View.VISIBLE
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions[Manifest.permission.WRITE_EXTERNAL_STORAGE] == true &&
            permissions[Manifest.permission.READ_EXTERNAL_STORAGE] == true) {
            initRecyclerView()
            updateAdapterWithFullList()
            SupportPromptDelegate.maybeShow(requireActivity(), sharedPreferences, checkStoragePermissions())
        } else {
            Toast.makeText(requireContext(),
                getString(R.string.permission_denied), Toast.LENGTH_SHORT).show()
            showPermissionRequestLayout()
        }
    }

    private fun requestForStoragePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.fromParts("package", requireContext().packageName, null)
                }
                storageActivityResultLauncher.launch(intent)
            } catch (_: Exception) {
                val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                storageActivityResultLauncher.launch(intent)
            }
        } else {
            requestPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                )
            )
        }
    }

    private val storageActivityResultLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                // Permission granted
                initRecyclerView()
                updateAdapterWithFullList()
                SupportPromptDelegate.maybeShow(requireActivity(), sharedPreferences, checkStoragePermissions())
            } else {
                // Permission denied
                Toast.makeText(requireContext(), getString(R.string.permission_denied), Toast.LENGTH_SHORT).show()
                showPermissionRequestLayout()
            }
        } else {
            if (result.resultCode == Activity.RESULT_OK) {
                // Permission granted
                initRecyclerView()
                updateAdapterWithFullList()
                SupportPromptDelegate.maybeShow(requireActivity(), sharedPreferences, checkStoragePermissions())
            } else {
                // Permission denied
                Toast.makeText(requireContext(), getString(R.string.permission_denied), Toast.LENGTH_SHORT).show()
                showPermissionRequestLayout()
            }
        }
    }



    private fun initRecyclerView() {
        // Initialize RecyclerView and adapter as before
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.isNestedScrollingEnabled = false
        if (!::adapter.isInitialized) {
            adapter = FileAdapter(requireContext(), this, ArrayList())
            adapter.setOnItemClickListener(this)
            adapter.setOnFileLongClickListener(this)
        }
        binding.recyclerView.adapter = adapter
        // Update the adapter with the initial file list
        updateAdapterWithFullList()
    }

    private fun checkStoragePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            //Android is 11 (R) or above
            Environment.isExternalStorageManager()
        } else {
            //Below android 11
            val write =
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.WRITE_EXTERNAL_STORAGE)
            val read =
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.READ_EXTERNAL_STORAGE)
            read == PackageManager.PERMISSION_GRANTED && write == PackageManager.PERMISSION_GRANTED
        }
    }

    @Suppress("DEPRECATION")
    private fun startFileObserver() {
        if (!isObserving) {
            val directoryToObserve = File(currentPath ?: Environment.getExternalStorageDirectory().absolutePath)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                fileObserver = object : FileObserver(directoryToObserve, CREATE or DELETE or MOVE_SELF or MOVED_TO or MOVED_FROM or MODIFY or CLOSE_WRITE or ATTRIB or DELETE_SELF) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == null) return

                        val file = File(directoryToObserve, path)
                        handleFileEvent(event, file)
                    }
                }
            } else {
                fileObserver = object : FileObserver(directoryToObserve.absolutePath, CREATE or DELETE or MOVE_SELF or MOVED_TO or MOVED_FROM or MODIFY or CLOSE_WRITE or ATTRIB or DELETE_SELF) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == null) return

                        val file = File(directoryToObserve, path)
                        handleFileEvent(event, file)
                    }
                }
            }

            fileObserver?.startWatching()
            isObserving = true
        }
    }

    private fun handleFileEvent(event: Int, file: File) {
        synchronized(pendingFileEvents) {
            pendingFileEvents.add(event to file)
        }

        if (processEventsJob?.isActive != true) {
            processEventsJob = lifecycleScope.launch(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@launch
                delay(500)
                while (isActive) {
                    if (!isAdded || _binding == null) break
                    val hasEvents = synchronized(pendingFileEvents) {
                        pendingFileEvents.isNotEmpty()
                    }
                    if (!hasEvents) break
                    processPendingEvents()
                }
            }
        }
    }

    private suspend fun processPendingEvents() {
        val events = synchronized(pendingFileEvents) {
            val copy = pendingFileEvents.toList()
            pendingFileEvents.clear()
            copy
        }

        if (events.isEmpty() || isSearchActive) return

        // Capture snapshot on Main thread
        val snapshotFiles = ArrayList(adapter.files)

        // Process in background
        val updatedFiles = withContext(Dispatchers.IO) {
            for ((event, file) in events) {
                when {
                    (event and CREATE) != 0 || (event and MOVED_TO) != 0 -> {
                        val existingPosition = snapshotFiles.indexOfFirst { it.file.absolutePath == file.absolutePath }
                        if (existingPosition != -1) {
                            snapshotFiles[existingPosition] = FileItem.fromFile(file)
                        } else {
                            snapshotFiles.add(FileItem.fromFile(file))
                        }
                    }
                    (event and DELETE) != 0 || (event and DELETE_SELF) != 0 || (event and MOVED_FROM) != 0 -> {
                        val position = snapshotFiles.indexOfFirst { it.file.absolutePath == file.absolutePath }
                        if (position != -1) {
                            snapshotFiles.removeAt(position)
                        }
                    }
                    (event and MODIFY) != 0 -> {
                        val position = snapshotFiles.indexOfFirst { it.file.absolutePath == file.absolutePath }
                        if (position != -1) {
                            snapshotFiles[position] = FileItem.fromFile(file)
                        }
                    }
                }
            }

            val comparator = when (sortBy) {
                SortBy.SORT_BY_NAME -> compareBy { it.file.name }
                SortBy.SORT_BY_SIZE -> compareBy { it.size }
                SortBy.SORT_BY_MODIFIED -> compareBy { it.lastModified }
                SortBy.SORT_BY_EXTENSION -> compareBy<FileItem> { it.file.extension }
            }

            val finalComparator = if (sortAscending) {
                compareBy<FileItem> { !it.isDirectory }.then(comparator)
            } else {
                compareBy<FileItem> { !it.isDirectory }.then(comparator.reversed())
            }

            snapshotFiles.sortWith(finalComparator)
            snapshotFiles
        }

        if (!isAdded || _binding == null) return
        adapter.updateFilesAndFilter(updatedFiles, currentQuery)

        withContext(Dispatchers.Main) {
            val b = _binding ?: return@withContext
            if (adapter.itemCount == 0) {
                b.emptyFolderLayout.visibility = View.VISIBLE
                b.recyclerView.visibility = View.GONE
            } else {
                b.emptyFolderLayout.visibility = View.GONE
                b.recyclerView.visibility = View.VISIBLE
            }
        }
    }


    private fun stopFileObserver() {
        fileObserver?.stopWatching()
        isObserving = false
    }

    override fun onPause() {
        super.onPause()
        stopFileObserver()
    }

    override fun onDestroy() {
        super.onDestroy()
        fileLoadingJob?.cancel()
    }

    override fun onResume() {
        super.onResume()
        if (checkStoragePermissions()) {
            if (binding.root.childCount > 0 && binding.root.getChildAt(0).id == R.id.permission_request_root) {
                // If permission layout is shown, but permission is granted (user came back from settings)
                requireActivity().recreate()
            } else {
//              updateAdapterWithFullList()
                startFileObserver()
            }
        }
        requireActivity().invalidateMenu()
    }

    private fun showCompressorArchiveDialog(filePath: String, file: File) {
        val binding = BottomSheetCompressorArchiveBinding.inflate(layoutInflater)
        val bottomSheetDialog = BottomSheetDialog(requireContext())
        bottomSheetDialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        bottomSheetDialog.setContentView(binding.root)

        val buttons: List<View> = listOf(
            binding.btnLzma,
            binding.btnBzip2,
            binding.btnXz,
            binding.btnGzip,
            binding.btnZstd,
            binding.btnExtract
        )

        val defaultColors = buttons.associateWith { view ->
            if (view is Chip) view.chipBackgroundColor else view.backgroundTintList
        }
        val defaultTextColors = buttons.associateWith { view ->
            if (view is Chip) view.textColors else (view as? TextView)?.textColors
        }

        checkStorageForOperation(
            binding.lowStorageWarning,
            file.parent ?: Environment.getExternalStorageDirectory().absolutePath,
            file.length(),
            defaultColors,
            defaultTextColors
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
                    checkStorageForOperation(
                        binding.lowStorageWarning,
                        path,
                        file.length(),
                        defaultColors,
                        defaultTextColors
                    )
                }
            }
        })

        binding.fileName.text = file.name

        val archivePath = sharedPreferences.getString(PREFERENCE_ARCHIVE_DIR_PATH, null)
        val defaultPath = if (!archivePath.isNullOrEmpty()) {
            if (File(archivePath).isAbsolute) {
                archivePath
            } else {
                File(Environment.getExternalStorageDirectory(), archivePath).absolutePath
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
            PathPickerFragment.newInstance("main_output_path_picker")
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

        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.SHORT, Locale.getDefault())
        binding.fileDate.text = dateFormat.format(Date(file.lastModified()))

        binding.btnLzma.setOnClickListener {
            val destinationPath = binding.outputPathInput.text.toString()
            startCompressService(filePath, CompressorStreamFactory.LZMA, destinationPath)
            bottomSheetDialog.dismiss()
        }

        binding.btnBzip2.setOnClickListener {
            val destinationPath = binding.outputPathInput.text.toString()
            startCompressService(filePath, CompressorStreamFactory.BZIP2, destinationPath)
            bottomSheetDialog.dismiss()
        }

        binding.btnXz.setOnClickListener {
            val destinationPath = binding.outputPathInput.text.toString()
            startCompressService(filePath, CompressorStreamFactory.XZ, destinationPath)
            bottomSheetDialog.dismiss()
        }

        binding.btnGzip.setOnClickListener {
            val destinationPath = binding.outputPathInput.text.toString()
            startCompressService(filePath, CompressorStreamFactory.GZIP, destinationPath)
            bottomSheetDialog.dismiss()
        }

        binding.btnZstd.setOnClickListener {
            val destinationPath = binding.outputPathInput.text.toString()
            startCompressService(filePath, CompressorStreamFactory.ZSTANDARD, destinationPath)
            bottomSheetDialog.dismiss()
        }

        binding.switchCreateSubfolder.isChecked = sharedPreferences.getBoolean(
            com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_EXTRACT_CREATE_SUBFOLDER,
            true
        )
        binding.btnCreateSubfolderInfo.setOnClickListener {
            showCreateSubfolderInfoDialog()
        }

        binding.btnExtract.setOnClickListener {
            val destinationPath = binding.outputPathInput.text.toString()
            val createSubfolder = binding.switchCreateSubfolder.isChecked
            startExtractionService(filePath, null, destinationPath, createSubfolder)
            bottomSheetDialog.dismiss()
        }

        binding.btnOpenWith.setOnClickListener {
            val uri = getShareableUri(file) ?: run {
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

        binding.btnFileInfo.setOnClickListener {
            showFileInfo(file)
            bottomSheetDialog.dismiss()
        }

        binding.btnRename.setOnClickListener {
            bottomSheetDialog.dismiss()
            RenameDialogHelper.showSingleRenameDialog(
                requireContext(),
                viewLifecycleOwner.lifecycleScope,
                file
            ) {
                refreshAfterRename()
            }
        }

        binding.btnShare.setOnClickListener {
            val uri = getShareableUri(file) ?: run {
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

        binding.btnDelete.setOnClickListener {
            DeletionSafetyHelper.showDeleteConfirmationSheet(requireContext(), listOf(file)) {
                bottomSheetDialog.dismiss()
                executeDelete(listOf(file))
            }
        }

        bottomSheetDialog.show()
    }

    private fun launchServiceWithJob(
        files: List<String>,
        taskId: Long? = null,
        showArchiveDialog: Boolean = false,
        showExtractDialog: Boolean = false,
        buildIntent: (Context, String) -> Intent
    ) {
        if (showArchiveDialog) aProgressDialog.show()
        if (showExtractDialog) eProgressDialogController.showNew()
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            var started = false
            try {
                val jobId = withContext(Dispatchers.IO) {
                    fileOperationsDao.addFilesForJob(files)
                }
                if (!isAdded) return@launch
                val intent = buildIntent(appContext, jobId)
                started = com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(requireContext(), intent)
            } finally {
                if (!started) {
                    if (showArchiveDialog && ::aProgressDialog.isInitialized && aProgressDialog.isShowing) {
                        aProgressDialog.dismiss()
                    }
                    if (showExtractDialog && ::eProgressDialogController.isInitialized) {
                        eProgressDialogController.dismiss()
                    }
                    if (taskId != null) {
                        OngoingTaskManager.clearTask()
                    }
                }
            }
        }
    }

    private fun startCompressService(file: String, compressionFormat: String, destinationPath: String?) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.ARCHIVE, File(file).name + compressionFormat, destinationPath) ?: return
        launchServiceWithJob(listOf(file), taskId = taskId, showArchiveDialog = true) { ctx, jobId ->
            Intent(ctx, CompressCsArchiveService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_COMPRESSION_FORMAT, compressionFormat)
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    fun startArchiveTarService(file: List<String>, archiveName: String, compressionFormat: String, destinationPath: String? = null, compressionLevel: Int = 3) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.ARCHIVE, archiveName, destinationPath) ?: return
        launchServiceWithJob(file, taskId = taskId, showArchiveDialog = true) { ctx, jobId ->
            Intent(ctx, ArchiveTarService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_ARCHIVE_NAME, archiveName)
                putExtra(ServiceConstants.EXTRA_COMPRESSION_FORMAT, compressionFormat)
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_COMPRESSION_LEVEL, compressionLevel)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    private fun showBottomSheetOptions(filePaths: String, file: File) {
        val binding = BottomSheetOptionBinding.inflate(layoutInflater)
        val bottomSheetDialog = BottomSheetDialog(requireContext())
        bottomSheetDialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        bottomSheetDialog.setContentView(binding.root)

        val isNonArchive = MimeTypeHelper.isNonArchive(file)

        if (isNonArchive) {
            binding.btnExtract.visibility = View.GONE
            binding.outputPathLayout.visibility = View.GONE
            binding.outputPathDisplay.visibility = View.GONE
            binding.lowStorageWarning.visibility = View.GONE
            binding.createSubfolderRow.visibility = View.GONE
        }

        val buttons: List<View> = listOf(binding.btnExtract)

        val defaultColors = buttons.associateWith { it.backgroundTintList }
        val defaultTextColors = buttons.associateWith { (it as? TextView)?.textColors }

        if (!isNonArchive) {
            checkStorageForOperation(
                binding.lowStorageWarning,
                file.parent ?: Environment.getExternalStorageDirectory().absolutePath,
                file.length(),
                defaultColors,
                defaultTextColors
            )
        }

        var storageCheckJob: Job? = null
        binding.outputPathInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val path = s.toString()
                binding.outputPathDisplay.text = PathUtils.formatPath(path, requireContext())
                if (!isNonArchive) {
                    storageCheckJob?.cancel()
                    storageCheckJob = viewLifecycleOwner.lifecycleScope.launch {
                        delay(1000)
                        checkStorageForOperation(
                            binding.lowStorageWarning,
                            path,
                            file.length(),
                            defaultColors,
                            defaultTextColors
                        )
                    }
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

        if (!isNonArchive) {
            activeOutputPathSetter = { path ->
                binding.outputPathInput.setText(path)
                binding.outputPathDisplay.text = PathUtils.formatPath(path, requireContext())
            }
            bottomSheetDialog.setOnDismissListener {
                activeOutputPathSetter = null
            }
            binding.outputPathLayout.setEndIconOnClickListener {
                PathPickerFragment.newInstance("main_output_path_picker")
                    .show(parentFragmentManager, "path_picker")
            }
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

        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.SHORT, Locale.getDefault())
        binding.fileDate.text = dateFormat.format(Date(file.lastModified()))

        binding.switchCreateSubfolder.isChecked = sharedPreferences.getBoolean(
            com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_EXTRACT_CREATE_SUBFOLDER,
            true
        )
        binding.btnCreateSubfolderInfo.setOnClickListener {
            showCreateSubfolderInfoDialog()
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
                val loadingDialog = MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
                    .setMessage(getString(R.string.please_wait))
                    .setCancelable(false)
                    .create()

                if (file.extension.equals("tar", ignoreCase = true)) {
                    startExtractionService(filePaths, null, destinationPath, createSubfolder)
                    bottomSheetDialog.dismiss()
                } else {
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

        binding.btnRename.setOnClickListener {
            bottomSheetDialog.dismiss()
            RenameDialogHelper.showSingleRenameDialog(
                requireContext(),
                viewLifecycleOwner.lifecycleScope,
                file
            ) {
                refreshAfterRename()
            }
        }

        binding.btnShare.setOnClickListener {
            val uri = getShareableUri(file) ?: run {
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
            val uri = getShareableUri(file) ?: run {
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

        binding.btnDelete.setOnClickListener {
            DeletionSafetyHelper.showDeleteConfirmationSheet(requireContext(), listOf(file)) {
                bottomSheetDialog.dismiss()
                executeDelete(listOf(file))
            }
        }

        bottomSheetDialog.show()
    }

    private fun getMimeType(url: String): String {
        val ext = MimeTypeMap.getFileExtensionFromUrl(url)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "text/plain"
    }

    private fun showCreateSubfolderInfoDialog() {
        MaterialAlertDialogBuilder(requireContext(), R.style.MaterialDialog)
            .setTitle(R.string.create_subfolder_info_title)
            .setMessage(R.string.create_subfolder_info_message)
            .setPositiveButton(R.string.ok, null)
            .show()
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

    private fun getShareableUri(file: File): Uri? {
        if (com.wirelessalien.zipxtract.helper.FileUtils.isInsideDataDir(requireContext(), file)) {
            Toast.makeText(requireContext(), getString(R.string.cannot_access_internal_path), Toast.LENGTH_SHORT).show()
            return null
        }
        return try {
            FileProvider.getUriForFile(
                requireContext().applicationContext,
                "${BuildConfig.APPLICATION_ID}.provider",
                file
            )
        } catch (_: IllegalArgumentException) {
            Toast.makeText(requireContext(), getString(R.string.general_error_msg), Toast.LENGTH_SHORT).show()
            null
        }
    }

    private fun startExtractionService(file: String, password: String?, destinationPath: String?, createSubfolder: Boolean = true) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.EXTRACTION, File(file).name, destinationPath) ?: return
        launchServiceWithJob(listOf(file), taskId = taskId, showExtractDialog = true) { ctx, jobId ->
            Intent(ctx, ExtractArchiveService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                password?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, createSubfolder)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    private fun startExtractionCsService(file: String, destinationPath: String?, createSubfolder: Boolean = true) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.EXTRACTION, File(file).name, destinationPath) ?: return
        launchServiceWithJob(listOf(file), taskId = taskId, showExtractDialog = true) { ctx, jobId ->
            Intent(ctx, ExtractCsArchiveService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, createSubfolder)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    private fun startRarExtractionService(file: String, password: String?, destinationPath: String?, createSubfolder: Boolean = true) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.EXTRACTION, File(file).name, destinationPath) ?: return
        launchServiceWithJob(listOf(file), taskId = taskId, showExtractDialog = true) { ctx, jobId ->
            Intent(ctx, ExtractRarService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                password?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, createSubfolder)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    private fun startMulti7zExtractionService(file: String, password: String?, destinationPath: String?, createSubfolder: Boolean = true) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.EXTRACTION, File(file).name, destinationPath) ?: return
        launchServiceWithJob(listOf(file), taskId = taskId, showExtractDialog = true) { ctx, jobId ->
            Intent(ctx, ExtractMultipart7zService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                password?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, createSubfolder)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    private fun startMultiZipExtractionService(file: String, password: String?, destinationPath: String?, createSubfolder: Boolean = true) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.EXTRACTION, File(file).name, destinationPath) ?: return
        launchServiceWithJob(listOf(file), taskId = taskId, showExtractDialog = true) { ctx, jobId ->
            Intent(ctx, ExtractMultipartZipService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                password?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, createSubfolder)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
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
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.DEFAULT, DateFormat.SHORT, Locale.getDefault())
        binding.lastModified.text = dateFormat.format(Date(file.lastModified()))

        val clipboardManager = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        binding.fileName.setOnLongClickListener {
            val clip = ClipData.newPlainText("File Name", file.name)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(requireContext(), getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
            true
        }

        binding.btnCopyPath.setOnClickListener {
            val clip = ClipData.newPlainText("File Path", file.absolutePath)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(requireContext(), getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
        }

        binding.filePath.setOnLongClickListener {
            val clip = ClipData.newPlainText("File Path", file.absolutePath)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(requireContext(), getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
            true
        }

        binding.md5Checksum.setOnLongClickListener {
            val clip = ClipData.newPlainText("MD5", binding.md5Checksum.text)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(requireContext(), getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
            true
        }

        binding.sha1Checksum.setOnLongClickListener {
            val clip = ClipData.newPlainText("SHA1", binding.sha1Checksum.text)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(requireContext(), getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
            true
        }

        binding.sha256Checksum.setOnLongClickListener {
            val clip = ClipData.newPlainText("SHA256", binding.sha256Checksum.text)
            clipboardManager.setPrimaryClip(clip)
            Toast.makeText(requireContext(), getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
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

    private fun selectAllFiles() {
        for (i in 0 until adapter.itemCount) {
            val file = adapter.getItem(i)?.file ?: continue
            if (!selectedFiles.contains(file)) {
                selectedFiles.add(file)
                adapter.toggleSelection(i)
            }
        }
        updateActionModeTitle()
        HapticHelper.performConfirm(view)
    }

    private fun invertSelection() {
        for (i in 0 until adapter.itemCount) {
            val file = adapter.getItem(i)?.file ?: continue
            if (selectedFiles.contains(file)) {
                selectedFiles.remove(file)
            } else {
                selectedFiles.add(file)
            }
            adapter.toggleSelection(i)
        }
        if (selectedFiles.isEmpty()) {
            actionMode?.finish()
        } else {
            updateActionModeTitle()
        }
        HapticHelper.performConfirm(view)
    }

    private fun executeDelete(filesToDelete: List<File>) {
        if (filesToDelete.isEmpty()) return
        HapticHelper.performConfirm(binding.root)
        val removedFileItems = adapter.files.filter { filesToDelete.contains(it.file) }
        removedFileItems.forEach { adapter.removeFileItem(it) }

        val ctx = context ?: return
        val paths = filesToDelete.map { it.absolutePath }
        val appContext = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val jobId = withContext(Dispatchers.IO) {
                fileOperationsDao.addFilesForJob(paths)
            }
            if (!isAdded) return@launch
            val intent = Intent(appContext, DeleteFilesService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
            }
            com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(ctx, intent)
        }
    }

    fun startZipService(archiveName: String, password: String?, compressionMethod: CompressionMethod, compressionLevel: CompressionLevel, isEncrypted: Boolean, encryptionMethod: EncryptionMethod?, aesStrength: AesKeyStrength?, filesToArchive: List<String>, destinationPath: String? = null) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.ARCHIVE, archiveName, destinationPath) ?: return
        launchServiceWithJob(filesToArchive, taskId = taskId, showArchiveDialog = true) { ctx, jobId ->
            Intent(ctx, ArchiveZipService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_ARCHIVE_NAME, archiveName)
                password?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                putExtra(ServiceConstants.EXTRA_COMPRESSION_METHOD, compressionMethod)
                putExtra(ServiceConstants.EXTRA_COMPRESSION_LEVEL, compressionLevel)
                putExtra(ServiceConstants.EXTRA_IS_ENCRYPTED, isEncrypted)
                putExtra(ServiceConstants.EXTRA_ENCRYPTION_METHOD, encryptionMethod)
                putExtra(ServiceConstants.EXTRA_AES_STRENGTH, aesStrength)
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    fun startSplitZipService(archiveName: String, password: String?, compressionMethod: CompressionMethod, compressionLevel: CompressionLevel, isEncrypted: Boolean, encryptionMethod: EncryptionMethod?, aesStrength: AesKeyStrength?, filesToArchive: List<String>, splitSize: Long?, destinationPath: String? = null) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.ARCHIVE, archiveName, destinationPath) ?: return
        launchServiceWithJob(filesToArchive, taskId = taskId, showArchiveDialog = true) { ctx, jobId ->
            Intent(ctx, ArchiveSplitZipService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_ARCHIVE_NAME, archiveName)
                password?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                putExtra(ServiceConstants.EXTRA_COMPRESSION_METHOD, compressionMethod)
                putExtra(ServiceConstants.EXTRA_COMPRESSION_LEVEL, compressionLevel)
                putExtra(ServiceConstants.EXTRA_IS_ENCRYPTED, isEncrypted)
                putExtra(ServiceConstants.EXTRA_ENCRYPTION_METHOD, encryptionMethod)
                putExtra(ServiceConstants.EXTRA_AES_STRENGTH, aesStrength)
                putExtra(ServiceConstants.EXTRA_SPLIT_SIZE, splitSize)
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    fun convertToBytes(size: Long, unit: String): Long {
        return size.times(when (unit) {
            "KB" -> 1024L
            "MB" -> 1024L * 1024
            "GB" -> 1024L * 1024 * 1024
            else -> 1024L
        })
    }

    /** Returns the number of parts (rounded up) */
    fun getMultiZipPartsCount(selectedFilesSize: Long, splitZipSize: Long): Long {
        if (splitZipSize <= 0) {
            return Long.MAX_VALUE
        }
        val division = selectedFilesSize / splitZipSize
        val remainder = selectedFilesSize % splitZipSize
        return if (remainder > 0) division + 1 else division
    }

    fun startSevenZService(password: String?, archiveName: String, compressionLevel: Int, solid: Boolean, threadCount: Int, filesToArchive: List<String>, destinationPath: String? = null, headerEncryption: Boolean = false, volumeSizeBytes: Long = 0L) {
        val taskId = OngoingTaskManager.startTaskWithId(TaskType.ARCHIVE, archiveName, destinationPath) ?: return
        launchServiceWithJob(filesToArchive, taskId = taskId, showArchiveDialog = true) { ctx, jobId ->
            Intent(ctx, Archive7zService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_ARCHIVE_NAME, archiveName)
                password?.takeIf { it.isNotEmpty() }?.let { putExtra(ServiceConstants.EXTRA_PASSWORD_TOKEN, com.wirelessalien.zipxtract.helper.PendingRetryPasswordStore.store(it)) }
                putExtra(ServiceConstants.EXTRA_COMPRESSION_LEVEL, compressionLevel)
                putExtra(ServiceConstants.EXTRA_SOLID, solid)
                putExtra(ServiceConstants.EXTRA_VOLUME_SIZE_BYTES, volumeSizeBytes)
                putExtra(ServiceConstants.EXTRA_THREAD_COUNT, threadCount)
                putExtra(EXTRA_DESTINATION_PATH, destinationPath)
                putExtra(ServiceConstants.EXTRA_HEADER_ENCRYPTION, headerEncryption)
                putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
            }
        }
    }

    private suspend fun getFiles(): ArrayList<FileItem>? = withContext(Dispatchers.IO) {
        val files = ArrayList<FileItem>()
        val directories = ArrayList<FileItem>()
        val showHiddenFiles = sharedPreferences.getBoolean("show_hidden_files", false)

        val directory = File(currentPath ?: Environment.getExternalStorageDirectory().absolutePath)

        if (!directory.canRead()) {
            withContext(Dispatchers.Main) {
                binding.statusTextView.text = getString(R.string.access_denied)
                binding.statusTextView.visibility = View.VISIBLE
                binding.recyclerView.visibility = View.GONE
                binding.emptyFolderLayout.visibility = View.GONE
            }
            return@withContext null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Files.newDirectoryStream(directory.toPath()).use { directoryStream ->
                    for (path in directoryStream) {
                        // Use fromPath
                        try {
                            val item = FileItem.fromPath(path)
                            if (!showHiddenFiles && item.file.name.startsWith(".")) continue
                            if (item.isDirectory) directories.add(item) else files.add(item)
                        } catch (e: Exception) {
                            // fallback to file
                            val file = path.toFile()
                            if (!showHiddenFiles && file.name.startsWith(".")) continue
                            if (file.isDirectory) directories.add(FileItem.fromFile(file)) else files.add(FileItem.fromFile(file))
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                // Fallback if error
                val fileList = directory.listFiles()
                if (fileList != null) {
                    for (file in fileList) {
                        if (!showHiddenFiles && file.name.startsWith(".")) continue

                        if (file.isDirectory) {
                            directories.add(FileItem.fromFile(file))
                        } else {
                            files.add(FileItem.fromFile(file))
                        }
                    }
                }
            }
        } else {
            val fileList = directory.listFiles()
            if (fileList != null) {
                for (file in fileList) {
                    if (!showHiddenFiles && file.name.startsWith(".")) continue

                    if (file.isDirectory) {
                        directories.add(FileItem.fromFile(file))
                    } else {
                        files.add(FileItem.fromFile(file))
                    }
                }
            }
        }

        if (files.isEmpty() && directories.isEmpty()) {
            withContext(Dispatchers.Main) {
                binding.emptyFolderLayout.visibility = View.VISIBLE
                binding.recyclerView.visibility = View.GONE
                binding.statusTextView.visibility = View.GONE
            }
            return@withContext files
        }

        // Sort files based on current criteria
        when (sortBy) {
            SortBy.SORT_BY_NAME -> {
                directories.sortBy { it.file.name }
                files.sortBy { it.file.name }
            }
            SortBy.SORT_BY_SIZE -> {
                directories.sortBy { it.size }
                files.sortBy { it.size }
            }
            SortBy.SORT_BY_MODIFIED -> {
                directories.sortBy { it.lastModified }
                files.sortBy { it.lastModified }
            }
            SortBy.SORT_BY_EXTENSION -> {
                directories.sortBy { it.file.extension }
                files.sortBy { it.file.extension }
            }
        }

        if (!sortAscending) {
            directories.reverse()
            files.reverse()
        }

        val combinedList = ArrayList<FileItem>()
        combinedList.addAll(directories)
        combinedList.addAll(files)

        withContext(Dispatchers.Main) {
            binding.statusTextView.visibility = View.GONE
            binding.recyclerView.visibility = View.VISIBLE
            binding.emptyFolderLayout.visibility = View.GONE
        }

        combinedList
    }

    fun updateAdapterWithFullList() {
        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
        sortBy = SortBy.valueOf(sharedPreferences.getString("sortBy", SortBy.SORT_BY_NAME.name) ?: SortBy.SORT_BY_NAME.name)
        sortAscending = sharedPreferences.getBoolean("sortAscending", true)

        if (!isSearchActive) {
            adapter.updateFilesAndFilter(ArrayList(), currentQuery, pruneSelection = false)
            fileLoadingJob?.cancel()

            binding.shimmerViewContainer.startShimmer()
            binding.shimmerViewContainer.visibility = View.VISIBLE
            binding.recyclerView.visibility = View.GONE
            binding.emptyFolderLayout.visibility = View.GONE
            binding.statusTextView.visibility = View.GONE

            fileLoadingJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val fullFileList = getFiles()

                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        b.shimmerViewContainer.stopShimmer()
                        b.shimmerViewContainer.visibility = View.GONE
                        if (fullFileList != null) {
                            adapter.updateFilesAndFilter(fullFileList, currentQuery)
                            if (adapter.itemCount == 0) {
                                b.emptyFolderLayout.visibility = View.VISIBLE
                                b.recyclerView.visibility = View.GONE
                            } else {
                                b.emptyFolderLayout.visibility = View.GONE
                                b.recyclerView.visibility = View.VISIBLE
                            }
                        } else {
                            adapter.updateFilesAndFilter(ArrayList(), currentQuery)
                        }
                        b.swipeRefreshLayout.isRefreshing = false

                        val highlightFilePath = arguments?.getString(ARG_HIGHLIGHT_FILE_PATH)
                        if (highlightFilePath != null) {
                            highlightFile(highlightFilePath)
                            arguments?.remove(ARG_HIGHLIGHT_FILE_PATH)
                        } else {
                            adapter.clearHighlight()
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        b.shimmerViewContainer.stopShimmer()
                        b.shimmerViewContainer.visibility = View.GONE
                        b.statusTextView.apply {
                            text = getString(R.string.general_error_msg)
                            visibility = View.VISIBLE
                        }
                        b.swipeRefreshLayout.isRefreshing = false
                    }
                }
            }
        } else {
            val snapshotFiles = ArrayList(adapter.files)
            val currentSortBy = sortBy
            val currentSortAscending = sortAscending
            viewLifecycleOwner.lifecycleScope.launch {
                val sortedFiles = withContext(Dispatchers.IO) {
                    val comparator = when (currentSortBy) {
                        SortBy.SORT_BY_NAME -> compareBy { it.file.name }
                        SortBy.SORT_BY_SIZE -> compareBy { it.size }
                        SortBy.SORT_BY_MODIFIED -> compareBy { it.lastModified }
                        SortBy.SORT_BY_EXTENSION -> compareBy<FileItem> { it.file.extension }
                    }
                    val finalComparator = if (currentSortAscending) {
                        compareBy<FileItem> { !it.isDirectory }.then(comparator)
                    } else {
                        compareBy<FileItem> { !it.isDirectory }.then(comparator.reversed())
                    }
                    snapshotFiles.sortedWith(finalComparator)
                }
                if (!isAdded || _binding == null || !isSearchActive) return@launch
                adapter.updateFilesAndFilter(sortedFiles, currentQuery)
            }
        }
    }

    private fun checkStorageForOperation(
        warningTextView: TextView,
        path: String,
        requiredSize: Long,
        viewsDefaultColors: Map<View, android.content.res.ColorStateList?>? = null,
        viewsDefaultTextColors: Map<View, android.content.res.ColorStateList?>? = null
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
                        viewsDefaultColors?.keys?.forEach { view ->
                            if (view is Chip) {
                                view.chipBackgroundColor = android.content.res.ColorStateList.valueOf(errorColor)
                                view.setTextColor(onErrorColor)
                            } else {
                                view.backgroundTintList = android.content.res.ColorStateList.valueOf(errorColor)
                                (view as? TextView)?.setTextColor(onErrorColor)
                            }
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        warningTextView.visibility = View.GONE
                        viewsDefaultColors?.forEach { (view, color) ->
                            if (view is Chip) {
                                view.chipBackgroundColor = color
                            } else {
                                view.backgroundTintList = color
                            }
                        }
                        viewsDefaultTextColors?.forEach { (view, color) ->
                            if (color != null) {
                                (view as? TextView)?.setTextColor(color)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun searchFiles(query: String?, filterType: String? = null, isExitingSearch: Boolean = false) {
        searchJob?.cancel()
        fileLoadingJob?.cancel()
        val wasSearchActive = isSearchActive
        isSearchActive = !query.isNullOrEmpty()
        currentQuery = query

        if (query.isNullOrEmpty()) {
            if (wasSearchActive && isExitingSearch) {
                stopFileObserver()
                if (currentPath.isNullOrEmpty()) {
                    currentPath = Environment.getExternalStorageDirectory().absolutePath
                }
                updateCurrentPathChip()
                updateStorageInfo(currentPath!!)
                startFileObserver()
                currentQuery = null // Reset query to null when exiting search to avoid filtering
            }
            isSearchActive = false // Ensure it's false before calling updateAdapterWithFullList
            updateAdapterWithFullList()
            return
        }

        binding.shimmerViewContainer.startShimmer()
        binding.shimmerViewContainer.visibility = View.VISIBLE
        binding.recyclerView.visibility = View.GONE
        binding.emptyFolderLayout.visibility = View.GONE
        binding.statusTextView.visibility = View.GONE

        adapter.updateFilesAndFilter(ArrayList(), currentQuery, pruneSelection = false)

        val fastSearchEnabled = sharedPreferences.getBoolean("fast_search", false)
        val context = requireContext()

        // Cancel previous search if any
        searchJob?.cancel()

        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            val searchFlow = if (fastSearchEnabled) {
                searchFilesWithMediaStore(query, filterType, context)
            } else {
                val basePath = Environment.getExternalStorageDirectory().absolutePath
                val sdCardPath = StorageHelper.getSdCardPath(context)
                val searchPath = if (currentPath?.startsWith(sdCardPath ?: "") == true) {
                    sdCardPath ?: basePath
                } else {
                    basePath
                }
                searchAllFiles(File(searchPath), query, filterType, context)
            }

            searchFlow
                .flowOn(Dispatchers.IO)
                .catch { e ->
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        b.shimmerViewContainer.stopShimmer()
                        b.shimmerViewContainer.visibility = View.GONE
                        b.statusTextView.apply {
                            text = e.message ?: getString(R.string.general_error_msg)
                            visibility = View.VISIBLE
                        }
                        b.swipeRefreshLayout.isRefreshing = false
                    }
                }
                .collect { files ->
                    withContext(Dispatchers.Main) {
                        val b = _binding ?: return@withContext
                        adapter.updateFilesAndFilter(ArrayList(files), currentQuery)
                        b.shimmerViewContainer.stopShimmer()
                        b.shimmerViewContainer.visibility = View.GONE
                        if (files.isEmpty()) {
                            b.recyclerView.visibility = View.GONE
                            b.emptyFolderLayout.visibility = View.VISIBLE
                        } else {
                            b.recyclerView.visibility = View.VISIBLE
                            b.emptyFolderLayout.visibility = View.GONE
                        }
                        b.statusTextView.visibility = View.GONE
                        b.swipeRefreshLayout.isRefreshing = false
                    }
                }
        }
    }

    private fun searchAllFiles(directory: File, query: String, filterType: String?, context: Context): Flow<List<FileItem>> = flow {
        val results = mutableListOf<FileItem>()
        val showHiddenFiles = sharedPreferences.getBoolean("show_hidden_files", false)
        var lastEmitTime = 0L

        suspend fun searchRecursively(dir: File) {
            val files = dir.listFiles() ?: return

            for (file in files) {
                val filePath = file.absolutePath
                if (StorageHelper.isAndroidDataDir(filePath, context)) {
                    continue
                }

                if (!showHiddenFiles && file.name.startsWith(".")) continue

                if (!currentCoroutineContext().isActive) return

                if (file.isDirectory) {
                    if (file.name.contains(query, true)) {
                         if (filterType == null || filterType == "All") {
                            results.add(FileItem.fromFile(file))
                            val currentTime = System.currentTimeMillis()
                            if (currentTime - lastEmitTime > 300) {
                                emit(results.toList())
                                lastEmitTime = currentTime
                            }
                         }
                    }
                    searchRecursively(file)
                } else if (file.name.contains(query, true)) {
                    if (shouldIncludeFile(file, filterType)) {
                        results.add(FileItem.fromFile(file))
                        val currentTime = System.currentTimeMillis()
                        if (currentTime - lastEmitTime > 300) {
                            emit(results.toList())
                            lastEmitTime = currentTime
                        }
                    }
                }
            }
        }

        searchRecursively(directory)
        emit(results.toList())
    }.distinctUntilChanged { old, new -> old.size == new.size }

    private fun shouldIncludeFile(file: File, filterType: String?): Boolean {
        if (filterType == null || filterType == "All") return true
        return when (filterType) {
            "Archive" -> MimeTypeHelper.isArchive(file)
            "Audio" -> MimeTypeHelper.isAudio(file)
            "Video" -> MimeTypeHelper.isVideo(file)
            "Document" -> MimeTypeHelper.isDocument(file)
            else -> true
        }
    }

    private fun searchFilesWithMediaStore(query: String, filterType: String?, context: Context): Flow<List<FileItem>> = flow {
        val results = mutableListOf<FileItem>()
        val showHiddenFiles = sharedPreferences.getBoolean("show_hidden_files", false)
        val projection = arrayOf(
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DISPLAY_NAME
        )
        val selection = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("%$query%")
        val sortOrder = "${MediaStore.Files.FileColumns.DISPLAY_NAME} ASC"

        val queryUri = MediaStore.Files.getContentUri("external")

        try {
            context.contentResolver.query(
                queryUri,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
                var lastEmitTime = 0L
                while (cursor.moveToNext()) {
                    if (!currentCoroutineContext().isActive) break

                    val filePath = cursor.getString(dataColumn)

                    if (filePath == null || StorageHelper.isAndroidDataDir(filePath, context)) {
                        continue
                    }

                    val file = File(filePath)

                    if (!showHiddenFiles && file.name.startsWith(".")) continue

                    if (file.exists()) {
                         if (shouldIncludeFile(file, filterType)) {
                            results.add(FileItem.fromFile(file))
                            val currentTime = System.currentTimeMillis()
                            if (currentTime - lastEmitTime > 300) {
                                emit(results.toList())
                                lastEmitTime = currentTime
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // exceptions
        }
        emit(results.toList())
    }.distinctUntilChanged { old, new -> old.size == new.size }

    fun navigateToPathAndHighlight(directoryPath: String, highlightFilePath: String) {
        val effectiveCurrentPath = currentPath ?: Environment.getExternalStorageDirectory().absolutePath
        if (directoryPath == effectiveCurrentPath) {
            arguments?.putString(ARG_HIGHLIGHT_FILE_PATH, highlightFilePath)
            onSearch("")
        } else {
            val fragment = MainFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_DIRECTORY_PATH, directoryPath)
                    putString(ARG_HIGHLIGHT_FILE_PATH, highlightFilePath)
                }
            }
            if (!isAdded || parentFragmentManager.isStateSaved) return
            parentFragmentManager.beginTransaction()
                .replace(R.id.container, fragment)
                .addToBackStack(null)
                .commit()
        }
    }

    private fun highlightFile(filePath: String) {
        val position = adapter.indexOfFilePath(filePath)
        if (position != -1) {
            (binding.recyclerView.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, 0)
            val fileItem = adapter.getItem(position) ?: return
            adapter.highlightFile(fileItem.file)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        actionMode?.finish()
        actionMode = null
        stopFileObserver()
        fileObserver = null
        fileLoadingJob?.cancel()
        searchJob?.cancel()
        storageInfoJob?.cancel()
        processEventsJob?.cancel()
        actionModeTitleJob?.cancel()
        if (::aProgressDialog.isInitialized && aProgressDialog.isShowing) {
            aProgressDialog.dismiss()
        }
        if (::eProgressDialogController.isInitialized) {
            eProgressDialogController.dismissForLifecycle()
        }
        _binding?.recyclerView?.adapter = null
        _binding = null
    }

    companion object {
        private const val REQUEST_KEY_FILE_PICKER = "main_file_picker_result"
        const val ARG_JOB_ID = "com.wirelessalien.zipxtract.ARG_JOB_ID"
        const val ARG_ARCHIVE_TYPE = "com.wirelessalien.zipxtract.ARG_ARCHIVE_TYPE"
        const val ARG_OUTPUT_DIR_PATH = "com.wirelessalien.zipxtract.ARG_OUTPUT_DIR_PATH"
        const val ARG_DIRECTORY_PATH = "com.wirelessalien.zipxtract.ARG_DIRECTORY_PATH"
        const val ARG_HIGHLIGHT_FILE_PATH = "com.wirelessalien.zipxtract.ARG_HIGHLIGHT_FILE_PATH"
    }
}