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

package com.wirelessalien.zipxtract.activity

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.constant.BroadcastConstants
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.databinding.DialogArchiveTypeBinding
import com.wirelessalien.zipxtract.databinding.DialogCrashLogBinding
import com.wirelessalien.zipxtract.databinding.PasswordInputOpenWithBinding
import com.wirelessalien.zipxtract.fragment.PathPickerFragment
import com.wirelessalien.zipxtract.helper.EncryptionCheckHelper
import com.wirelessalien.zipxtract.helper.FileOperationsDao
import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.MimeTypeHelper
import com.wirelessalien.zipxtract.helper.MultipartArchiveHelper
import com.wirelessalien.zipxtract.helper.PathUtils
import com.wirelessalien.zipxtract.helper.UriPathResolver
import com.wirelessalien.zipxtract.service.ExtractArchiveService
import com.wirelessalien.zipxtract.service.ExtractCsArchiveService
import com.wirelessalien.zipxtract.service.ExtractMultipart7zService
import com.wirelessalien.zipxtract.service.ExtractMultipartZipService
import com.wirelessalien.zipxtract.service.ExtractRarService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.FileReader
import java.io.IOException
import java.io.InputStream

class OpenWithActivity : AppCompatActivity() {

    private lateinit var fileOperationsDao: FileOperationsDao

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileOperationsDao = FileOperationsDao(this)

        handleCrashLog()

        when (intent?.action) {
            Intent.ACTION_VIEW -> handleViewIntent()
            Intent.ACTION_SEND -> {
                val clipData = intent.clipData
                if (clipData != null && clipData.itemCount > 1) {
                    val uris = (0 until clipData.itemCount).mapNotNull { clipData.getItemAt(it).uri }
                    if (uris.isNotEmpty()) {
                        handleMultipleSendIntent(uris)
                    } else {
                        Toast.makeText(this, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
                        finish()
                    }
                } else {
                    val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    } ?: clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
                    if (uri != null) {
                        handleSingleSendIntent(uri)
                    } else {
                        Toast.makeText(this, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    handleMultipleSendIntent(uris)
                } else {
                    Toast.makeText(this, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
            else -> {
                Toast.makeText(this, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun handleCrashLog() {
        val fileName = "Crash_Log.txt"
        val crashLogFile = File(cacheDir, fileName)
        if (crashLogFile.exists()) {
            val crashLog = StringBuilder()
            try {
                val reader = BufferedReader(FileReader(crashLogFile))
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    crashLog.append(line)
                    crashLog.append('\n')
                }
                reader.close()
            } catch (e: IOException) {
                e.printStackTrace()
            }

            val dialogBinding = DialogCrashLogBinding.inflate(layoutInflater)
            dialogBinding.crashLogText.text = crashLog.toString()

            MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
                .setTitle(getString(R.string.crash_log))
                .setView(dialogBinding.root)
                .setPositiveButton(getString(R.string.copy_text)) { _, _ ->
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = ClipData.newPlainText("ZipXtract Crash Log", crashLog.toString())
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(this@OpenWithActivity, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(getString(R.string.close), null)
                .show()
            crashLogFile.delete()
        }
    }

    private fun handleViewIntent() {
        val uri = intent?.data
        if (uri != null) {
            processFileAndCheckEncryption(uri)
        } else {
            Toast.makeText(this, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun processFileAndCheckEncryption(uri: Uri) {
        val progressDialog = MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.copying_files))
            .setView(R.layout.dialog_progress)
            .setCancelable(false)
            .show()

        lifecycleScope.launch(Dispatchers.IO) {
            val displayName = queryDisplayName(uri, this@OpenWithActivity)
            val resolvedSourceDir = UriPathResolver.resolveSourceDirectory(this@OpenWithActivity, uri, displayName)
            val filePath = getRealPathFromURI(uri, this@OpenWithActivity)
            withContext(Dispatchers.Main) {
                if (!isFinishing && !isDestroyed && progressDialog.isShowing) {
                    progressDialog.dismiss()
                }
                if (filePath != null) {
                    startExtractionFlowWithPreferences(filePath, resolvedSourceDir)
                } else {
                    Toast.makeText(this@OpenWithActivity, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }

    private fun startExtractionFlowWithPreferences(filePath: String, resolvedSourceDir: String?) {
        resolveExtractionDestination(resolvedSourceDir) { destinationPath, useAppNameDir ->
            processCopiedFileForExtraction(filePath, destinationPath, useAppNameDir)
        }
    }

    private var selectedCreateSubfolder: Boolean = true

    private fun resolveExtractionDestination(
        resolvedSourceDir: String?,
        onResolved: (destinationPath: String?, useAppNameDir: Boolean) -> Unit
    ) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        selectedCreateSubfolder = prefs.getBoolean(
            BroadcastConstants.PREFERENCE_EXTRACT_CREATE_SUBFOLDER,
            true
        )
        val extractMode = prefs.getString(
            BroadcastConstants.PREFERENCE_OPEN_WITH_EXTRACT_MODE,
            BroadcastConstants.EXTRACT_MODE_DEFAULT_FOLDER
        ) ?: BroadcastConstants.EXTRACT_MODE_DEFAULT_FOLDER
        val askEveryTime = prefs.getBoolean(
            BroadcastConstants.PREFERENCE_OPEN_WITH_ASK_EXTRACT_PATH,
            false
        )

        if (!askEveryTime) {
            if (extractMode == BroadcastConstants.EXTRACT_MODE_CURRENT_FOLDER) {
                if (!resolvedSourceDir.isNullOrBlank()) {
                    onResolved(resolvedSourceDir, false)
                    return
                }
                // Source folder is inaccessible or opaque external URI: ask explicitly instead of silently extracting elsewhere.
                showChooseExtractLocationDialog(
                    resolvedSourceDir = null,
                    defaultExtractMode = extractMode,
                    showInaccessibleWarning = true,
                    onResolved = onResolved
                )
                return
            }
            onResolved(null, true)
            return
        }

        showChooseExtractLocationDialog(
            resolvedSourceDir = resolvedSourceDir,
            defaultExtractMode = extractMode,
            showInaccessibleWarning = false,
            onResolved = onResolved
        )
    }

    private fun getDefaultExtractFolderPath(): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val extractPath = prefs.getString(BroadcastConstants.PREFERENCE_EXTRACT_DIR_PATH, null)
        return if (!extractPath.isNullOrEmpty()) {
            val file = File(extractPath)
            if (file.isAbsolute) file.absolutePath
            else File(android.os.Environment.getExternalStorageDirectory(), extractPath).absolutePath
        } else {
            File(android.os.Environment.getExternalStorageDirectory(), getString(R.string.app_name)).absolutePath
        }
    }

    private fun showChooseExtractLocationDialog(
        resolvedSourceDir: String?,
        defaultExtractMode: String,
        showInaccessibleWarning: Boolean = false,
        onResolved: (destinationPath: String?, useAppNameDir: Boolean) -> Unit
    ) {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (12 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }

        if (showInaccessibleWarning) {
            val warningText = TextView(this).apply {
                text = getString(R.string.source_folder_inaccessible)
                textSize = 13f
                setPadding(0, 0, 0, (12 * density).toInt())
            }
            container.addView(warningText)
        }

        val radioGroup = RadioGroup(this)

        val radioCurrent = RadioButton(this).apply {
            id = View.generateViewId()
            text = if (resolvedSourceDir != null) {
                "${getString(R.string.extract_to_current_folder)}\n${PathUtils.formatPath(resolvedSourceDir, this@OpenWithActivity)}"
            } else {
                getString(R.string.extract_to_current_folder)
            }
            isEnabled = resolvedSourceDir != null
        }
        radioGroup.addView(radioCurrent)

        if (resolvedSourceDir == null) {
            val unavailableHint = TextView(this).apply {
                text = getString(R.string.current_folder_unavailable)
                textSize = 12f
                alpha = 0.7f
                setPadding((32 * density).toInt(), 0, 0, (8 * density).toInt())
            }
            radioGroup.addView(unavailableHint)
        }

        val defaultExtractPath = getDefaultExtractFolderPath()
        val radioDefault = RadioButton(this).apply {
            id = View.generateViewId()
            text = "${getString(R.string.extract_to_default_folder)}\n${PathUtils.formatPath(defaultExtractPath, this@OpenWithActivity)}"
        }
        radioGroup.addView(radioDefault)

        val radioCustom = RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.select_folder)
        }
        radioGroup.addView(radioCustom)

        if (defaultExtractMode == BroadcastConstants.EXTRACT_MODE_CURRENT_FOLDER && resolvedSourceDir != null) {
            radioGroup.check(radioCurrent.id)
        } else {
            radioGroup.check(radioDefault.id)
        }

        container.addView(radioGroup)

        val subfolderSwitch = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.create_subfolder_title)
            isChecked = selectedCreateSubfolder
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        container.addView(subfolderSwitch)

        var handled = false
        MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.choose_extract_location_title))
            .setView(container)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                handled = true
                selectedCreateSubfolder = subfolderSwitch.isChecked
                when (radioGroup.checkedRadioButtonId) {
                    radioCurrent.id -> onResolved(resolvedSourceDir, false)
                    radioCustom.id -> {
                        var picked = false
                        val pathPicker = PathPickerFragment.newInstance()
                        pathPicker.setPathPickerListener(object : PathPickerFragment.PathPickerListener {
                            override fun onPathSelected(path: String) {
                                picked = true
                                onResolved(path, false)
                            }
                        })
                        supportFragmentManager.registerFragmentLifecycleCallbacks(
                            object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
                                override fun onFragmentDestroyed(
                                    fm: androidx.fragment.app.FragmentManager,
                                    f: androidx.fragment.app.Fragment
                                ) {
                                    if (f === pathPicker) {
                                        fm.unregisterFragmentLifecycleCallbacks(this)
                                        if (!picked && !isFinishing && !isDestroyed) {
                                            finish()
                                        }
                                    }
                                }
                            },
                            false
                        )
                        pathPicker.show(supportFragmentManager, "open_with_path_picker")
                    }
                    else -> onResolved(null, true)
                }
            }
            .setNegativeButton(getString(R.string.cancel)) { _, _ ->
                handled = true
                finish()
            }
            .setOnCancelListener {
                if (!handled) finish()
            }
            .show()
    }

    private fun processCopiedFileForExtraction(
        filePath: String,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val file = File(filePath)
        val fileExtension = file.name.split('.').takeLast(2).joinToString(".").lowercase()
        val supportedExtensions = listOf("tar.bz2", "tar.gz", "tar.lz4", "tar.lzma", "tar.sz", "tar.xz", "tar.zstd", "tar.zst")

        if (supportedExtensions.any { fileExtension.endsWith(it) }) {
            startExtractionCsService(filePath, destinationPath, useAppNameDir)
            finish()
        } else if (file.extension.equals("tar", ignoreCase = true)) {
            startExtractionService(filePath, null, destinationPath, useAppNameDir)
            finish()
        } else {
            val loadingDialog = MaterialAlertDialogBuilder(this@OpenWithActivity, R.style.MaterialDialog)
                .setMessage(getString(R.string.please_wait))
                .setCancelable(false)
                .create()
            loadingDialog.show()

            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val isMultipartZip = MultipartArchiveHelper.isMultipartZip(file)
                    val isMultipart7z = MultipartArchiveHelper.isMultipart7z(file)
                    val isMultipartRar = MultipartArchiveHelper.isMultipartRar(file)
                    val isEncrypted = EncryptionCheckHelper.isEncrypted(file)

                    withContext(Dispatchers.Main) {
                        if (isMultipartZip) {
                            if (isEncrypted) showPasswordInputMultiZipDialog(filePath, destinationPath, useAppNameDir)
                            else {
                                startMultiZipExtractionService(filePath, null, destinationPath, useAppNameDir)
                                finish()
                            }
                        } else if (isMultipart7z) {
                            if (isEncrypted) showPasswordInputMulti7zDialog(filePath, destinationPath, useAppNameDir)
                            else {
                                startMulti7zExtractionService(filePath, null, destinationPath, useAppNameDir)
                                finish()
                            }
                        } else if (isMultipartRar) {
                            if (isEncrypted) showPasswordInputMultiRarDialog(filePath, destinationPath, useAppNameDir)
                            else {
                                startRarExtractionService(filePath, null, destinationPath, useAppNameDir)
                                finish()
                            }
                        } else {
                            if (file.extension.equals("rar", ignoreCase = true)) {
                                if (isEncrypted) showPasswordInputMultiRarDialog(filePath, destinationPath, useAppNameDir)
                                else {
                                    startRarExtractionService(filePath, null, destinationPath, useAppNameDir)
                                    finish()
                                }
                            } else {
                                if (isEncrypted) {
                                    showPasswordInputDialog(filePath, destinationPath, useAppNameDir)
                                } else {
                                    startExtractionService(filePath, null, destinationPath, useAppNameDir)
                                    finish()
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@OpenWithActivity, R.string.general_error_msg, Toast.LENGTH_SHORT).show()
                        finish()
                    }
                } finally {
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed && loadingDialog.isShowing) {
                            loadingDialog.dismiss()
                        }
                    }
                }
            }
        }
    }

    private fun handleSingleSendIntent(uri: Uri) {
        val progressDialog = MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.copying_files))
            .setView(R.layout.dialog_progress)
            .setCancelable(false)
            .show()

        lifecycleScope.launch(Dispatchers.IO) {
            val displayName = queryDisplayName(uri, this@OpenWithActivity)
            val resolvedSourceDir = UriPathResolver.resolveSourceDirectory(this@OpenWithActivity, uri, displayName)
            val filePath = getRealPathFromURI(uri, this@OpenWithActivity)
            withContext(Dispatchers.Main) {
                if (!isFinishing && !isDestroyed && progressDialog.isShowing) {
                    progressDialog.dismiss()
                }
                if (filePath != null) {
                    val file = File(filePath)
                    val prefs = PreferenceManager.getDefaultSharedPreferences(this@OpenWithActivity)
                    val sendIntentOnlyArchive = prefs.getBoolean(
                        BroadcastConstants.PREFERENCE_SEND_INTENT_ONLY_ARCHIVE,
                        false
                    )
                    if (!sendIntentOnlyArchive && MimeTypeHelper.isArchive(file)) {
                        val action = prefs.getString(
                            BroadcastConstants.PREFERENCE_SHARED_ARCHIVE_ACTION,
                            BroadcastConstants.SHARED_ARCHIVE_ACTION_ASK
                        ) ?: BroadcastConstants.SHARED_ARCHIVE_ACTION_ASK
                        if (action == BroadcastConstants.SHARED_ARCHIVE_ACTION_EXTRACT_AUTO) {
                            startExtractionFlowWithPreferences(filePath, resolvedSourceDir)
                        } else {
                            showExtractOrArchiveDialog(filePath, resolvedSourceDir)
                        }
                    } else {
                        showArchiveTypeDialog(listOf(filePath), resolvedSourceDir)
                    }
                } else {
                    Toast.makeText(this@OpenWithActivity, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }

    private fun showExtractOrArchiveDialog(filePath: String, resolvedSourceDir: String?) {
        val fileName = File(filePath).name
        var handled = false
        MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.extract_or_archive_title))
            .setMessage(getString(R.string.extract_or_archive_message, fileName))
            .setPositiveButton(getString(R.string.extract_action)) { _, _ ->
                handled = true
                startExtractionFlowWithPreferences(filePath, resolvedSourceDir)
            }
            .setNegativeButton(getString(R.string.create_archive_action)) { _, _ ->
                handled = true
                showArchiveTypeDialog(listOf(filePath), resolvedSourceDir)
            }
            .setOnCancelListener {
                if (!handled) finish()
            }
            .show()
    }

    private fun handleMultipleSendIntent(uris: List<Uri>) {
        val progressDialog = MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.copying_files))
            .setView(R.layout.dialog_progress)
            .setCancelable(false)
            .show()

        lifecycleScope.launch(Dispatchers.IO) {
            val resolvedSourceDir = UriPathResolver.resolveSourceDirectory(this@OpenWithActivity, uris)
            val filePaths = getRealPathsFromURIs(uris, this@OpenWithActivity)
            withContext(Dispatchers.Main) {
                if (!isFinishing && !isDestroyed && progressDialog.isShowing) {
                    progressDialog.dismiss()
                }
                if (filePaths.isNotEmpty()) {
                    showArchiveTypeDialog(filePaths, resolvedSourceDir)
                } else {
                    Toast.makeText(this@OpenWithActivity, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }


    private fun showArchiveTypeDialog(filePaths: List<String>, resolvedSourceDir: String? = null) {
        if (filePaths.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_file_selected), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val binding = DialogArchiveTypeBinding.inflate(layoutInflater)
        val chipGroup = binding.chipGroupArchiveTypes

        val archiveTypes = arrayOf("ZIP", "7Z", "TAR")
        archiveTypes.forEach { type ->
            val chip = Chip(this).apply {
                text = type
                isCheckable = true
            }
            chipGroup.addView(chip)
            if (type == "ZIP") {
                chip.isChecked = true
            }
        }

        MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.select_archive_type_title))
            .setView(binding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val selectedChipId = chipGroup.checkedChipId
                if (selectedChipId != View.NO_ID) {
                    val selectedChip = chipGroup.findViewById<Chip>(selectedChipId)
                    val selectedType = selectedChip.text.toString()
                    val appContext = applicationContext
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        val jobId = fileOperationsDao.addFilesForJob(filePaths)
                        val mainActivityIntent = Intent(appContext, MainActivity::class.java).apply {
                            action = MainActivity.ACTION_CREATE_ARCHIVE
                            putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                            putExtra(MainActivity.EXTRA_ARCHIVE_TYPE, selectedType)
                            if (!resolvedSourceDir.isNullOrBlank()) {
                                putExtra(MainActivity.EXTRA_OUTPUT_DIR_PATH, resolvedSourceDir)
                            }
                            MainActivity.attachInternalNonce(this)
                        }
                        withContext(Dispatchers.Main) {
                            startActivity(mainActivityIntent)
                            finish()
                        }
                    }
                } else {
                    Toast.makeText(this, getString(R.string.general_error_msg), Toast.LENGTH_SHORT).show()
                }
            }
            .setOnCancelListener {
                finish()
            }
            .show()
    }

    private fun showPasswordInputDialog(
        filePath: String,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val dialogBinding = PasswordInputOpenWithBinding.inflate(layoutInflater)
        val passwordEditText = dialogBinding.passwordInput

        MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(dialogBinding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = passwordEditText.text.toString()
                handleFileExtraction(filePath, password.ifBlank { null }, destinationPath, useAppNameDir)
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                handleFileExtraction(filePath, null, destinationPath, useAppNameDir)
            }
            .setOnDismissListener {
                finish()
            }
            .show()
    }

    private fun handleFileExtraction(
        filePath: String,
        password: String?,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val fileExtension = filePath.split('.').takeLast(2).joinToString(".").lowercase()
        val supportedExtensions = listOf("tar.bz2", "tar.gz", "tar.lz4", "tar.lzma", "tar.sz", "tar.xz", "tar.zstd", "tar.zst")

        when {
            supportedExtensions.any { fileExtension.endsWith(it) } -> {
                startExtractionCsService(filePath, destinationPath, useAppNameDir)
            }
            File(filePath).extension.equals("rar", ignoreCase = true) -> {
                startRarExtractionService(filePath, password, destinationPath, useAppNameDir)
            }
            else -> {
                startExtractionService(filePath, password, destinationPath, useAppNameDir)
            }
        }
    }

    private fun getRealPathFromURI(uri: Uri, context: Context): String? {
        val displayName = queryDisplayName(uri, context)
        val file = FileUtils.resolveSafeFileInDir(context.filesDir, displayName)
        val availableBytes = com.wirelessalien.zipxtract.helper.ZipSecurityHelper.getAvailableBytes(context.filesDir)
        val maxAllowedBytes = if (availableBytes != null) {
            minOf(4L * 1024 * 1024 * 1024, (availableBytes * 0.9).toLong())
        } else {
            4L * 1024 * 1024 * 1024
        }
        return try {
            val inputStream: InputStream? = context.contentResolver.openInputStream(uri)
            if (inputStream != null) {
                var totalCopied = 0L
                val buffer = ByteArray(64 * 1024)
                inputStream.use { input ->
                    FileOutputStream(file).use { output ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n == -1) break
                            totalCopied += n
                            if (totalCopied > maxAllowedBytes) {
                                throw java.io.IOException("Copied URI stream exceeded maximum allowed size ($maxAllowedBytes bytes)")
                            }
                            output.write(buffer, 0, n)
                        }
                    }
                }
                file.path
            } else {
                Log.e("OpenWithActivity", "Failed to open input stream for URI: $uri")
                null
            }
        } catch (e: Exception) {
            file.delete()
            e.printStackTrace()
            null
        }
    }

    private fun queryDisplayName(uri: Uri, context: Context): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && cursor.moveToFirst()) {
                    cursor.getString(nameIndex)
                } else {
                    null
                }
            } ?: uri.lastPathSegment
        } catch (e: Exception) {
            Log.w("OpenWithActivity", "Failed to query display name for URI: $uri", e)
            uri.lastPathSegment
        }
    }

    private fun getRealPathsFromURIs(uris: List<Uri>, context: Context): List<String> {
        return uris.mapNotNull { uri -> getRealPathFromURI(uri, context) }
    }

    private fun startExtractionService(
        file: String,
        password: String?,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val taskId = com.wirelessalien.zipxtract.helper.OngoingTaskManager.startTaskWithId(
            com.wirelessalien.zipxtract.helper.TaskType.EXTRACTION,
            File(file).name,
            destinationPath
        )
        val appContext = applicationContext
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            val jobId = fileOperationsDao.addFilesForJob(listOf(file))
            val intent = Intent(appContext, ExtractArchiveService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_PASSWORD, password?.takeIf { it.isNotBlank() })
                putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, useAppNameDir)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, selectedCreateSubfolder)
                if (taskId != null) putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
                if (!destinationPath.isNullOrBlank()) {
                    putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, destinationPath)
                }
            }
            com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(appContext, intent)
        }
    }

    private fun startExtractionCsService(
        file: String,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val taskId = com.wirelessalien.zipxtract.helper.OngoingTaskManager.startTaskWithId(
            com.wirelessalien.zipxtract.helper.TaskType.EXTRACTION,
            File(file).name,
            destinationPath
        )
        val appContext = applicationContext
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            val jobId = fileOperationsDao.addFilesForJob(listOf(file))
            val intent = Intent(appContext, ExtractCsArchiveService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, useAppNameDir)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, selectedCreateSubfolder)
                if (taskId != null) putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
                if (!destinationPath.isNullOrBlank()) {
                    putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, destinationPath)
                }
            }
            com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(appContext, intent)
        }
    }

    private fun startRarExtractionService(
        file: String,
        password: String?,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val taskId = com.wirelessalien.zipxtract.helper.OngoingTaskManager.startTaskWithId(
            com.wirelessalien.zipxtract.helper.TaskType.EXTRACTION,
            File(file).name,
            destinationPath
        )
        val appContext = applicationContext
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            val jobId = fileOperationsDao.addFilesForJob(listOf(file))
            val intent = Intent(appContext, ExtractRarService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_PASSWORD, password?.takeIf { it.isNotBlank() })
                putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, useAppNameDir)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, selectedCreateSubfolder)
                if (taskId != null) putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
                if (!destinationPath.isNullOrBlank()) {
                    putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, destinationPath)
                }
            }
            com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(appContext, intent)
        }
    }

    private fun showPasswordInputMultiRarDialog(
        filePath: String,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val dialogBinding = PasswordInputOpenWithBinding.inflate(layoutInflater)
        val passwordEditText = dialogBinding.passwordInput

        MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(dialogBinding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = passwordEditText.text.toString()
                startRarExtractionService(filePath, password, destinationPath, useAppNameDir)
                finish()
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                startRarExtractionService(filePath, null, destinationPath, useAppNameDir)
                finish()
            }
            .setOnDismissListener {
                finish()
            }
            .show()
    }

    private fun showPasswordInputMultiZipDialog(
        filePath: String,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val dialogBinding = PasswordInputOpenWithBinding.inflate(layoutInflater)
        val passwordEditText = dialogBinding.passwordInput

        MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(dialogBinding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = passwordEditText.text.toString()
                startMultiZipExtractionService(filePath, password, destinationPath, useAppNameDir)
                finish()
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                startMultiZipExtractionService(filePath, null, destinationPath, useAppNameDir)
                finish()
            }
            .setOnDismissListener {
                finish()
            }
            .show()
    }

    private fun showPasswordInputMulti7zDialog(
        filePath: String,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val dialogBinding = PasswordInputOpenWithBinding.inflate(layoutInflater)
        val passwordEditText = dialogBinding.passwordInput

        MaterialAlertDialogBuilder(this, R.style.MaterialDialog)
            .setTitle(getString(R.string.enter_password))
            .setView(dialogBinding.root)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val password = passwordEditText.text.toString()
                startMulti7zExtractionService(filePath, password, destinationPath, useAppNameDir)
                finish()
            }
            .setNegativeButton(getString(R.string.no_password)) { _, _ ->
                startMulti7zExtractionService(filePath, null, destinationPath, useAppNameDir)
                finish()
            }
            .setOnDismissListener {
                finish()
            }
            .show()
    }

    private fun startMultiZipExtractionService(
        file: String,
        password: String?,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val taskId = com.wirelessalien.zipxtract.helper.OngoingTaskManager.startTaskWithId(
            com.wirelessalien.zipxtract.helper.TaskType.EXTRACTION,
            File(file).name,
            destinationPath
        )
        val appContext = applicationContext
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            val jobId = fileOperationsDao.addFilesForJob(listOf(file))
            val intent = Intent(appContext, ExtractMultipartZipService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_PASSWORD, password?.takeIf { it.isNotBlank() })
                putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, useAppNameDir)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, selectedCreateSubfolder)
                if (taskId != null) putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
                if (!destinationPath.isNullOrBlank()) {
                    putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, destinationPath)
                }
            }
            com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(appContext, intent)
        }
    }

    private fun startMulti7zExtractionService(
        file: String,
        password: String?,
        destinationPath: String?,
        useAppNameDir: Boolean
    ) {
        val taskId = com.wirelessalien.zipxtract.helper.OngoingTaskManager.startTaskWithId(
            com.wirelessalien.zipxtract.helper.TaskType.EXTRACTION,
            File(file).name,
            destinationPath
        )
        val appContext = applicationContext
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            val jobId = fileOperationsDao.addFilesForJob(listOf(file))
            val intent = Intent(appContext, ExtractMultipart7zService::class.java).apply {
                putExtra(ServiceConstants.EXTRA_JOB_ID, jobId)
                putExtra(ServiceConstants.EXTRA_PASSWORD, password?.takeIf { it.isNotBlank() })
                putExtra(ServiceConstants.EXTRA_USE_APP_NAME_DIR, useAppNameDir)
                putExtra(ServiceConstants.EXTRA_CREATE_SUBFOLDER, selectedCreateSubfolder)
                if (taskId != null) putExtra(ServiceConstants.EXTRA_TASK_ID, taskId)
                if (!destinationPath.isNullOrBlank()) {
                    putExtra(ServiceConstants.EXTRA_DESTINATION_PATH, destinationPath)
                }
            }
            com.wirelessalien.zipxtract.helper.ServiceStartHelper.startForegroundServiceSafely(appContext, intent)
        }
    }
}