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

import android.app.Dialog
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isGone
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.color.MaterialColors
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.adapter.FileAdapter
import com.wirelessalien.zipxtract.adapter.FilePathAdapter
import com.wirelessalien.zipxtract.constant.BroadcastConstants.PREFERENCE_ARCHIVE_DIR_PATH
import com.wirelessalien.zipxtract.databinding.TarOptionDialogBinding
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.PathUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class TarOptionsDialogFragment : DialogFragment() {

    private var _binding: TarOptionDialogBinding? = null
    private val binding get() = _binding!!
    private lateinit var selectedFilePaths: MutableList<String>
    private var directoryPaths: Set<String> = emptySet()
    private lateinit var filePathAdapter: FilePathAdapter
    private var selectedCompressionFormat: String =
        org.apache.commons.compress.compressors.CompressorStreamFactory.ZSTANDARD
    private var jobId: String? = null
    private var defaultOutputDirPath: String? = null
    private lateinit var fileOperationsDao: FileOperationsDao

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileOperationsDao = FileOperationsDao(requireContext())
        arguments?.let {
            jobId = it.getString(ARG_JOB_ID)
            defaultOutputDirPath = it.getString(ARG_OUTPUT_DIR_PATH)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = TarOptionDialogBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding?.filePathsRv?.adapter = null
        _binding = null
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        return dialog
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.progressIndicator.visibility = View.VISIBLE

        viewLifecycleOwner.lifecycleScope.launch {
            if (!::selectedFilePaths.isInitialized) {
                val id = jobId
                if (id != null) {
                    selectedFilePaths = withContext(Dispatchers.IO) {
                        fileOperationsDao.getFilesForJob(id).toMutableList()
                    }
                } else {
                    binding.progressIndicator.visibility = View.GONE
                    Toast.makeText(
                        context,
                        getString(R.string.error_no_file_information_provided),
                        Toast.LENGTH_LONG
                    ).show()
                    dismiss()
                    return@launch
                }
            }
            directoryPaths = withContext(Dispatchers.IO) {
                selectedFilePaths.filter { File(it).isDirectory }.toSet()
            }
            binding.progressIndicator.visibility = View.GONE
            initializeUI()
        }
    }

    private fun checkStorageForArchive(
        warningTextView: TextView,
        path: String,
        requiredSize: Long,
        okButton: View? = null,
        defaultColor: android.content.res.ColorStateList? = null,
        defaultTextColor: android.content.res.ColorStateList? = null
    ) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val stat = StatFs(path)
                val availableSize = stat.availableBytes
                val safeRequiredSize = (requiredSize * 1.1).toLong()

                if (availableSize < safeRequiredSize) {
                    val availableSizeStr = android.text.format.Formatter.formatFileSize(
                        requireContext(),
                        availableSize
                    )
                    val requiredSizeStr =
                        android.text.format.Formatter.formatFileSize(requireContext(), requiredSize)
                    val warningText = getString(
                        R.string.low_storage_warning_dynamic,
                        availableSizeStr,
                        requiredSizeStr
                    )
                    withContext(Dispatchers.Main) {
                        warningTextView.text = warningText
                        warningTextView.visibility = View.VISIBLE
                        val errorColor = MaterialColors.getColor(warningTextView, androidx.appcompat.R.attr.colorError)
                        val onErrorColor = MaterialColors.getColor(warningTextView, com.google.android.material.R.attr.colorOnError)
                        okButton?.backgroundTintList = android.content.res.ColorStateList.valueOf(errorColor)
                        (okButton as? TextView)?.setTextColor(onErrorColor)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        warningTextView.visibility = View.GONE
                        if (defaultColor != null) {
                            okButton?.backgroundTintList = defaultColor
                        }
                        if (defaultTextColor != null) {
                            (okButton as? TextView)?.setTextColor(defaultTextColor)
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun initializeUI() {
        if (!::selectedFilePaths.isInitialized || selectedFilePaths.isEmpty()) {
            Toast.makeText(requireContext(), R.string.no_files_to_archive, Toast.LENGTH_SHORT)
                .show()
            dismiss()
            return
        }

        val defaultColor = binding.okButton.backgroundTintList
        val defaultTextColor = binding.okButton.textColors
        var totalSize = 0L
        var storageCheckJob: Job? = null

        filePathAdapter = FilePathAdapter(selectedFilePaths, directoryPaths) { filePath ->
            val position = selectedFilePaths.indexOf(filePath)
            if (position != -1) {
                selectedFilePaths.removeAt(position)
                filePathAdapter.removeFilePath(filePath)

                if (selectedFilePaths.isEmpty()) {
                    Toast.makeText(
                        requireContext(),
                        R.string.no_files_to_archive,
                        Toast.LENGTH_SHORT
                    ).show()
                    dismiss()
                } else {
                    storageCheckJob?.cancel()
                    val currentPaths = selectedFilePaths.toList()
                    val currentPath = binding.outputPathInput.text.toString().ifBlank {
                        defaultOutputDirPath?.takeIf { it.isNotBlank() }
                            ?: Environment.getExternalStorageDirectory().absolutePath
                    }
                    storageCheckJob = viewLifecycleOwner.lifecycleScope.launch {
                        totalSize = withContext(Dispatchers.IO) {
                            currentPaths.sumOf { File(it).length() }
                        }
                        if (_binding == null) return@launch
                        checkStorageForArchive(binding.lowStorageWarning, currentPath, totalSize, binding.okButton, defaultColor, defaultTextColor)
                    }
                }
            }
        }

        binding.filePathsRv.layoutManager = LinearLayoutManager(context)
        binding.filePathsRv.adapter = filePathAdapter

        binding.toggleFileViewBtn.setOnClickListener {
            if (binding.filePathsRv.isGone) {
                binding.filePathsRv.visibility = View.VISIBLE
            } else {
                binding.filePathsRv.visibility = View.GONE
            }
        }

        val defaultName = if (selectedFilePaths.isNotEmpty()) {
            File(selectedFilePaths.first()).name
        } else {
            "outputTar"
        }

        // Check storage
        var parentPath = if (selectedFilePaths.isNotEmpty()) {
            File(selectedFilePaths.first()).parent
                ?: Environment.getExternalStorageDirectory().absolutePath
        } else {
            Environment.getExternalStorageDirectory().absolutePath
        }

        if (FileUtils.isInternalPath(requireContext(), parentPath)) {
            parentPath = defaultOutputDirPath?.takeIf { it.isNotBlank() }
                ?: Environment.getExternalStorageDirectory().absolutePath
        }

        viewLifecycleOwner.lifecycleScope.launch {
            totalSize = withContext(Dispatchers.IO) {
                selectedFilePaths.sumOf { File(it).length() }
            }
            if (_binding == null) return@launch
            checkStorageForArchive(binding.lowStorageWarning, parentPath, totalSize, binding.okButton, defaultColor, defaultTextColor)
        }

        binding.outputPathInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val path = s.toString()
                binding.outputPathDisplay.text = PathUtils.formatPath(path, requireContext())
                storageCheckJob?.cancel()
                storageCheckJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(1000)
                    checkStorageForArchive(
                        binding.lowStorageWarning,
                        path,
                        totalSize,
                        binding.okButton,
                        defaultColor,
                        defaultTextColor
                    )
                }
            }
        })

        binding.archiveNameEditText.setText(defaultName)
        binding.archiveNameEditText.setOnClickListener {
            binding.archiveNameEditText.selectAll()
        }

        val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(requireContext())
        val archivePath = sharedPreferences.getString(PREFERENCE_ARCHIVE_DIR_PATH, null)
        val defaultPath = if (!archivePath.isNullOrEmpty()) {
            if (File(archivePath).isAbsolute) {
                archivePath
            } else {
                File(Environment.getExternalStorageDirectory(), archivePath).absolutePath
            }
        } else {
            parentPath
        }

        binding.outputPathInput.setText(defaultPath)
        binding.outputPathDisplay.text = PathUtils.formatPath(defaultPath, requireContext())
        parentFragmentManager.setFragmentResultListener("tar_option_path_picker", viewLifecycleOwner) { _, bundle ->
            val path = bundle.getString(PathPickerFragment.RESULT_PATH) ?: return@setFragmentResultListener
            binding.outputPathInput.setText(path)
            binding.outputPathDisplay.text = PathUtils.formatPath(path, requireContext())
        }
        binding.outputPathLayout.setEndIconOnClickListener {
            PathPickerFragment.newInstance("tar_option_path_picker")
                .show(parentFragmentManager, "path_picker")
        }

        var isApplyingPreset = false
        var isClearingPreset = false

        fun syncPresetSelection() {
            if (isApplyingPreset) return
            val presetChipId = when {
                selectedCompressionFormat == "TAR_ONLY" -> R.id.chipPresetStore
                selectedCompressionFormat == org.apache.commons.compress.compressors.CompressorStreamFactory.XZ -> R.id.chipPresetMaximum
                selectedCompressionFormat == org.apache.commons.compress.compressors.CompressorStreamFactory.ZSTANDARD &&
                    binding.zstdCompressionLevelSlider.value.toInt() == 1 -> R.id.chipPresetFast
                selectedCompressionFormat == org.apache.commons.compress.compressors.CompressorStreamFactory.ZSTANDARD &&
                    binding.zstdCompressionLevelSlider.value.toInt() == 3 -> R.id.chipPresetBalanced
                else -> View.NO_ID
            }
            if (presetChipId == View.NO_ID) {
                isClearingPreset = true
                try {
                    binding.presetChipGroup.clearCheck()
                } finally {
                    isClearingPreset = false
                }
            } else if (binding.presetChipGroup.checkedChipId != presetChipId) {
                binding.presetChipGroup.check(presetChipId)
            }
        }

        if (sharedPreferences.getBoolean("expand_advanced_options", false)) {
            binding.advancedSettingsContainer.visibility = View.VISIBLE
            binding.advancedSettingsChevron.rotation = 180f
        }

        binding.advancedSettingsToggle.setOnClickListener {
            val isExpanded = binding.advancedSettingsContainer.visibility == View.VISIBLE
            binding.advancedSettingsContainer.visibility = if (isExpanded) View.GONE else View.VISIBLE
            binding.advancedSettingsChevron.animate()
                .rotation(if (isExpanded) 0f else 180f)
                .setDuration(200)
                .start()
        }

        binding.zstdCompressionLevelSlider.addOnChangeListener { _, value, _ ->
            binding.zstdCompressionLevelLabel.text = getString(R.string.zstd_compression_level_format, value.toInt())
            syncPresetSelection()
        }

        // Initialize label with default value
        binding.zstdCompressionLevelLabel.text = getString(R.string.zstd_compression_level_format, binding.zstdCompressionLevelSlider.value.toInt())

        binding.compressionChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: View.NO_ID
            selectedCompressionFormat = when (checkedId) {
                R.id.chipTarLzma -> org.apache.commons.compress.compressors.CompressorStreamFactory.LZMA
                R.id.chipTarBz2 -> org.apache.commons.compress.compressors.CompressorStreamFactory.BZIP2
                R.id.chipTarXz -> org.apache.commons.compress.compressors.CompressorStreamFactory.XZ
                R.id.chipTarZstd -> org.apache.commons.compress.compressors.CompressorStreamFactory.ZSTANDARD
                R.id.chipTarGz -> org.apache.commons.compress.compressors.CompressorStreamFactory.GZIP
                else -> "TAR_ONLY"
            }
            if (selectedCompressionFormat == org.apache.commons.compress.compressors.CompressorStreamFactory.ZSTANDARD) {
                binding.zstdCompressionLevelContainer.visibility = View.VISIBLE
            } else {
                binding.zstdCompressionLevelContainer.visibility = View.GONE
            }
            syncPresetSelection()
        }

        binding.presetChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull()
            if (checkedId == null) {
                if (!isClearingPreset) {
                    syncPresetSelection()
                }
                return@setOnCheckedStateChangeListener
            }
            isApplyingPreset = true
            try {
                when (checkedId) {
                    R.id.chipPresetFast -> {
                        binding.compressionChipGroup.check(R.id.chipTarZstd)
                        binding.zstdCompressionLevelSlider.value = 1f
                    }
                    R.id.chipPresetBalanced -> {
                        binding.compressionChipGroup.check(R.id.chipTarZstd)
                        binding.zstdCompressionLevelSlider.value = 3f
                    }
                    R.id.chipPresetMaximum -> {
                        binding.compressionChipGroup.check(R.id.chipTarXz)
                    }
                    R.id.chipPresetStore -> {
                        binding.compressionChipGroup.check(R.id.chipTar)
                    }
                }
            } finally {
                isApplyingPreset = false
            }
        }

        binding.okButton.setOnClickListener {
            val archiveName = binding.archiveNameEditText.text.toString().ifBlank { defaultName }
            val destinationPath = binding.outputPathInput.text.toString()
            val zstdCompressionLevel = binding.zstdCompressionLevelSlider.value.toInt()

            val mainFragment =
                parentFragmentManager.findFragmentById(R.id.container) as? MainFragment
            mainFragment?.startArchiveTarService(
                selectedFilePaths,
                archiveName,
                selectedCompressionFormat,
                destinationPath,
                zstdCompressionLevel
            )
            dismiss()
        }


        binding.cancelButton.setOnClickListener {
            dismiss()
        }
    }

    companion object {
        private const val ARG_JOB_ID = "arg_job_id"
        private const val ARG_OUTPUT_DIR_PATH = "arg_output_dir_path"

        fun newInstance(jobId: String, defaultOutputDirPath: String? = null): TarOptionsDialogFragment {
            val fragment = TarOptionsDialogFragment()
            val args = Bundle()
            args.putString(ARG_JOB_ID, jobId)
            if (!defaultOutputDirPath.isNullOrBlank()) {
                args.putString(ARG_OUTPUT_DIR_PATH, defaultOutputDirPath)
            }
            fragment.arguments = args
            return fragment
        }
    }
}