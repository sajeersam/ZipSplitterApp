package com.zipsplitter.app.core

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OperationCancelledException : RuntimeException("Operation was cancelled")

class ArchiveEngine {

    companion object {
        const val BUFFER_SIZE = 128 * 1024 // 128 KB streaming buffer
        const val MIN_BINARY_CHUNK_BYTES = 1024L // 1 KB
        const val MIN_PKWARE_CHUNK_BYTES = 65_536L // 64 KB (PKWARE Zip4j spec minimum)
        private val BINARY_PART_REGEX = Regex("^(.*)\\.(\\d{3,5})$")
        private val PKWARE_PART_REGEX = Regex("^(.*)\\.[zZ](\\d{2,4})$")
    }

    /**
     * Compresses a list of files (preserving optional relative paths) into a single .zip file.
     */
    fun zipFiles(
        sources: List<ZipInputSource>,
        outputZipFile: File,
        compressionLevel: ZipCompressionLevel = ZipCompressionLevel.NORMAL,
        isCancelled: () -> Boolean = { false },
        onProgress: (ArchiveProgress) -> Unit = {}
    ): File {
        require(sources.isNotEmpty()) { "No files selected to zip." }
        outputZipFile.parentFile?.mkdirs()

        val validSources = sources.filter { it.file.exists() && it.file.isFile }
        require(validSources.isNotEmpty()) { "Selected files could not be read." }

        val totalBytes = validSources.sumOf { it.file.length() }.coerceAtLeast(1L)
        var processedBytes = 0L
        val usedEntryNames = mutableSetOf<String>()

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outputZipFile), BUFFER_SIZE)).use { zos ->
                zos.setLevel(toJavaZipLevel(compressionLevel))
                val buffer = ByteArray(BUFFER_SIZE)

                for (source in validSources) {
                    checkCancelled(isCancelled)
                    val entryName = deduplicateEntryName(normalizeEntryPath(source.relativePath), usedEntryNames)
                    usedEntryNames.add(entryName)

                    val entry = ZipEntry(entryName).apply {
                        time = source.file.lastModified()
                    }
                    zos.putNextEntry(entry)

                    BufferedInputStream(FileInputStream(source.file), BUFFER_SIZE).use { fis ->
                        var read: Int
                        while (fis.read(buffer).also { read = it } != -1) {
                            checkCancelled(isCancelled)
                            zos.write(buffer, 0, read)
                            processedBytes += read
                            val percent = ((processedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            onProgress(ArchiveProgress(percent, processedBytes, totalBytes, entryName))
                        }
                    }
                    zos.closeEntry()
                }
            }
            onProgress(ArchiveProgress(100, totalBytes, totalBytes, outputZipFile.name))
            return outputZipFile
        } catch (t: Throwable) {
            outputZipFile.delete()
            throw t
        }
    }

    /**
     * Creates a split archive directly from a list of input files.
     */
    fun zipAndSplitFiles(
        sources: List<ZipInputSource>,
        outputDir: File,
        archiveName: String,
        chunkSizeBytes: Long,
        splitFormat: SplitFormat,
        compressionLevel: ZipCompressionLevel = ZipCompressionLevel.NORMAL,
        tempDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (ArchiveProgress) -> Unit = {}
    ): List<File> {
        require(sources.isNotEmpty()) { "No files selected to zip." }
        validateChunkSize(chunkSizeBytes, splitFormat)
        outputDir.mkdirs()

        val cleanBase = FormatUtils.sanitizeFileName(archiveName.removeSuffix(".zip"), "archive")
        val finalZipName = "$cleanBase.zip"

        return when (splitFormat) {
            SplitFormat.BINARY_PARTS -> {
                val stagingZip = File(tempDir, finalZipName)
                tempDir.mkdirs()
                try {
                    zipFiles(
                        sources = sources,
                        outputZipFile = stagingZip,
                        compressionLevel = compressionLevel,
                        isCancelled = isCancelled
                    ) { p ->
                        onProgress(p.copy(percent = (p.percent * 70) / 100))
                    }

                    splitExistingFile(
                        inputFile = stagingZip,
                        outputDir = outputDir,
                        chunkSizeBytes = chunkSizeBytes,
                        splitFormat = SplitFormat.BINARY_PARTS,
                        tempDir = tempDir,
                        isCancelled = isCancelled
                    ) { p ->
                        onProgress(p.copy(percent = 70 + (p.percent * 30) / 100))
                    }
                } finally {
                    stagingZip.delete()
                }
            }

            SplitFormat.PKWARE_SPLIT_ZIP -> {
                createPkwareSplitZip(
                    sources = sources,
                    outputDir = outputDir,
                    zipFileName = finalZipName,
                    chunkSizeBytes = chunkSizeBytes,
                    compressionLevel = compressionLevel,
                    tempDir = tempDir,
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )
            }
        }
    }

    /**
     * Splits an existing file (typically a .zip file) into parts of at most chunkSizeBytes.
     */
    fun splitExistingFile(
        inputFile: File,
        outputDir: File,
        chunkSizeBytes: Long,
        splitFormat: SplitFormat = SplitFormat.BINARY_PARTS,
        tempDir: File? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (ArchiveProgress) -> Unit = {}
    ): List<File> {
        require(inputFile.exists() && inputFile.isFile) { "Input file does not exist." }
        require(inputFile.length() > 0L) { "Input file is empty." }
        validateChunkSize(chunkSizeBytes, splitFormat)
        outputDir.mkdirs()

        return when (splitFormat) {
            SplitFormat.BINARY_PARTS -> splitBinaryStream(
                inputFile = inputFile,
                outputDir = outputDir,
                chunkSizeBytes = chunkSizeBytes,
                isCancelled = isCancelled,
                onProgress = onProgress
            )

            SplitFormat.PKWARE_SPLIT_ZIP -> {
                val workRoot = tempDir ?: File(outputDir, ".tmp_split_${System.currentTimeMillis()}")
                val extractDir = File(workRoot, "repack_${System.currentTimeMillis()}")
                extractDir.mkdirs()
                try {
                    // Extract entries safely then repack into standard PKWARE split zip (.z01, .z02, ..., .zip)
                    unzipFile(
                        zipFile = inputFile,
                        destinationDir = extractDir,
                        isCancelled = isCancelled
                    ) { p ->
                        onProgress(p.copy(percent = (p.percent * 45) / 100))
                    }

                    val extractedFiles = collectFilesRecursively(extractDir)
                    require(extractedFiles.isNotEmpty()) { "ZIP archive contains no files to split." }

                    val cleanZipName = if (inputFile.name.lowercase(Locale.US).endsWith(".zip")) {
                        inputFile.name
                    } else {
                        "${inputFile.name}.zip"
                    }

                    createPkwareSplitZip(
                        sources = extractedFiles,
                        outputDir = outputDir,
                        zipFileName = cleanZipName,
                        chunkSizeBytes = chunkSizeBytes,
                        compressionLevel = ZipCompressionLevel.NORMAL,
                        tempDir = workRoot,
                        isCancelled = isCancelled
                    ) { p ->
                        onProgress(p.copy(percent = 45 + (p.percent * 55) / 100))
                    }
                } finally {
                    extractDir.deleteRecursively()
                }
            }
        }
    }

    private fun splitBinaryStream(
        inputFile: File,
        outputDir: File,
        chunkSizeBytes: Long,
        isCancelled: () -> Boolean,
        onProgress: (ArchiveProgress) -> Unit
    ): List<File> {
        val totalBytes = inputFile.length()
        val estimatedParts = FormatUtils.estimatePartCount(totalBytes, chunkSizeBytes)
        val digits = maxOf(3, estimatedParts.toString().length)
        val createdParts = mutableListOf<File>()
        val buffer = ByteArray(BUFFER_SIZE)
        var processedBytes = 0L
        var partIndex = 1

        try {
            BufferedInputStream(FileInputStream(inputFile), BUFFER_SIZE).use { input ->
                var bytesRemainingInPart = 0L
                var partOut: BufferedOutputStream? = null

                try {
                    while (true) {
                        checkCancelled(isCancelled)
                        val toRead = if (bytesRemainingInPart > 0L) {
                            minOf(buffer.size.toLong(), bytesRemainingInPart).toInt()
                        } else {
                            minOf(buffer.size.toLong(), chunkSizeBytes).toInt()
                        }

                        val read = input.read(buffer, 0, toRead)
                        if (read == -1) break

                        if (partOut == null || bytesRemainingInPart == 0L) {
                            partOut?.flush()
                            partOut?.close()
                            val partSuffix = String.format(Locale.US, "%0${digits}d", partIndex)
                            val partFile = File(outputDir, "${inputFile.name}.$partSuffix")
                            createdParts.add(partFile)
                            partOut = BufferedOutputStream(FileOutputStream(partFile), BUFFER_SIZE)
                            bytesRemainingInPart = chunkSizeBytes
                            partIndex++
                        }

                        partOut.write(buffer, 0, read)
                        bytesRemainingInPart -= read
                        processedBytes += read

                        val percent = ((processedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        onProgress(
                            ArchiveProgress(
                                percent = percent,
                                processedBytes = processedBytes,
                                totalBytes = totalBytes,
                                currentItem = createdParts.last().name
                            )
                        )
                    }
                } finally {
                    partOut?.flush()
                    partOut?.close()
                }
            }
            onProgress(ArchiveProgress(100, totalBytes, totalBytes, createdParts.lastOrNull()?.name ?: ""))
            return createdParts
        } catch (t: Throwable) {
            createdParts.forEach { it.delete() }
            throw t
        }
    }

    private fun createPkwareSplitZip(
        sources: List<ZipInputSource>,
        outputDir: File,
        zipFileName: String,
        chunkSizeBytes: Long,
        compressionLevel: ZipCompressionLevel,
        tempDir: File,
        isCancelled: () -> Boolean,
        onProgress: (ArchiveProgress) -> Unit
    ): List<File> {
        val stagingRoot = File(tempDir, "pkware_stage_${System.currentTimeMillis()}")
        stagingRoot.mkdirs()
        val masterZip = File(outputDir, zipFileName)
        val createdFiles = mutableListOf<File>()

        try {
            val totalBytes = sources.sumOf { it.file.length() }.coerceAtLeast(1L)
            var stagedBytes = 0L
            val usedNames = mutableSetOf<String>()

            // Stage directory structure so zip4j preserves relative paths cleanly
            val stagedFiles = mutableListOf<File>()
            for (src in sources) {
                checkCancelled(isCancelled)
                val rel = deduplicateEntryName(normalizeEntryPath(src.relativePath), usedNames)
                usedNames.add(rel)
                val target = File(stagingRoot, rel)
                validateZipSlip(stagingRoot, target)
                target.parentFile?.mkdirs()
                src.file.copyTo(target, overwrite = true)
                stagedFiles.add(target)
                stagedBytes += src.file.length()
                val percent = ((stagedBytes * 40L) / totalBytes).toInt().coerceIn(0, 40)
                onProgress(ArchiveProgress(percent, stagedBytes, totalBytes, rel))
            }

            checkCancelled(isCancelled)
            val zipParams = ZipParameters().apply {
                compressionMethod = if (compressionLevel == ZipCompressionLevel.STORE) {
                    CompressionMethod.STORE
                } else {
                    CompressionMethod.DEFLATE
                }
                this.compressionLevel = toZip4jLevel(compressionLevel)
            }

            val zf = ZipFile(masterZip)
            val topLevelEntries = stagingRoot.listFiles()?.toList().orEmpty()
            val filesOnly = topLevelEntries.filter { it.isFile }
            val dirsOnly = topLevelEntries.filter { it.isDirectory }

            if (dirsOnly.isEmpty()) {
                zf.createSplitZipFile(filesOnly, zipParams, true, chunkSizeBytes)
            } else {
                // Zip4j createSplitZipFileFromFolder handles nested folders + files cleanly
                zipParams.isIncludeRootFolder = false
                zf.createSplitZipFileFromFolder(stagingRoot, zipParams, true, chunkSizeBytes)
            }

            checkCancelled(isCancelled)
            val splitList = zf.splitZipFiles
            createdFiles.addAll(sortSplitParts(splitList))
            onProgress(ArchiveProgress(100, totalBytes, totalBytes, masterZip.name))
            return createdFiles
        } catch (t: Throwable) {
            createdFiles.forEach { it.delete() }
            masterZip.delete()
            // Clean up any leftover .z01/.z02 matching this base name
            val basePrefix = zipFileName.removeSuffix(".zip")
            outputDir.listFiles()?.filter {
                it.name.startsWith("$basePrefix.z") || it.name == zipFileName
            }?.forEach { it.delete() }
            throw t
        } finally {
            stagingRoot.deleteRecursively()
        }
    }

    /**
     * Lists entries in a ZIP archive (supports single .zip or PKWARE split .zip).
     */
    fun listZipEntries(zipFile: File): List<ZipEntryInfo> {
        require(zipFile.exists() && zipFile.isFile) { "ZIP file does not exist." }
        val zf = ZipFile(zipFile)
        if (!zf.isValidZipFile) {
            throw IOException("Selected file is not a valid ZIP archive.")
        }
        return zf.fileHeaders.map { header ->
            ZipEntryInfo(
                name = header.fileName,
                compressedSize = header.compressedSize,
                uncompressedSize = header.uncompressedSize,
                isDirectory = header.isDirectory
            )
        }
    }

    /**
     * Extracts a ZIP archive (single .zip or PKWARE split .zip with sibling .z01/.z02 files)
     * with Zip Slip path traversal protection.
     */
    fun unzipFile(
        zipFile: File,
        destinationDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (ArchiveProgress) -> Unit = {}
    ): List<File> {
        require(zipFile.exists() && zipFile.isFile) { "ZIP file does not exist." }
        destinationDir.mkdirs()

        val zf = ZipFile(zipFile)
        if (!zf.isValidZipFile) {
            throw IOException("Selected file is not a valid ZIP archive.")
        }

        val headers = zf.fileHeaders
        val totalBytes = headers.filter { !it.isDirectory }.sumOf { it.uncompressedSize }.coerceAtLeast(1L)
        var processedBytes = 0L
        val extractedFiles = mutableListOf<File>()
        val buffer = ByteArray(BUFFER_SIZE)

        try {
            for (header in headers) {
                checkCancelled(isCancelled)
                val outFile = File(destinationDir, header.fileName)
                validateZipSlip(destinationDir, outFile)

                if (header.isDirectory) {
                    outFile.mkdirs()
                    continue
                }

                outFile.parentFile?.mkdirs()
                zf.getInputStream(header).use { input ->
                    BufferedOutputStream(FileOutputStream(outFile), BUFFER_SIZE).use { output ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            checkCancelled(isCancelled)
                            output.write(buffer, 0, read)
                            processedBytes += read
                            val percent = ((processedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            onProgress(ArchiveProgress(percent, processedBytes, totalBytes, header.fileName))
                        }
                    }
                }
                extractedFiles.add(outFile)
            }
            onProgress(ArchiveProgress(100, totalBytes, totalBytes, destinationDir.name))
            return extractedFiles
        } catch (t: Throwable) {
            if (t is OperationCancelledException) {
                extractedFiles.forEach { it.delete() }
            }
            throw t
        }
    }

    /**
     * Detects whether a group of split files uses PKWARE (.z01/.zip) or Binary (.zip.001/.002) naming.
     */
    fun detectSplitType(files: List<File>): SplitFormat {
        val hasPkwarePart = files.any { PKWARE_PART_REGEX.matches(it.name) }
        val hasZipMaster = files.any { it.name.lowercase(Locale.US).endsWith(".zip") }
        return if (hasPkwarePart && hasZipMaster) {
            SplitFormat.PKWARE_SPLIT_ZIP
        } else {
            SplitFormat.BINARY_PARTS
        }
    }

    /**
     * Sorts split part files into exact assembly order:
     * - Binary parts: .001, .002, ..., .010 (numeric sort)
     * - PKWARE split parts: .z01, .z02, ..., .zip (master .zip last)
     */
    fun sortSplitParts(files: List<File>): List<File> {
        val format = detectSplitType(files)
        return when (format) {
            SplitFormat.PKWARE_SPLIT_ZIP -> {
                files.sortedWith(compareBy<File>(
                    { if (it.name.lowercase(Locale.US).endsWith(".zip")) 1 else 0 },
                    { file ->
                        val match = PKWARE_PART_REGEX.matchEntire(file.name)
                        match?.groupValues?.get(2)?.toIntOrNull() ?: Int.MAX_VALUE
                    },
                    { it.name.lowercase(Locale.US) }
                ))
            }

            SplitFormat.BINARY_PARTS -> {
                files.sortedWith(compareBy<File>(
                    { file ->
                        val match = BINARY_PART_REGEX.matchEntire(file.name)
                        match?.groupValues?.get(2)?.toIntOrNull() ?: Int.MAX_VALUE
                    },
                    { it.name.lowercase(Locale.US) }
                ))
            }
        }
    }

    /**
     * Infers the reconstructed original filename from split parts (e.g., photos.zip.001 -> photos.zip).
     */
    fun inferMergedFileName(partFiles: List<File>): String {
        val sorted = sortSplitParts(partFiles)
        val format = detectSplitType(sorted)
        if (format == SplitFormat.PKWARE_SPLIT_ZIP) {
            val zipMaster = sorted.firstOrNull { it.name.lowercase(Locale.US).endsWith(".zip") }
            if (zipMaster != null) return zipMaster.name
        }
        val first = sorted.firstOrNull()?.name ?: return "merged.zip"
        val match = BINARY_PART_REGEX.matchEntire(first)
        if (match != null) {
            return match.groupValues[1]
        }
        return if (first.lowercase(Locale.US).endsWith(".zip")) first else "$first.zip"
    }

    /**
     * Merges split parts (.zip.001/.002... OR .z01/.z02.../.zip) back into a single .zip file.
     */
    fun mergeParts(
        partFiles: List<File>,
        outputFile: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (ArchiveProgress) -> Unit = {}
    ): File {
        require(partFiles.isNotEmpty()) { "No split part files provided." }
        outputFile.parentFile?.mkdirs()

        val sorted = sortSplitParts(partFiles)
        val format = detectSplitType(sorted)

        if (format == SplitFormat.PKWARE_SPLIT_ZIP) {
            val masterZip = sorted.firstOrNull { it.name.lowercase(Locale.US).endsWith(".zip") }
                ?: throw IOException("Missing master .zip file for PKWARE split archive.")
            val totalBytes = sorted.sumOf { it.length() }.coerceAtLeast(1L)
            onProgress(ArchiveProgress(15, 0L, totalBytes, masterZip.name))
            checkCancelled(isCancelled)
            try {
                ZipFile(masterZip).mergeSplitFiles(outputFile)
                checkCancelled(isCancelled)
                onProgress(ArchiveProgress(100, totalBytes, totalBytes, outputFile.name))
                return outputFile
            } catch (t: Throwable) {
                outputFile.delete()
                throw t
            }
        }

        val totalBytes = sorted.sumOf { it.length() }.coerceAtLeast(1L)
        var processedBytes = 0L
        val buffer = ByteArray(BUFFER_SIZE)

        try {
            BufferedOutputStream(FileOutputStream(outputFile), BUFFER_SIZE).use { out ->
                for (part in sorted) {
                    checkCancelled(isCancelled)
                    BufferedInputStream(FileInputStream(part), BUFFER_SIZE).use { input ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            checkCancelled(isCancelled)
                            out.write(buffer, 0, read)
                            processedBytes += read
                            val percent = ((processedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            onProgress(ArchiveProgress(percent, processedBytes, totalBytes, part.name))
                        }
                    }
                }
            }
            onProgress(ArchiveProgress(100, totalBytes, totalBytes, outputFile.name))
            return outputFile
        } catch (t: Throwable) {
            outputFile.delete()
            throw t
        }
    }

    /**
     * Merges split parts and immediately extracts their contents into destinationDir.
     */
    fun mergeAndUnzip(
        partFiles: List<File>,
        destinationDir: File,
        tempDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (ArchiveProgress) -> Unit = {}
    ): List<File> {
        require(partFiles.isNotEmpty()) { "No split part files provided." }
        val sorted = sortSplitParts(partFiles)
        val format = detectSplitType(sorted)

        if (format == SplitFormat.PKWARE_SPLIT_ZIP) {
            val masterZip = sorted.firstOrNull { it.name.lowercase(Locale.US).endsWith(".zip") }
                ?: throw IOException("Missing master .zip file for PKWARE split archive.")
            // Zip4j natively extracts PKWARE split archives directly from the master .zip
            return unzipFile(masterZip, destinationDir, isCancelled, onProgress)
        }

        tempDir.mkdirs()
        val mergedZip = File(tempDir, "merged_${System.currentTimeMillis()}.zip")
        return try {
            mergeParts(sorted, mergedZip, isCancelled) { p ->
                onProgress(p.copy(percent = (p.percent * 50) / 100))
            }
            unzipFile(mergedZip, destinationDir, isCancelled) { p ->
                onProgress(p.copy(percent = 50 + (p.percent * 50) / 100))
            }
        } finally {
            mergedZip.delete()
        }
    }

    private fun validateChunkSize(chunkSizeBytes: Long, splitFormat: SplitFormat) {
        val minRequired = if (splitFormat == SplitFormat.PKWARE_SPLIT_ZIP) {
            MIN_PKWARE_CHUNK_BYTES
        } else {
            MIN_BINARY_CHUNK_BYTES
        }
        require(chunkSizeBytes >= minRequired) {
            "Split size must be at least ${FormatUtils.formatFileSize(minRequired)}."
        }
    }

    private fun validateZipSlip(destinationDir: File, targetFile: File) {
        val canonicalDest = destinationDir.canonicalPath
        val canonicalTarget = targetFile.canonicalPath
        val prefix = if (canonicalDest.endsWith(File.separator)) canonicalDest else "$canonicalDest${File.separator}"
        if (canonicalTarget != canonicalDest && !canonicalTarget.startsWith(prefix)) {
            throw SecurityException("Blocked unsafe ZIP entry path (Zip Slip): ${targetFile.path}")
        }
    }

    private fun collectFilesRecursively(rootDir: File): List<ZipInputSource> {
        val results = mutableListOf<ZipInputSource>()
        val rootPath = rootDir.canonicalPath
        rootDir.walkTopDown().filter { it.isFile }.forEach { file ->
            val rel = file.canonicalPath
                .removePrefix(rootPath)
                .removePrefix(File.separator)
                .replace(File.separatorChar, '/')
            results.add(ZipInputSource(file, rel))
        }
        return results
    }

    private fun normalizeEntryPath(path: String): String {
        return path.replace('\\', '/')
            .trimStart('/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/")
            .ifBlank { "file" }
    }

    private fun deduplicateEntryName(candidate: String, used: Set<String>): String {
        if (candidate !in used) return candidate
        val lastSlash = candidate.lastIndexOf('/')
        val dir = if (lastSlash >= 0) candidate.substring(0, lastSlash + 1) else ""
        val fileName = if (lastSlash >= 0) candidate.substring(lastSlash + 1) else candidate
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var counter = 1
        while (true) {
            val next = "$dir${base}_$counter$ext"
            if (next !in used) return next
            counter++
        }
    }

    private fun toJavaZipLevel(level: ZipCompressionLevel): Int = when (level) {
        ZipCompressionLevel.STORE -> 0
        ZipCompressionLevel.FAST -> 1
        ZipCompressionLevel.NORMAL -> 6
        ZipCompressionLevel.MAXIMUM -> 9
    }

    private fun toZip4jLevel(level: ZipCompressionLevel): CompressionLevel = when (level) {
        ZipCompressionLevel.STORE -> CompressionLevel.NO_COMPRESSION
        ZipCompressionLevel.FAST -> CompressionLevel.FASTEST
        ZipCompressionLevel.NORMAL -> CompressionLevel.NORMAL
        ZipCompressionLevel.MAXIMUM -> CompressionLevel.MAXIMUM
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw OperationCancelledException()
    }
}
