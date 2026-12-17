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
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ActionMode
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.ColorUtils
import androidx.core.view.MenuHost
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.commit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.search.SearchView
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.adapter.QuickSearchResultAdapter
import com.wirelessalien.zipxtract.constant.ServiceConstants
import com.wirelessalien.zipxtract.databinding.ActivityMainBinding
import com.wirelessalien.zipxtract.databinding.DialogCrashLogBinding
import com.wirelessalien.zipxtract.fragment.ArchiveFragment
import com.wirelessalien.zipxtract.fragment.MainFragment
import com.wirelessalien.zipxtract.helper.FileUtils
import com.wirelessalien.zipxtract.helper.MimeTypeHelper
import com.wirelessalien.zipxtract.helper.SearchHistoryManager
import com.wirelessalien.zipxtract.helper.Searchable
import com.wirelessalien.zipxtract.helper.StorageHelper
import com.wirelessalien.zipxtract.model.FileItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.IOException


class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var searchHistoryManager: SearchHistoryManager
    private lateinit var quickSearchResultAdapter: QuickSearchResultAdapter
    private var isSearchSubmitted = false
    private var searchJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var suppressTabSelectionLoad = false
    private var currentFilterType: String? = null
    private lateinit var callback: OnBackPressedCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        searchHistoryManager = SearchHistoryManager(this)
        setupSearchView()

        val menuHost: MenuHost = this
        menuHost.addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                menuInflater.inflate(R.menu.menu_main, menu)
            }

            override fun onPrepareMenu(menu: Menu) {
                val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this@MainActivity)
                val sortBy = sharedPreferences.getString("sortBy", "SORT_BY_NAME")
                val sortAscending = sharedPreferences.getBoolean("sortAscending", true)

                val sortById = when (sortBy) {
                    "SORT_BY_SIZE" -> R.id.menu_sort_by_size
                    "SORT_BY_MODIFIED" -> R.id.menu_sort_by_time_of_creation
                    "SORT_BY_EXTENSION" -> R.id.menu_sort_by_extension
                    else -> R.id.menu_sort_by_name
                }
                menu.findItem(sortById)?.isChecked = true

                val orderId = if (sortAscending) R.id.menu_sort_ascending else R.id.menu_sort_descending
                menu.findItem(orderId)?.isChecked = true
            }

            override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                if (menuItem.itemId == R.id.menu_search) {
                    binding.searchView.show()
                    return true
                }

                val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this@MainActivity)
                var isHandled = true
                sharedPreferences.edit {
                    when (menuItem.itemId) {
                        R.id.menu_sort_by_name -> putString("sortBy", "SORT_BY_NAME")
                        R.id.menu_sort_by_size -> putString("sortBy", "SORT_BY_SIZE")
                        R.id.menu_sort_by_time_of_creation -> putString("sortBy", "SORT_BY_MODIFIED")
                        R.id.menu_sort_by_extension -> putString("sortBy", "SORT_BY_EXTENSION")
                        R.id.menu_sort_ascending -> putBoolean("sortAscending", true)
                        R.id.menu_sort_descending -> putBoolean("sortAscending", false)
                        R.id.menu_settings -> {
                            val intent = Intent(this@MainActivity, SettingsActivity::class.java)
                            startActivity(intent)
                        }
                        else -> isHandled = false
                    }
                }

                if (isHandled && menuItem.itemId != R.id.menu_settings) {
                    menuItem.isChecked = true
                    val fragment = supportFragmentManager.findFragmentById(R.id.container)
                    if (fragment is MainFragment) {
                        fragment.updateAdapterWithFullList()
                    } else if (fragment is ArchiveFragment) {
                        fragment.updateAdapterWithFullList()
                    }
                    return true
                }
                return isHandled
            }
        }, this, Lifecycle.State.RESUMED)

        callback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (binding.searchView.isShowing) {
                    binding.searchView.hide()
                } else {
                    val fragment = supportFragmentManager.findFragmentById(R.id.container)
                    if (fragment is Searchable && !fragment.getCurrentSearchQuery().isNullOrEmpty()) {
                        fragment.onSearch("", isExitingSearch = true)
                        updateBackCallbackState()
                    } else if (supportFragmentManager.backStackEntryCount > 0) {
                        supportFragmentManager.popBackStack()
                    } else if (binding.tabLayout.selectedTabPosition != 0) {
                        binding.tabLayout.getTabAt(0)?.select()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, callback)

        binding.searchView.addTransitionListener { _, _, newState ->
            if (newState === SearchView.TransitionState.SHOWING) {
                callback.isEnabled = true
            } else if (newState === SearchView.TransitionState.HIDING) {
                if (isSearchSubmitted) {
                    callback.isEnabled = true
                } else {
                    updateBackCallbackState()
                    val fragment = supportFragmentManager.findFragmentById(R.id.container)
                    if (fragment is Searchable) {
                        fragment.onSearch("", isExitingSearch = true)
                    }
                }
            }
        }

        supportFragmentManager.addOnBackStackChangedListener {
            updateBackCallbackState()
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val crashLogFile = File(cacheDir, "Crash_Log.txt")
            if (!crashLogFile.exists()) return@launch
            val crashLogText = try {
                crashLogFile.readText()
            } catch (e: IOException) {
                e.printStackTrace()
                return@launch
            }
            crashLogFile.delete()
            if (crashLogText.isBlank()) return@launch

            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val dialogBinding = DialogCrashLogBinding.inflate(layoutInflater)
                dialogBinding.crashLogText.text = crashLogText

                MaterialAlertDialogBuilder(this@MainActivity, R.style.MaterialDialog)
                    .setTitle(getString(R.string.crash_log))
                    .setView(dialogBinding.root)
                    .setPositiveButton(getString(R.string.copy_text)) { _, _ ->
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("ZipXtract Crash Log", crashLogText)
                        clipboard.setPrimaryClip(clip)
                        Toast.makeText(this@MainActivity, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(getString(R.string.close), null)
                    .show()
            }
        }

        setSupportActionBar(binding.toolbar)

        binding.tabLayout.addTab(binding.tabLayout.newTab().setText(R.string.home))
        binding.tabLayout.addTab(binding.tabLayout.newTab().setText(R.string.archive))

        binding.tabLayout.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                if (suppressTabSelectionLoad) {
                    updateBackCallbackState()
                    return
                }
                if (supportFragmentManager.backStackEntryCount > 0) {
                    supportFragmentManager.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
                }
                when (tab.position) {
                    0 -> {
                        val currentFragment = supportFragmentManager.findFragmentById(R.id.container)
                        if (currentFragment !is MainFragment) {
                            loadFragment(MainFragment())
                        }
                    }
                    1 -> {
                        val currentFragment = supportFragmentManager.findFragmentById(R.id.container)
                        if (currentFragment !is ArchiveFragment) {
                            loadFragment(ArchiveFragment())
                        }
                    }
                }
                updateBackCallbackState()
            }

            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                if (tab.position == 0) {
                    if (supportFragmentManager.backStackEntryCount > 0) {
                        supportFragmentManager.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
                    }
                }
            }
        })

        if (savedInstanceState == null) {
            loadFragment(MainFragment())
            handleIntent()
        } else {
            val restored = supportFragmentManager.findFragmentById(R.id.container)
            if (restored is ArchiveFragment) {
                suppressTabSelectionLoad = true
                binding.tabLayout.getTabAt(1)?.select()
                suppressTabSelectionLoad = false
            }
        }

        updateBackCallbackState()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent()
    }

    override fun onResume() {
        super.onResume()
        com.wirelessalien.zipxtract.helper.ExtractionConflictBridge.showPendingConflictDialogs(this)
    }

    private fun setupSearchView() {
        binding.searchView.setupWithSearchBar(null)

        binding.searchHistoryRecyclerView.layoutManager = LinearLayoutManager(this)
        quickSearchResultAdapter = QuickSearchResultAdapter(
            mutableListOf(),
            onItemClick = { item ->
                when (item) {
                    is QuickSearchResultAdapter.SearchResultItem.HistoryItem -> {
                        binding.searchView.setText(item.query)
                        performSearch(item.query)
                    }
                    is QuickSearchResultAdapter.SearchResultItem.FileResultItem -> {
                        navigateToFile(item.fileItem)
                    }
                }
            },
            onDeleteHistoryClick = { query ->
                searchHistoryManager.removeHistory(query)
                refreshHistory()
            }
        )
        binding.searchHistoryRecyclerView.adapter = quickSearchResultAdapter
        binding.searchHistoryRecyclerView.clipToPadding = false
        ViewCompat.setOnApplyWindowInsetsListener(binding.searchHistoryRecyclerView) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, insets.bottom)
            windowInsets
        }

        refreshHistory()

        val filterTypes = listOf("All", "Archive", "Audio", "Video", "Document")
        val chipGroup = binding.searchView.findViewById<com.google.android.material.chip.ChipGroup>(R.id.chip_group_search_filter)
        if (chipGroup != null) {
            chipGroup.isSingleSelection = true
            chipGroup.isSelectionRequired = true
            filterTypes.forEach { type ->
                val chip = Chip(this).apply {
                    id = android.view.View.generateViewId()
                    text = type
                    isCheckable = true
                    isCheckedIconVisible = false
                }
                chipGroup.addView(chip)
                if (type == "All") {
                    chip.isChecked = true
                }
            }

            chipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
                if (checkedIds.isNotEmpty()) {
                    val checkedChip = group.findViewById<Chip>(checkedIds[0])
                    val type = checkedChip?.text?.toString() ?: "All"
                    currentFilterType = if (type == "All") null else type
                    val query = binding.searchView.text.toString()
                    if (query.isNotEmpty()) {
                        performFastSearch(query)
                    }
                }
            }
        }

        binding.searchView
            .editText
            .setOnEditorActionListener { v, _, _ ->
                val query = v.text.toString()
                performSearch(query)
                true
            }

        binding.searchView.editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s.toString()
                searchDebounceJob?.cancel()
                if (query.isNotEmpty()) {
                    searchDebounceJob = lifecycleScope.launch {
                        kotlinx.coroutines.delay(250)
                        performFastSearch(query)
                    }
                } else {
                    searchJob?.cancel()
                    refreshHistory()
                }
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        binding.searchView.addTransitionListener { _, _, newState ->
            if (newState == SearchView.TransitionState.SHOWN) {
                val fragment = supportFragmentManager.findFragmentById(R.id.container)
                if (fragment is Searchable) {
                    val currentQuery = fragment.getCurrentSearchQuery()
                    if (!currentQuery.isNullOrEmpty()) {
                        binding.searchView.setText(currentQuery)
                    } else {
                        refreshHistory()
                    }
                } else {
                    refreshHistory()
                }
            } else if (newState == SearchView.TransitionState.HIDDEN) {
                binding.searchView.setText("")
            }
        }
    }

    private fun refreshHistory() {
        val historyItems = searchHistoryManager.getHistory().map {
            QuickSearchResultAdapter.SearchResultItem.HistoryItem(it)
        }
        quickSearchResultAdapter.updateList(historyItems)
    }

    private fun performFastSearch(query: String) {
        searchJob?.cancel()
        searchJob = lifecycleScope.launch(Dispatchers.IO) {
            val results = mutableListOf<FileItem>()
            val projection = arrayOf(
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.DISPLAY_NAME
            )
            val selection = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
            val selectionArgs = arrayOf("%$query%")
            val sortOrder = "${MediaStore.Files.FileColumns.DISPLAY_NAME} ASC"

            val queryUri = MediaStore.Files.getContentUri("external")

            try {
                contentResolver.query(
                    queryUri,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )?.use { cursor ->
                    val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)

                    while (cursor.moveToNext() && isActive) {
                        val filePath = cursor.getString(dataColumn)

                        if (filePath == null || StorageHelper.isAndroidDataDir(filePath, this@MainActivity)) {
                            continue
                        }

                        val file = File(filePath)
                        if (file.exists() && !file.name.startsWith(".")) {
                            if (shouldIncludeFile(file, currentFilterType)) {
                                results.add(FileItem.fromFile(file))
                                // To keep it responsive, limit to 50.
                                if (results.size >= 50) break
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }

            withContext(Dispatchers.Main) {
                val resultItems = results.map { QuickSearchResultAdapter.SearchResultItem.FileResultItem(it) }
                quickSearchResultAdapter.updateList(resultItems)
            }
        }
    }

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

    private fun navigateToFile(fileItem: FileItem) {
        binding.searchView.hide()
        val parentPath = fileItem.file.parent ?: return

        val fragment = supportFragmentManager.findFragmentById(R.id.container)
        if (fragment is MainFragment) {
            fragment.navigateToPathAndHighlight(parentPath, fileItem.file.absolutePath)
        } else {
            val mainFragment = MainFragment().apply {
                arguments = Bundle().apply {
                    putString(MainFragment.ARG_DIRECTORY_PATH, parentPath)
                    putString(MainFragment.ARG_HIGHLIGHT_FILE_PATH, fileItem.file.absolutePath)
                }
            }
            loadFragment(mainFragment)
            suppressTabSelectionLoad = true
            binding.tabLayout.getTabAt(0)?.select()
            suppressTabSelectionLoad = false
        }
    }

    private fun performSearch(query: String) {
        if (query.isNotBlank()) {
            searchHistoryManager.addHistory(query)
            isSearchSubmitted = true
            binding.searchView.hide()

            val fragment = supportFragmentManager.findFragmentById(R.id.container)
            if (fragment is Searchable) {
                fragment.onSearch(query, currentFilterType)
            }
            isSearchSubmitted = false
        }
    }

    private fun handleIntent() {
        val action = intent.action ?: return
        val isInternalAction = action == ACTION_CREATE_ARCHIVE ||
            action == ACTION_OPEN_DIRECTORY ||
            action == com.wirelessalien.zipxtract.helper.ExtractionConflictBridge.ACTION_RESOLVE_EXTRACTION_CONFLICT
        if (isInternalAction && intent.getStringExtra(EXTRA_INTERNAL_NONCE) != getOrCreateInternalNonce(this)) {
            return
        }

        when (action) {
            ACTION_CREATE_ARCHIVE -> {
                val jobId = intent.getStringExtra(ServiceConstants.EXTRA_JOB_ID)
                val archiveType = intent.getStringExtra(EXTRA_ARCHIVE_TYPE)
                val rawOutputDirPath = intent.getStringExtra(EXTRA_OUTPUT_DIR_PATH)
                val outputDirPath = if (!rawOutputDirPath.isNullOrBlank() &&
                    !FileUtils.isInsideDataDir(this, File(rawOutputDirPath))
                ) {
                    rawOutputDirPath
                } else {
                    null
                }
                if (jobId != null && archiveType != null) {
                    val mainFragment = MainFragment().apply {
                        arguments = Bundle().apply {
                            putString(MainFragment.ARG_JOB_ID, jobId)
                            putString(MainFragment.ARG_ARCHIVE_TYPE, archiveType)
                            if (outputDirPath != null) {
                                putString(MainFragment.ARG_OUTPUT_DIR_PATH, outputDirPath)
                            }
                        }
                    }
                    loadFragment(mainFragment)
                    suppressTabSelectionLoad = true
                    binding.tabLayout.getTabAt(0)?.select()
                    suppressTabSelectionLoad = false
                }
            }
            ACTION_OPEN_DIRECTORY -> {
                val directoryPath = intent.getStringExtra(EXTRA_DIRECTORY_PATH)
                if (directoryPath != null && !FileUtils.isInsideDataDir(this, File(directoryPath))) {
                    val mainFragment = MainFragment().apply {
                        arguments = Bundle().apply {
                            putString(MainFragment.ARG_DIRECTORY_PATH, directoryPath)
                        }
                    }
                    loadFragment(mainFragment)
                    suppressTabSelectionLoad = true
                    binding.tabLayout.getTabAt(0)?.select()
                    suppressTabSelectionLoad = false
                }
            }
            com.wirelessalien.zipxtract.helper.ExtractionConflictBridge.ACTION_RESOLVE_EXTRACTION_CONFLICT -> {
                val taskId = intent.getLongExtra(ServiceConstants.EXTRA_TASK_ID, 0L)
                if (taskId != 0L) {
                    com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
                        .getPendingRequest(taskId)
                        ?.let { request ->
                            com.wirelessalien.zipxtract.helper.ExtractionConflictBridge
                                .showConflictDialog(this, request)
                        }
                }
            }
        }
    }

    private fun updateBackCallbackState() {
        callback.isEnabled = binding.searchView.isShowing ||
                isSearchSubmitted ||
                binding.tabLayout.selectedTabPosition != 0 ||
                supportFragmentManager.backStackEntryCount > 0
    }

    fun selectTab(position: Int) {
        binding.tabLayout.getTabAt(position)?.select()
    }

    fun loadFragment(fragment: Fragment) {
        supportFragmentManager.commit {
            replace(R.id.container, fragment)
        }
    }

    override fun onSupportActionModeStarted(mode: ActionMode) {
        super.onSupportActionModeStarted(mode)
        updateStatusGuardColor()
    }

    override fun onSupportActionModeFinished(mode: ActionMode) {
        super.onSupportActionModeFinished(mode)
        val isNightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !isNightMode
    }

    private fun updateStatusGuardColor() {
        val actionModeColor = MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorSurfaceContainer,
            ContextCompat.getColor(this, R.color.md_theme_surfaceContainer)
        )
        val isLightColor = ColorUtils.calculateLuminance(actionModeColor) > 0.5
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = isLightColor

        fun applyColor() {
            try {
                var clazz: Class<*>? = delegate.javaClass
                while (clazz != null && clazz != Any::class.java) {
                    try {
                        val field = clazz.getDeclaredField("mStatusGuard")
                        field.isAccessible = true
                        val statusGuard = field.get(delegate) as? View
                        statusGuard?.setBackgroundColor(actionModeColor)
                        break
                    } catch (_: NoSuchFieldException) {
                        clazz = clazz.superclass
                    }
                }
            } catch (_: Exception) {
            }

            val statusBarHeight = ViewCompat.getRootWindowInsets(window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
            if (statusBarHeight > 0) {
                fun findAndColor(view: View) {
                    if (view.javaClass == View::class.java &&
                        view.id == View.NO_ID &&
                        view.layoutParams?.height == statusBarHeight
                    ) {
                        view.setBackgroundColor(actionModeColor)
                    }
                    if (view is ViewGroup) {
                        for (i in 0 until view.childCount) {
                            findAndColor(view.getChildAt(i))
                        }
                    }
                }
                findAndColor(window.decorView)
            }
        }

        applyColor()
        window.decorView.post { applyColor() }
    }

    companion object {
        const val ACTION_CREATE_ARCHIVE = "com.wirelessalien.zipxtract.ACTION_CREATE_ARCHIVE"
        const val EXTRA_ARCHIVE_TYPE = "com.wirelessalien.zipxtract.EXTRA_ARCHIVE_TYPE"
        const val EXTRA_OUTPUT_DIR_PATH = "com.wirelessalien.zipxtract.EXTRA_OUTPUT_DIR_PATH"
        const val ACTION_OPEN_DIRECTORY = "com.wirelessalien.zipxtract.ACTION_OPEN_DIRECTORY"
        const val EXTRA_DIRECTORY_PATH = "com.wirelessalien.zipxtract.EXTRA_DIRECTORY_PATH"
        private const val EXTRA_INTERNAL_NONCE = "com.wirelessalien.zipxtract.EXTRA_INTERNAL_NONCE"
        private const val INTERNAL_AUTH_PREFS = "internal_intent_auth"
        private const val KEY_INTERNAL_NONCE = "nonce"

        @Volatile
        private var cachedNonce: String? = null

        fun getOrCreateInternalNonce(context: android.content.Context): String {
            cachedNonce?.let { return it }
            return synchronized(this) {
                cachedNonce?.let { return it }
                val prefs = context.applicationContext.getSharedPreferences(
                    INTERNAL_AUTH_PREFS,
                    android.content.Context.MODE_PRIVATE
                )
                val existing = prefs.getString(KEY_INTERNAL_NONCE, null)
                val resolved = if (!existing.isNullOrBlank()) {
                    existing
                } else {
                    java.util.UUID.randomUUID().toString().also { generated ->
                        prefs.edit { putString(KEY_INTERNAL_NONCE, generated) }
                    }
                }
                cachedNonce = resolved
                resolved
            }
        }

        fun attachInternalNonce(context: android.content.Context, intent: Intent): Intent {
            return intent.putExtra(EXTRA_INTERNAL_NONCE, getOrCreateInternalNonce(context))
        }
    }
}