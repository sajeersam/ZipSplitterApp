package com.zipsplitter.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zipsplitter.app.core.ArchiveEngine
import com.zipsplitter.app.core.FormatUtils
import com.zipsplitter.app.core.OperationCancelledException
import com.zipsplitter.app.core.OperationResult
import com.zipsplitter.app.core.SplitFormat
import com.zipsplitter.app.core.ZipCompressionLevel
import com.zipsplitter.app.core.ZipEntryInfo
import com.zipsplitter.app.core.ZipInputSource
import com.zipsplitter.app.storage.SelectedUriInfo
import com.zipsplitter.app.storage.StorageHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class MainUiState(
    val isRunning: Boolean = false,
    val progressPercent: Int = 0,
    val progressDetail: String = "",
    val lastResult: OperationResult? = null,
    val errorEvent: String? = null,
    val infoEvent: String? = null,

    // Destination folder
    val customOutputTreeUri: Uri? = null,
    val customOutputFolderName: String? = null,

    // Split tab
    val splitSourceFile: SelectedUriInfo? = null,

    // Zip tab
    val zipSelectedFiles: List<SelectedUriInfo> = emptyList(),
    val zipSelectedFolderUri: Uri? = null,
    val zipSelectedFolderName: String? = null,

    // Unzip tab
    val unzipSourceFile: SelectedUriInfo? = null,
    val unzipPreviewEntries: List<ZipEntryInfo> = emptyList(),

    // Join parts tab
    val selectedPartFiles: List<SelectedUriInfo> = emptyList(),
    val detectedPartsFormat: SplitFormat = SplitFormat.BINARY_PARTS
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = ArchiveEngine()
    private val storage = StorageHelper(application.applicationContext)

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    private val cancelFlag = AtomicBoolean(false)

    fun setOutputFolder(treeUri: Uri?) {
        val name = treeUri?.let { storage.getTreeFolderName(it) }
        _uiState.update {
            it.copy(customOutputTreeUri = treeUri, customOutputFolderName = name)
        }
    }

    fun setSplitSourceFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val info = storage.getUriInfo(uri)
            _uiState.update { it.copy(splitSourceFile = info) }
        }
    }

    fun addZipFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val newInfos = uris.map { storage.getUriInfo(it) }
            _uiState.update { state ->
                val existingUris = state.zipSelectedFiles.map { it.uri }.toSet()
                val merged = state.zipSelectedFiles + newInfos.filter { it.uri !in existingUris }
                state.copy(
                    zipSelectedFiles = merged,
                    zipSelectedFolderUri = null,
                    zipSelectedFolderName = null
                )
            }
        }
    }

    fun setZipFolder(treeUri: Uri) {
        val name = storage.getTreeFolderName(treeUri)
        _uiState.update {
            it.copy(
                zipSelectedFiles = emptyList(),
                zipSelectedFolderUri = treeUri,
                zipSelectedFolderName = name
            )
        }
    }

    fun clearZipSelection() {
        _uiState.update {
            it.copy(
                zipSelectedFiles = emptyList(),
                zipSelectedFolderUri = null,
                zipSelectedFolderName = null
            )
        }
    }

    fun setUnzipSourceFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val info = storage.getUriInfo(uri)
            _uiState.update { it.copy(unzipSourceFile = info, unzipPreviewEntries = emptyList()) }
            val tempDir = storage.createWorkDir("inspect")
            try {
                val staged = File(tempDir, info.displayName)
                storage.copyUriToFile(uri, staged)
                val entries = engine.listZipEntries(staged)
                _uiState.update { it.copy(unzipPreviewEntries = entries) }
            } catch (_: Throwable) {
                // Keep file selected even if preview inspection fails (error will surface on extract)
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    fun setPartFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val infos = uris.map { storage.getUriInfo(it) }
            applySortedPartInfos(infos)
        }
    }

    fun setPartsFromFolder(treeUri: Uri, emptyFolderError: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val found = storage.listSplitPartsFromFolder(treeUri)
            if (found.isEmpty()) {
                _uiState.update { it.copy(errorEvent = emptyFolderError) }
            } else {
                applySortedPartInfos(found)
            }
        }
    }

    private fun applySortedPartInfos(infos: List<SelectedUriInfo>) {
        val dummyFiles = infos.map { File(it.displayName) }
        val format = engine.detectSplitType(dummyFiles)
        val sortedNames = engine.sortSplitParts(dummyFiles).map { it.name }
        val byName = infos.groupBy { it.displayName }.mapValues { it.value.toMutableList() }
        val sortedInfos = sortedNames.mapNotNull { name -> byName[name]?.removeFirstOrNull() }
        _uiState.update {
            it.copy(
                selectedPartFiles = sortedInfos,
                detectedPartsFormat = format
            )
        }
    }

    fun clearPartFiles() {
        _uiState.update {
            it.copy(selectedPartFiles = emptyList(), detectedPartsFormat = SplitFormat.BINARY_PARTS)
        }
    }

    fun dismissResult() {
        _uiState.update { it.copy(lastResult = null) }
    }

    fun consumeMessages() {
        _uiState.update { it.copy(errorEvent = null, infoEvent = null) }
    }

    fun cancelActiveOperation() {
        cancelFlag.set(true)
        activeJob?.cancel()
    }

    fun runSplitOperation(
        chunkSizeBytes: Long,
        splitFormat: SplitFormat,
        preparingMsg: String,
        savingMsg: String,
        cancelledMsg: String
    ) {
        val sourceInfo = _uiState.value.splitSourceFile ?: return
        launchWork(cancelledMsg) {
            val workDir = storage.createWorkDir("split")
            try {
                updateProgress(2, preparingMsg)
                val stagedInput = File(workDir, sourceInfo.displayName)
                storage.copyUriToFile(sourceInfo.uri, stagedInput)

                val outStaging = File(workDir, "out").apply { mkdirs() }
                val tempSub = File(workDir, "tmp").apply { mkdirs() }
                val parts = engine.splitExistingFile(
                    inputFile = stagedInput,
                    outputDir = outStaging,
                    chunkSizeBytes = chunkSizeBytes,
                    splitFormat = splitFormat,
                    tempDir = tempSub,
                    isCancelled = { cancelFlag.get() }
                ) { p ->
                    val scaled = 10 + (p.percent * 75) / 100
                    updateProgress(scaled, "${p.currentItem} (${FormatUtils.formatFileSize(p.processedBytes)})")
                }

                updateProgress(88, savingMsg)
                val baseFolder = FormatUtils.sanitizeFileName(
                    sourceInfo.displayName.removeSuffix(".zip") + "_parts",
                    "split_parts"
                )
                val (label, exported) = storage.exportFilesToDestination(
                    files = parts,
                    sourceRoot = outStaging,
                    customTreeUri = _uiState.value.customOutputTreeUri,
                    subFolderName = baseFolder
                )
                completeSuccess(label, exported)
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    fun runZipOperation(
        archiveName: String,
        compressionLevel: ZipCompressionLevel,
        splitWhileZipping: Boolean,
        chunkSizeBytes: Long,
        splitFormat: SplitFormat,
        preparingMsg: String,
        savingMsg: String,
        cancelledMsg: String
    ) {
        val state = _uiState.value
        val selectedFiles = state.zipSelectedFiles
        val folderUri = state.zipSelectedFolderUri
        if (selectedFiles.isEmpty() && folderUri == null) return

        launchWork(cancelledMsg) {
            val workDir = storage.createWorkDir("zip")
            try {
                updateProgress(5, preparingMsg)
                val stageIn = File(workDir, "in").apply { mkdirs() }
                val sources: List<ZipInputSource> = if (folderUri != null) {
                    storage.stageDocumentTree(folderUri, stageIn)
                } else {
                    selectedFiles.mapIndexed { idx, info ->
                        if (cancelFlag.get()) throw OperationCancelledException()
                        val safeName = FormatUtils.sanitizeFileName(info.displayName, "file_$idx")
                        val staged = File(stageIn, "${idx}_$safeName")
                        storage.copyUriToFile(info.uri, staged)
                        ZipInputSource(staged, info.displayName)
                    }
                }

                val outStaging = File(workDir, "out").apply { mkdirs() }
                val tempSub = File(workDir, "tmp").apply { mkdirs() }
                val cleanBase = FormatUtils.sanitizeFileName(archiveName.removeSuffix(".zip"), "archive")
                val finalZipName = "$cleanBase.zip"

                val producedFiles: List<File> = if (splitWhileZipping) {
                    engine.zipAndSplitFiles(
                        sources = sources,
                        outputDir = outStaging,
                        archiveName = finalZipName,
                        chunkSizeBytes = chunkSizeBytes,
                        splitFormat = splitFormat,
                        compressionLevel = compressionLevel,
                        tempDir = tempSub,
                        isCancelled = { cancelFlag.get() }
                    ) { p ->
                        val scaled = 15 + (p.percent * 70) / 100
                        updateProgress(scaled, p.currentItem)
                    }
                } else {
                    val outZip = File(outStaging, finalZipName)
                    engine.zipFiles(
                        sources = sources,
                        outputZipFile = outZip,
                        compressionLevel = compressionLevel,
                        isCancelled = { cancelFlag.get() }
                    ) { p ->
                        val scaled = 15 + (p.percent * 70) / 100
                        updateProgress(scaled, p.currentItem)
                    }
                    listOf(outZip)
                }

                updateProgress(88, savingMsg)
                val subFolder = if (splitWhileZipping) "${cleanBase}_parts" else ""
                val (label, exported) = storage.exportFilesToDestination(
                    files = producedFiles,
                    sourceRoot = outStaging,
                    customTreeUri = _uiState.value.customOutputTreeUri,
                    subFolderName = subFolder
                )
                completeSuccess(label, exported)
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    fun runUnzipOperation(
        preparingMsg: String,
        savingMsg: String,
        cancelledMsg: String
    ) {
        val sourceInfo = _uiState.value.unzipSourceFile ?: return
        launchWork(cancelledMsg) {
            val workDir = storage.createWorkDir("unzip")
            try {
                updateProgress(5, preparingMsg)
                val stagedZip = File(workDir, sourceInfo.displayName)
                storage.copyUriToFile(sourceInfo.uri, stagedZip)

                val outStaging = File(workDir, "extracted").apply { mkdirs() }
                val extracted = engine.unzipFile(
                    zipFile = stagedZip,
                    destinationDir = outStaging,
                    isCancelled = { cancelFlag.get() }
                ) { p ->
                    val scaled = 15 + (p.percent * 70) / 100
                    updateProgress(scaled, p.currentItem)
                }

                updateProgress(88, savingMsg)
                val subFolder = FormatUtils.sanitizeFileName(
                    sourceInfo.displayName.removeSuffix(".zip"),
                    "extracted"
                )
                val (label, exported) = storage.exportFilesToDestination(
                    files = extracted,
                    sourceRoot = outStaging,
                    customTreeUri = _uiState.value.customOutputTreeUri,
                    subFolderName = subFolder
                )
                completeSuccess(label, exported)
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    fun runJoinPartsOperation(
        alsoUnzip: Boolean,
        preparingMsg: String,
        savingMsg: String,
        cancelledMsg: String
    ) {
        val parts = _uiState.value.selectedPartFiles
        if (parts.isEmpty()) return

        launchWork(cancelledMsg) {
            val workDir = storage.createWorkDir("join")
            try {
                updateProgress(5, preparingMsg)
                val partsDir = File(workDir, "parts").apply { mkdirs() }
                val stagedParts = parts.map { info ->
                    if (cancelFlag.get()) throw OperationCancelledException()
                    val dest = File(partsDir, info.displayName)
                    storage.copyUriToFile(info.uri, dest)
                    dest
                }

                val outStaging = File(workDir, "out").apply { mkdirs() }
                val tempSub = File(workDir, "tmp").apply { mkdirs() }
                val mergedName = engine.inferMergedFileName(stagedParts)
                val baseName = FormatUtils.sanitizeFileName(mergedName.removeSuffix(".zip"), "merged")

                val producedFiles: List<File> = if (alsoUnzip) {
                    engine.mergeAndUnzip(
                        partFiles = stagedParts,
                        destinationDir = outStaging,
                        tempDir = tempSub,
                        isCancelled = { cancelFlag.get() }
                    ) { p ->
                        val scaled = 15 + (p.percent * 70) / 100
                        updateProgress(scaled, p.currentItem)
                    }
                } else {
                    val mergedFile = File(outStaging, mergedName)
                    engine.mergeParts(
                        partFiles = stagedParts,
                        outputFile = mergedFile,
                        isCancelled = { cancelFlag.get() }
                    ) { p ->
                        val scaled = 15 + (p.percent * 70) / 100
                        updateProgress(scaled, p.currentItem)
                    }
                    listOf(mergedFile)
                }

                updateProgress(88, savingMsg)
                val subFolder = if (alsoUnzip) baseName else ""
                val (label, exported) = storage.exportFilesToDestination(
                    files = producedFiles,
                    sourceRoot = outStaging,
                    customTreeUri = _uiState.value.customOutputTreeUri,
                    subFolderName = subFolder
                )
                completeSuccess(label, exported)
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    private fun launchWork(cancelledMsg: String, block: suspend () -> Unit) {
        if (_uiState.value.isRunning) return
        cancelFlag.set(false)
        _uiState.update {
            it.copy(
                isRunning = true,
                progressPercent = 0,
                progressDetail = "",
                lastResult = null,
                errorEvent = null,
                infoEvent = null
            )
        }
        activeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (_: OperationCancelledException) {
                _uiState.update {
                    it.copy(isRunning = false, infoEvent = cancelledMsg)
                }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(isRunning = false, infoEvent = cancelledMsg)
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        errorEvent = t.localizedMessage ?: t.javaClass.simpleName
                    )
                }
            }
        }
    }

    private fun updateProgress(percent: Int, detail: String) {
        _uiState.update {
            it.copy(
                progressPercent = percent.coerceIn(0, 100),
                progressDetail = detail
            )
        }
    }

    private fun completeSuccess(folderLabel: String, exported: List<com.zipsplitter.app.core.OutputFileItem>) {
        val totalSize = exported.sumOf { it.sizeBytes }
        _uiState.update {
            it.copy(
                isRunning = false,
                progressPercent = 100,
                lastResult = OperationResult(
                    success = true,
                    outputFiles = exported,
                    outputDirectoryLabel = folderLabel,
                    totalOutputBytes = totalSize
                )
            )
        }
    }
}
