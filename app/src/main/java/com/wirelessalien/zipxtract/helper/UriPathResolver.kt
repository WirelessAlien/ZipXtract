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

package com.wirelessalien.zipxtract.helper

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File

object UriPathResolver {

    private const val AUTHORITY_EXTERNAL_STORAGE = "com.android.externalstorage.documents"
    private const val AUTHORITY_DOWNLOADS = "com.android.providers.downloads.documents"
    private const val AUTHORITY_MEDIA = "com.android.providers.media.documents"

    /**
     * Best-effort resolution of the parent directory on external storage for an incoming [Uri].
     * Returns `null` if the URI does not map to a verifiable, writable local directory
     * (e.g. cloud providers, app-private sandboxes, or opaque FileProvider paths).
     */
    fun resolveSourceDirectory(
        context: Context,
        uri: Uri,
        displayName: String? = null
    ): String? {
        val candidatePath = when {
            "file".equals(uri.scheme, ignoreCase = true) -> {
                uri.path?.let { File(it).parent }
            }
            "content".equals(uri.scheme, ignoreCase = true) -> {
                resolveContentUriDirectory(context, uri, displayName)
            }
            else -> null
        } ?: return null

        return validateDirectory(context, candidatePath)
    }

    /**
     * Resolves a common/first verifiable source directory for multiple incoming [Uri]s.
     */
    fun resolveSourceDirectory(
        context: Context,
        uris: List<Uri>
    ): String? {
        for (uri in uris) {
            val resolved = resolveSourceDirectory(context, uri)
            if (resolved != null) {
                return resolved
            }
        }
        return null
    }

    private fun resolveContentUriDirectory(
        context: Context,
        uri: Uri,
        displayName: String?
    ): String? {
        if (DocumentsContract.isDocumentUri(context, uri)) {
            val docId = try {
                DocumentsContract.getDocumentId(uri)
            } catch (_: Exception) {
                null
            }
            if (docId != null) {
                when (uri.authority) {
                    AUTHORITY_EXTERNAL_STORAGE -> {
                        val resolvedFile = resolveExternalStorageDocPath(
                            docId,
                            Environment.getExternalStorageDirectory().absolutePath
                        )
                        if (resolvedFile != null) {
                            return File(resolvedFile).parent
                        }
                    }
                    AUTHORITY_DOWNLOADS -> {
                        if (docId.startsWith("raw:")) {
                            return File(docId.removePrefix("raw:")).parent
                        }
                        val numericId = docId.removePrefix("msf:").toLongOrNull()
                        if (numericId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val downloadUri = ContentUris.withAppendedId(
                                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                numericId
                            )
                            queryMediaStoreDirectory(context, downloadUri)?.let { return it }
                        }
                    }
                    AUTHORITY_MEDIA -> {
                        val split = docId.split(":", limit = 2)
                        if (split.size == 2) {
                            val id = split[1].toLongOrNull()
                            val contentUri = when (split[0]) {
                                "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                                "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                                "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                                "document" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
                                } else null
                                else -> null
                            }
                            if (id != null && contentUri != null) {
                                val itemUri = ContentUris.withAppendedId(contentUri, id)
                                queryMediaStoreDirectory(context, itemUri)?.let { return it }
                            }
                        }
                    }
                }
            }
        }

        // Direct MediaStore / _data / RELATIVE_PATH query (works on many providers & legacy media URIs)
        queryMediaStoreDirectory(context, uri)?.let { return it }

        // Verified heuristic for FileProviders that embed /storage/... in their URI path
        val encodedPath = uri.encodedPath ?: uri.path
        if (!encodedPath.isNullOrEmpty()) {
            val decodedPath = try {
                Uri.decode(encodedPath)
            } catch (_: Exception) {
                encodedPath
            }
            val storageFilePath = extractStoragePathFromUriPath(decodedPath)
            if (storageFilePath != null) {
                val file = File(storageFilePath)
                if (file.exists()) {
                    return file.parent
                }
                val parent = file.parentFile
                if (parent != null && parent.isDirectory) {
                    if (displayName == null || File(parent, displayName).exists()) {
                        return parent.absolutePath
                    }
                }
            }
        }

        return null
    }

    private fun queryMediaStoreDirectory(context: Context, uri: Uri): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                context.contentResolver.query(
                    uri,
                    arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATA),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val dataIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                        if (dataIndex >= 0) {
                            val dataPath = cursor.getString(dataIndex)
                            if (!dataPath.isNullOrBlank()) {
                                val parent = File(dataPath).parent
                                if (parent != null && File(parent).isDirectory) {
                                    return parent
                                }
                            }
                        }
                        val relIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                        if (relIndex >= 0) {
                            val relPath = cursor.getString(relIndex)
                            if (!relPath.isNullOrBlank()) {
                                val dir = File(
                                    Environment.getExternalStorageDirectory(),
                                    relPath.trimEnd('/')
                                )
                                if (dir.isDirectory) {
                                    return dir.absolutePath
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Provider may reject projection columns like _data or relative_path
            }
        }

        return try {
            @Suppress("DEPRECATION")
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                if (idx >= 0 && cursor.moveToFirst()) {
                    val dataPath = cursor.getString(idx)
                    if (!dataPath.isNullOrBlank()) File(dataPath).parent else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun validateDirectory(context: Context, path: String): String? {
        return try {
            val dir = File(path)
            if (dir.isDirectory &&
                !FileUtils.isInsideDataDir(context, dir) &&
                dir.canWrite()
            ) {
                dir.canonicalPath
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun resolveExternalStorageDocPath(docId: String, primaryRoot: String): String? {
        val parts = docId.split(":", limit = 2)
        if (parts.size != 2) return null
        val type = parts[0]
        if (type.isBlank() ||
            type == "." ||
            type == ".." ||
            type.contains('/') ||
            type.contains('\\') ||
            type.contains('\u0000')
        ) {
            return null
        }

        val rawRelative = parts[1]
        if (rawRelative.contains('\u0000') || rawRelative.contains('\\')) {
            return null
        }

        val rawSegments = rawRelative.split('/')
        if (rawSegments.any { it == ".." }) {
            return null
        }
        val normalizedRelative = rawSegments
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")

        val storageRoot = when {
            type.equals("primary", ignoreCase = true) -> primaryRoot
            type.equals("home", ignoreCase = true) -> "$primaryRoot/${Environment.DIRECTORY_DOCUMENTS}"
            else -> "/storage/$type"
        }

        val rootFile = File(storageRoot)
        val targetFile = if (normalizedRelative.isEmpty()) rootFile else File(rootFile, normalizedRelative)
        return try {
            val canonicalRoot = rootFile.canonicalFile
            val canonicalTarget = targetFile.canonicalFile
            val rootPath = canonicalRoot.path
            val targetPath = canonicalTarget.path
            val rootPrefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
            val isContained = targetPath == rootPath || targetPath.startsWith(rootPrefix)
            if (!isContained) {
                null
            } else if (normalizedRelative.isEmpty()) {
                storageRoot
            } else {
                "$storageRoot/$normalizedRelative"
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun extractStoragePathFromUriPath(decodedUriPath: String): String? {
        if (decodedUriPath.contains('\u0000') || decodedUriPath.contains('\\')) {
            return null
        }
        val storageIndex = decodedUriPath.indexOf("/storage/")
        if (storageIndex >= 0) {
            val candidate = decodedUriPath.substring(storageIndex)
            val segments = candidate.split('/')
            if (segments.any { it == ".." }) {
                return null
            }
            val normalized = "/" + segments.filter { it.isNotEmpty() && it != "." }.joinToString("/")
            return if (normalized == "/storage" || normalized.startsWith("/storage/")) {
                normalized
            } else {
                null
            }
        }
        return null
    }
}
