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


package com.wirelessalien.zipxtract.adapter

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.icu.text.DateFormat
import android.os.Build
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.request.RequestOptions
import com.wirelessalien.zipxtract.R
import com.wirelessalien.zipxtract.databinding.ItemFileBinding
import com.wirelessalien.zipxtract.helper.FileIconHelper
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.Date
import java.util.Locale

class FilePickerAdapter(
    private val context: Context,
    val files: ArrayList<File>,
    private var filteredFiles: List<File> = emptyList()
) :
    RecyclerView.Adapter<FilePickerAdapter.ViewHolder>() {

    interface ActionModeProvider {
        fun startActionMode(position: Int)
        fun toggleSelection(position: Int)
        fun getSelectedItemCount(): Int
        val actionMode: androidx.appcompat.view.ActionMode?
    }

    interface OnItemClickListener {
        fun onItemClick(file: File, filePath: String = file.absolutePath)
    }

    data class PickerFileMeta(
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long
    )

    private var onItemClickListener: OnItemClickListener? = null
    private var actionModeProvider: ActionModeProvider? = null

    private val selectedPaths = linkedSetOf<String>()
    private val fileMetaCache = HashMap<String, PickerFileMeta>()

    fun setActionModeProvider(provider: ActionModeProvider) {
        this.actionModeProvider = provider
    }

    fun toggleSelection(position: Int) {
        if (position !in filteredFiles.indices) return
        val path = filteredFiles[position].absolutePath
        if (!selectedPaths.remove(path)) {
            selectedPaths.add(path)
        }
        notifyItemChanged(position)
    }

    inner class ViewHolder(val binding: ItemFileBinding) : RecyclerView.ViewHolder(binding.root), View.OnClickListener {
        init {
            itemView.isClickable = true
            itemView.isFocusable = true
            itemView.setOnClickListener(this)
        }

        override fun onClick(v: View?) {
            val position = bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return

            val file = filteredFiles[position]
            val isDir = fileMetaCache[file.absolutePath]?.isDirectory ?: file.isDirectory
            if (isDir) {
                onItemClickListener?.onItemClick(file)
            } else {
                toggleSelection(position)
                (actionModeProvider ?: (context as? ActionModeProvider))?.toggleSelection(position)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemFileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val file = filteredFiles[position]
        val binding = holder.binding

        binding.fileName.text = file.name

        val meta = fileMetaCache[file.absolutePath]
        val isDir = meta?.isDirectory ?: false
        val size = meta?.size ?: 0L
        val lastModified = meta?.lastModified ?: 0L

        val dateFormat =
            DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault())
        val dateString = dateFormat.format(Date(lastModified))

        if (isDir) {
            val folderString = context.getString(R.string.folder)
            binding.fileSize.text = String.format("%s \u2022 %s", folderString, dateString)
        } else {
            val sizeString = bytesToString(size)
            binding.fileSize.text = String.format("%s \u2022 %s", sizeString, dateString)
        }

        FileIconHelper.bindFileIcon(
            cardView = binding.cardView,
            fileIcon = binding.fileIcon,
            fileExtension = binding.fileExtension,
            name = file.name,
            isDirectory = isDir,
            file = file
        )

        if (selectedPaths.contains(file.absolutePath)) {
            binding.checkIcon.visibility = View.VISIBLE

            val typedValue = TypedValue()
            context.theme.resolveAttribute(
                com.google.android.material.R.attr.colorSurfaceContainerHighest,
                typedValue,
                true
            )

            val color = if (typedValue.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
                typedValue.data
            } else {
                ContextCompat.getColor(context, typedValue.resourceId)
            }

            binding.linearLayout.background = AppCompatResources.getDrawable(context, R.drawable.item_background_3)
            binding.linearLayout.backgroundTintList = ColorStateList.valueOf(color)
        } else {
            binding.checkIcon.visibility = View.GONE
            binding.linearLayout.background = AppCompatResources.getDrawable(context, R.drawable.item_background_3)
            binding.linearLayout.backgroundTintList = null
        }
    }

    fun getSelectedItems(): List<File> {
        return files.filter { selectedPaths.contains(it.absolutePath) }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateFilesAndFilter(
        newFiles: ArrayList<File>,
        query: String? = null,
        metaMap: Map<String, PickerFileMeta> = emptyMap()
    ) {
        files.clear()
        files.addAll(newFiles)
        fileMetaCache.clear()
        fileMetaCache.putAll(metaMap)
        val validPaths = newFiles.mapTo(HashSet()) { it.absolutePath }
        selectedPaths.retainAll(validPaths)
        filter(query)
    }

    companion object {
        fun buildMetaMap(files: List<File>): Map<String, PickerFileMeta> {
            val map = HashMap<String, PickerFileMeta>(files.size)
            for (file in files) {
                val isDir = file.isDirectory
                val size = if (isDir) 0L else file.length()
                val lastModified = getFileTimeOfCreationStatic(file)
                map[file.absolutePath] = PickerFileMeta(isDir, size, lastModified)
            }
            return map
        }

        private fun getFileTimeOfCreationStatic(file: File): Long {
            return try {
                if (file.exists()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val attr = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                        attr.lastModifiedTime().toMillis()
                    } else {
                        file.lastModified()
                    }
                } else {
                    System.currentTimeMillis()
                }
            } catch (_: Exception) {
                0L
            }
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun filter(query: String?) {
        filteredFiles = if (!query.isNullOrBlank()) {
            files.filter { it.name.contains(query, ignoreCase = true) }
        } else {
            files
        }
        notifyDataSetChanged()
    }

    private fun getFileTimeOfCreation(file: File): Long {
        return try {
            if (file.exists()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val attr = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                    attr.lastModifiedTime().toMillis()
                } else {
                    file.lastModified()
                }
            } else {
                System.currentTimeMillis()
            }
        } catch (_: NoSuchFileException) {
            0L
        }
    }

    private fun bytesToString(bytes: Long): String {
        val kilobyte = 1024
        val megabyte = kilobyte * 1024
        val gigabyte = megabyte * 1024

        return when {
            bytes < kilobyte -> "$bytes B"
            bytes < megabyte -> String.format("%.2f KB", bytes.toFloat() / kilobyte)
            bytes < gigabyte -> String.format("%.2f MB", bytes.toFloat() / megabyte)
            else -> String.format("%.2f GB", bytes.toFloat() / gigabyte)
        }
    }

    override fun getItemCount(): Int {
        return filteredFiles.size
    }

    fun setOnItemClickListener(onItemClickListener: OnItemClickListener) {
        this.onItemClickListener = onItemClickListener
    }
}