package com.zipsplitter.app.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.zipsplitter.app.core.OutputFileItem
import com.zipsplitter.app.core.ZipInputSource
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

data class SelectedUriInfo(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long
)

class StorageHelper(private val context: Context) {

    companion object {
        private const val BUFFER_SIZE = 128 * 1024
        const val DEFAULT_SUBFOLDER = "ZipSplitter"
    }

    fun getUriInfo(uri: Uri): SelectedUriInfo {
        var name = "file"
        var size = 0L
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    name = cursor.getString(nameIdx)
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
            }
        }
        if (name == "file") {
            val doc = DocumentFile.fromSingleUri(context, uri)
            if (doc?.name != null) name = doc.name!!
            if (size <= 0L && doc != null) size = doc.length()
        }
        return SelectedUriInfo(uri, name, size.coerceAtLeast(0L))
    }

    fun getTreeFolderName(treeUri: Uri): String {
        val doc = DocumentFile.fromTreeUri(context, treeUri)
        return doc?.name ?: treeUri.lastPathSegment ?: "Selected Folder"
    }

    fun createWorkDir(prefix: String): File {
        val dir = File(context.cacheDir, "${prefix}_${System.currentTimeMillis()}")
        dir.mkdirs()
        return dir
    }

    fun copyUriToFile(uri: Uri, targetFile: File): File {
        targetFile.parentFile?.mkdirs()
        context.contentResolver.openInputStream(uri)?.use { input ->
            BufferedOutputStream(FileOutputStream(targetFile), BUFFER_SIZE).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                }
            }
        } ?: throw IOException("Unable to read selected file.")
        return targetFile
    }

    /**
     * Copies a SAF folder tree into a local staging directory preserving relative paths.
     */
    fun stageDocumentTree(treeUri: Uri, stagingRoot: File): List<ZipInputSource> {
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("Unable to access selected folder.")
        val results = mutableListOf<ZipInputSource>()
        val rootName = rootDoc.name ?: "folder"

        fun walk(doc: DocumentFile, currentRelPath: String) {
            if (doc.isDirectory) {
                for (child in doc.listFiles()) {
                    val childName = child.name ?: continue
                    val nextPath = if (currentRelPath.isEmpty()) childName else "$currentRelPath/$childName"
                    walk(child, nextPath)
                }
            } else if (doc.isFile) {
                val target = File(stagingRoot, currentRelPath)
                copyUriToFile(doc.uri, target)
                results.add(ZipInputSource(target, currentRelPath))
            }
        }

        walk(rootDoc, rootName)
        return results
    }

    /**
     * Collects split part files from a SAF folder tree matching either .001/.002 or .z01/.zip.
     */
    fun listSplitPartsFromFolder(treeUri: Uri): List<SelectedUriInfo> {
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("Unable to access selected folder.")
        val partPattern = Regex(".*(\\.\\d{3,5}|\\.[zZ]\\d{2,4}|\\.zip)$", RegexOption.IGNORE_CASE)
        return rootDoc.listFiles()
            .filter { it.isFile && it.name != null && partPattern.matches(it.name!!) }
            .map { SelectedUriInfo(it.uri, it.name!!, it.length()) }
    }

    /**
     * Saves produced files (possibly in nested relative subdirectories under sourceRoot) to either
     * a user-chosen SAF tree folder or the default Downloads/ZipSplitter/<subFolderName> directory.
     */
    fun exportFilesToDestination(
        files: List<File>,
        sourceRoot: File?,
        customTreeUri: Uri?,
        subFolderName: String
    ): Pair<String, List<OutputFileItem>> {
        return if (customTreeUri != null) {
            exportToSafTree(files, sourceRoot, customTreeUri, subFolderName)
        } else {
            exportToDefaultDownloads(files, sourceRoot, subFolderName)
        }
    }

    private fun exportToSafTree(
        files: List<File>,
        sourceRoot: File?,
        treeUri: Uri,
        subFolderName: String
    ): Pair<String, List<OutputFileItem>> {
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("Cannot write to selected folder.")
        val targetFolder = if (subFolderName.isNotBlank()) {
            findOrCreateSubDir(rootDoc, subFolderName)
        } else {
            rootDoc
        }

        val exported = mutableListOf<OutputFileItem>()
        for (file in files) {
            if (!file.exists() || !file.isFile) continue
            val relPath = computeRelativePath(file, sourceRoot)
            val segments = relPath.split('/').filter { it.isNotBlank() }
            var currentDir = targetFolder
            for (i in 0 until segments.size - 1) {
                currentDir = findOrCreateSubDir(currentDir, segments[i])
            }
            val fileName = segments.lastOrNull() ?: file.name
            val mime = guessMimeType(fileName)

            // Remove existing file with same name to avoid "(1)" duplicates on retry
            currentDir.findFile(fileName)?.delete()
            val outDoc = currentDir.createFile(mime, fileName)
                ?: throw IOException("Failed to create $fileName in destination folder.")

            context.contentResolver.openOutputStream(outDoc.uri)?.use { out ->
                BufferedInputStream(FileInputStream(file), BUFFER_SIZE).use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        out.write(buffer, 0, read)
                    }
                }
            } ?: throw IOException("Cannot open output stream for $fileName.")

            exported.add(
                OutputFileItem(
                    name = relPath,
                    sizeBytes = file.length(),
                    uriString = outDoc.uri.toString(),
                    filePath = null
                )
            )
        }

        val label = buildString {
            append(rootDoc.name ?: "Selected Folder")
            if (subFolderName.isNotBlank()) {
                append("/")
                append(subFolderName)
            }
        }
        return label to exported
    }

    private fun exportToDefaultDownloads(
        files: List<File>,
        sourceRoot: File?,
        subFolderName: String
    ): Pair<String, List<OutputFileItem>> {
        val relativeBase = if (subFolderName.isNotBlank()) {
            "$DEFAULT_SUBFOLDER/$subFolderName"
        } else {
            DEFAULT_SUBFOLDER
        }

        val exported = mutableListOf<OutputFileItem>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            for (file in files) {
                if (!file.exists() || !file.isFile) continue
                val relPath = computeRelativePath(file, sourceRoot)
                val lastSlash = relPath.lastIndexOf('/')
                val nestedDir = if (lastSlash >= 0) relPath.substring(0, lastSlash) else ""
                val fileName = if (lastSlash >= 0) relPath.substring(lastSlash + 1) else relPath

                val fullRelativePath = buildString {
                    append(Environment.DIRECTORY_DOWNLOADS)
                    append("/")
                    append(relativeBase)
                    if (nestedDir.isNotBlank()) {
                        append("/")
                        append(nestedDir)
                    }
                }

                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, guessMimeType(fileName))
                    put(MediaStore.Downloads.RELATIVE_PATH, fullRelativePath)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }

                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Could not save $fileName to Downloads.")

                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        BufferedInputStream(FileInputStream(file), BUFFER_SIZE).use { input ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                out.write(buffer, 0, read)
                            }
                        }
                    } ?: throw IOException("Unable to write $fileName to Downloads.")

                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(itemUri, values, null, null)

                    exported.add(
                        OutputFileItem(
                            name = relPath,
                            sizeBytes = file.length(),
                            uriString = itemUri.toString(),
                            filePath = null
                        )
                    )
                } catch (t: Throwable) {
                    resolver.delete(itemUri, null, null)
                    throw t
                }
            }
            return "Downloads/$relativeBase" to exported
        } else {
            // API 24-28 fallback: save into app external files Downloads folder (no runtime permission needed)
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val targetRoot = File(baseDir, relativeBase).apply { mkdirs() }
            for (file in files) {
                if (!file.exists() || !file.isFile) continue
                val relPath = computeRelativePath(file, sourceRoot)
                val dest = File(targetRoot, relPath)
                dest.parentFile?.mkdirs()
                file.copyTo(dest, overwrite = true)
                val shareUri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    dest
                )
                exported.add(
                    OutputFileItem(
                        name = relPath,
                        sizeBytes = dest.length(),
                        uriString = shareUri.toString(),
                        filePath = dest.absolutePath
                    )
                )
            }
            return targetRoot.absolutePath to exported
        }
    }

    private fun findOrCreateSubDir(parent: DocumentFile, name: String): DocumentFile {
        val existing = parent.findFile(name)
        if (existing != null && existing.isDirectory) return existing
        return parent.createDirectory(name)
            ?: throw IOException("Could not create folder '$name'.")
    }

    private fun computeRelativePath(file: File, sourceRoot: File?): String {
        if (sourceRoot == null) return file.name
        val rootPath = sourceRoot.canonicalPath
        val filePath = file.canonicalPath
        return if (filePath.startsWith(rootPath)) {
            filePath.removePrefix(rootPath)
                .removePrefix(File.separator)
                .replace(File.separatorChar, '/')
                .ifBlank { file.name }
        } else {
            file.name
        }
    }

    private fun guessMimeType(fileName: String): String {
        val lower = fileName.lowercase()
        if (lower.endsWith(".zip")) return "application/zip"
        if (Regex(".*\\.(\\d{3,5}|z\\d{2,4})$").matches(lower)) return "application/octet-stream"
        val ext = fileName.substringAfterLast('.', "")
        if (ext.isNotBlank()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase())?.let { return it }
        }
        return "application/octet-stream"
    }
}
