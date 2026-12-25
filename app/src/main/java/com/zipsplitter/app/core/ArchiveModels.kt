package com.zipsplitter.app.core

import java.io.File
import java.util.Locale

enum class SizeUnit(val multiplierBytes: Long, val label: String) {
    KB(1024L, "KB"),
    MB(1024L * 1024L, "MB"),
    GB(1024L * 1024L * 1024L, "GB");

    fun toBytes(amount: Double): Long {
        if (amount <= 0.0 || amount.isNaN() || amount.isInfinite()) return 0L
        return (amount * multiplierBytes).toLong()
    }
}

enum class SplitFormat {
    /**
     * Lossless byte-level split producing archive.zip.001, archive.zip.002, ...
     * Exact file size limit per chunk, no recompression, compatible with 7-Zip, ZArchiver & this app.
     */
    BINARY_PARTS,

    /**
     * PKWARE multi-volume split ZIP producing archive.z01, archive.z02, ..., archive.zip.
     * Standard split ZIP format compatible with WinRAR, 7-Zip, ZArchiver & this app.
     */
    PKWARE_SPLIT_ZIP
}

enum class ZipCompressionLevel {
    STORE,
    FAST,
    NORMAL,
    MAXIMUM
}

data class ZipInputSource(
    val file: File,
    val relativePath: String
)

data class ArchiveProgress(
    val percent: Int,
    val processedBytes: Long,
    val totalBytes: Long,
    val currentItem: String = ""
)

data class ZipEntryInfo(
    val name: String,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val isDirectory: Boolean
)

data class OutputFileItem(
    val name: String,
    val sizeBytes: Long,
    val uriString: String? = null,
    val filePath: String? = null
)

data class OperationResult(
    val success: Boolean,
    val outputFiles: List<OutputFileItem> = emptyList(),
    val outputDirectoryLabel: String = "",
    val totalOutputBytes: Long = 0L,
    val errorMessage: String? = null
)

object FormatUtils {
    fun formatFileSize(bytes: Long): String {
        if (bytes < 0) return "0 B"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun estimatePartCount(totalBytes: Long, chunkSizeBytes: Long): Int {
        if (totalBytes <= 0L || chunkSizeBytes <= 0L) return 0
        return ((totalBytes + chunkSizeBytes - 1L) / chunkSizeBytes).toInt()
    }

    fun sanitizeFileName(rawName: String, fallback: String = "archive"): String {
        val cleaned = rawName.trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
        return cleaned.ifBlank { fallback }
    }
}
