package com.zipsplitter.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import com.zipsplitter.app.core.ArchiveEngine
import com.zipsplitter.app.core.FormatUtils
import com.zipsplitter.app.core.SizeUnit
import com.zipsplitter.app.core.SplitFormat
import com.zipsplitter.app.core.ZipCompressionLevel
import com.zipsplitter.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()

    companion object {
        private const val PREFS_NAME = "zipsplitter_prefs"
        private const val KEY_LANG = "app_lang"
    }

    // SAF Launchers
    private val pickOutputFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            takePersistablePermission(uri, write = true)
            viewModel.setOutputFolder(uri)
        }
    }

    private val pickZipToSplitLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            takePersistablePermission(uri, write = false)
            viewModel.setSplitSourceFile(uri)
        }
    }

    private val pickFilesToZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { takePersistablePermission(it, write = false) }
            viewModel.addZipFiles(uris)
        }
    }

    private val pickFolderToZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            takePersistablePermission(uri, write = false)
            viewModel.setZipFolder(uri)
        }
    }

    private val pickZipToUnzipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            takePersistablePermission(uri, write = false)
            viewModel.setUnzipSourceFile(uri)
        }
    }

    private val pickSplitPartsLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { takePersistablePermission(it, write = false) }
            viewModel.setPartFiles(uris)
        }
    }

    private val pickPartsFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            takePersistablePermission(uri, write = false)
            viewModel.setPartsFromFolder(uri, getString(R.string.err_no_parts_in_folder))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applySavedLanguageIfUnset()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupTopBarAndDestination()
        setupBottomNavigation()
        setupSplitPanel()
        setupZipPanel()
        setupUnzipPanel()
        setupProgressAndResultCard()
        observeUiState()
    }

    private fun applySavedLanguageIfUnset() {
        val currentLocales = AppCompatDelegate.getApplicationLocales()
        if (currentLocales.isEmpty) {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lang = prefs.getString(KEY_LANG, "ml") ?: "ml"
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
        }
    }

    private fun toggleLanguage() {
        val current = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val next = if (current.startsWith("ml")) "en" else "ml"
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANG, next)
            .apply()
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(next))
    }

    private fun setupTopBarAndDestination() {
        binding.btnLanguageToggle.setOnClickListener { toggleLanguage() }
        binding.btnChangeFolder.setOnClickListener { pickOutputFolderLauncher.launch(null) }
        binding.btnResetFolder.setOnClickListener { viewModel.setOutputFolder(null) }
    }

    private fun setupBottomNavigation() {
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            binding.panelSplit.root.visibility = if (item.itemId == R.id.nav_split) View.VISIBLE else View.GONE
            binding.panelZip.root.visibility = if (item.itemId == R.id.nav_zip) View.VISIBLE else View.GONE
            binding.panelUnzip.root.visibility = if (item.itemId == R.id.nav_unzip) View.VISIBLE else View.GONE
            true
        }
    }

    private fun setupSplitPanel() {
        val split = binding.panelSplit

        split.btnPickZipToSplit.setOnClickListener {
            // Allow */* so Android file managers always allow selecting .zip regardless of MIME quirks
            pickZipToSplitLauncher.launch(arrayOf("*/*"))
        }

        split.etSplitSize.doAfterTextChanged { updateSplitEstimate() }
        split.toggleSplitUnit.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) updateSplitEstimate()
        }

        val setPreset: (String, Int) -> Unit = { value, unitBtnId ->
            split.etSplitSize.setText(value)
            split.toggleSplitUnit.check(unitBtnId)
            updateSplitEstimate()
        }
        split.chip1Mb.setOnClickListener { setPreset("1", R.id.btnUnitMb) }
        split.chip5Mb.setOnClickListener { setPreset("5", R.id.btnUnitMb) }
        split.chip10Mb.setOnClickListener { setPreset("10", R.id.btnUnitMb) }
        split.chip25Mb.setOnClickListener { setPreset("25", R.id.btnUnitMb) }
        split.chip50Mb.setOnClickListener { setPreset("50", R.id.btnUnitMb) }
        split.chip100Mb.setOnClickListener { setPreset("100", R.id.btnUnitMb) }

        split.btnStartSplit.setOnClickListener {
            if (viewModel.uiState.value.splitSourceFile == null) {
                showError(getString(R.string.err_pick_zip_first))
                return@setOnClickListener
            }
            val chunkBytes = readSplitChunkBytes()
            val format = if (split.rbFormatPkware.isChecked) {
                SplitFormat.PKWARE_SPLIT_ZIP
            } else {
                SplitFormat.BINARY_PARTS
            }
            if (!validateChunkSizeOrAlert(chunkBytes, format)) return@setOnClickListener

            viewModel.runSplitOperation(
                chunkSizeBytes = chunkBytes,
                splitFormat = format,
                preparingMsg = getString(R.string.preparing_files),
                savingMsg = getString(R.string.saving_output),
                cancelledMsg = getString(R.string.operation_cancelled)
            )
        }
    }

    private fun setupZipPanel() {
        val zip = binding.panelZip

        zip.btnZipPickFiles.setOnClickListener {
            pickFilesToZipLauncher.launch(arrayOf("*/*"))
        }
        zip.btnZipPickFolder.setOnClickListener {
            pickFolderToZipLauncher.launch(null)
        }
        zip.btnZipClear.setOnClickListener {
            viewModel.clearZipSelection()
        }

        zip.switchSplitWhileZip.setOnCheckedChangeListener { _, isChecked ->
            zip.containerZipSplitOptions.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        zip.btnCreateZip.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.zipSelectedFiles.isEmpty() && state.zipSelectedFolderUri == null) {
                showError(getString(R.string.err_no_files_to_zip))
                return@setOnClickListener
            }

            val archiveName = zip.etArchiveName.text?.toString().orEmpty().ifBlank { "archive.zip" }
            val compression = when (zip.chipGroupCompression.checkedChipId) {
                R.id.chipCompStore -> ZipCompressionLevel.STORE
                R.id.chipCompFast -> ZipCompressionLevel.FAST
                R.id.chipCompMax -> ZipCompressionLevel.MAXIMUM
                else -> ZipCompressionLevel.NORMAL
            }

            val splitWhileZip = zip.switchSplitWhileZip.isChecked
            var chunkBytes = 0L
            val splitFormat = if (zip.rbZipFormatPkware.isChecked) {
                SplitFormat.PKWARE_SPLIT_ZIP
            } else {
                SplitFormat.BINARY_PARTS
            }

            if (splitWhileZip) {
                val amount = zip.etZipSplitSize.text?.toString()?.trim()?.toDoubleOrNull() ?: 0.0
                val unit = when (zip.toggleZipSplitUnit.checkedButtonId) {
                    R.id.btnZipUnitKb -> SizeUnit.KB
                    R.id.btnZipUnitGb -> SizeUnit.GB
                    else -> SizeUnit.MB
                }
                chunkBytes = unit.toBytes(amount)
                if (!validateChunkSizeOrAlert(chunkBytes, splitFormat)) return@setOnClickListener
            }

            viewModel.runZipOperation(
                archiveName = archiveName,
                compressionLevel = compression,
                splitWhileZipping = splitWhileZip,
                chunkSizeBytes = chunkBytes,
                splitFormat = splitFormat,
                preparingMsg = getString(R.string.preparing_files),
                savingMsg = getString(R.string.saving_output),
                cancelledMsg = getString(R.string.operation_cancelled)
            )
        }
    }

    private fun setupUnzipPanel() {
        val unzip = binding.panelUnzip

        unzip.toggleUnzipMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val singleMode = checkedId == R.id.btnModeUnzipSingle
            unzip.containerUnzipSingle.visibility = if (singleMode) View.VISIBLE else View.GONE
            unzip.containerJoinParts.visibility = if (singleMode) View.GONE else View.VISIBLE
        }

        unzip.btnPickZipToUnzip.setOnClickListener {
            pickZipToUnzipLauncher.launch(arrayOf("*/*"))
        }

        unzip.btnExtractZip.setOnClickListener {
            if (viewModel.uiState.value.unzipSourceFile == null) {
                showError(getString(R.string.err_pick_zip_first))
                return@setOnClickListener
            }
            viewModel.runUnzipOperation(
                preparingMsg = getString(R.string.preparing_files),
                savingMsg = getString(R.string.saving_output),
                cancelledMsg = getString(R.string.operation_cancelled)
            )
        }

        unzip.btnPickSplitParts.setOnClickListener {
            pickSplitPartsLauncher.launch(arrayOf("*/*"))
        }
        unzip.btnPickPartsFolder.setOnClickListener {
            pickPartsFolderLauncher.launch(null)
        }
        unzip.btnPartsClear.setOnClickListener {
            viewModel.clearPartFiles()
        }

        unzip.btnMergeAndUnzip.setOnClickListener {
            if (viewModel.uiState.value.selectedPartFiles.isEmpty()) {
                showError(getString(R.string.err_no_parts_selected))
                return@setOnClickListener
            }
            viewModel.runJoinPartsOperation(
                alsoUnzip = true,
                preparingMsg = getString(R.string.preparing_files),
                savingMsg = getString(R.string.saving_output),
                cancelledMsg = getString(R.string.operation_cancelled)
            )
        }

        unzip.btnMergeOnly.setOnClickListener {
            if (viewModel.uiState.value.selectedPartFiles.isEmpty()) {
                showError(getString(R.string.err_no_parts_selected))
                return@setOnClickListener
            }
            viewModel.runJoinPartsOperation(
                alsoUnzip = false,
                preparingMsg = getString(R.string.preparing_files),
                savingMsg = getString(R.string.saving_output),
                cancelledMsg = getString(R.string.operation_cancelled)
            )
        }
    }

    private fun setupProgressAndResultCard() {
        binding.btnCancelOperation.setOnClickListener {
            viewModel.cancelActiveOperation()
        }
        binding.btnDismissResult.setOnClickListener {
            viewModel.dismissResult()
        }
        binding.btnShareResult.setOnClickListener {
            shareLastResultFiles()
        }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    // Destination bar
                    val folderLabel = state.customOutputFolderName ?: getString(R.string.output_folder_default)
                    binding.tvOutputFolder.text = folderLabel
                    binding.btnResetFolder.visibility = if (state.customOutputTreeUri != null) View.VISIBLE else View.GONE

                    // Progress card
                    binding.cardProgress.visibility = if (state.isRunning) View.VISIBLE else View.GONE
                    binding.progressBar.setProgressCompat(state.progressPercent, true)
                    binding.tvProgressPercent.text = "${state.progressPercent}%"
                    binding.tvProgressDetail.text = state.progressDetail.ifBlank { getString(R.string.preparing_files) }

                    // Disable primary action buttons while running
                    val enabled = !state.isRunning
                    binding.panelSplit.btnStartSplit.isEnabled = enabled
                    binding.panelZip.btnCreateZip.isEnabled = enabled
                    binding.panelUnzip.btnExtractZip.isEnabled = enabled
                    binding.panelUnzip.btnMergeAndUnzip.isEnabled = enabled
                    binding.panelUnzip.btnMergeOnly.isEnabled = enabled

                    // Result card
                    val res = state.lastResult
                    if (res != null && res.success) {
                        binding.cardResult.visibility = View.VISIBLE
                        binding.tvResultSummary.text = getString(
                            R.string.result_summary_fmt,
                            res.outputFiles.size,
                            FormatUtils.formatFileSize(res.totalOutputBytes),
                            res.outputDirectoryLabel
                        )
                        val previewLines = res.outputFiles.take(30).joinToString("\n") { item ->
                            "• ${item.name}  (${FormatUtils.formatFileSize(item.sizeBytes)})"
                        } + if (res.outputFiles.size > 30) "\n… +${res.outputFiles.size - 30} more" else ""
                        binding.tvResultFilesList.text = previewLines
                        binding.btnShareResult.visibility =
                            if (res.outputFiles.any { it.uriString != null }) View.VISIBLE else View.GONE
                    } else {
                        binding.cardResult.visibility = View.GONE
                    }

                    // Split panel selected file
                    val splitSrc = state.splitSourceFile
                    binding.panelSplit.tvSplitSelectedFile.text = if (splitSrc != null) {
                        "${splitSrc.displayName}  •  ${FormatUtils.formatFileSize(splitSrc.sizeBytes)}"
                    } else {
                        getString(R.string.no_file_selected)
                    }
                    updateSplitEstimate()

                    // Zip panel selected items
                    val zipPanel = binding.panelZip
                    when {
                        state.zipSelectedFolderName != null -> {
                            zipPanel.tvZipSelectedSummary.text = getString(
                                R.string.selected_folder_fmt,
                                state.zipSelectedFolderName
                            )
                            zipPanel.btnZipClear.visibility = View.VISIBLE
                            zipPanel.tvZipFilesPreview.visibility = View.GONE
                        }

                        state.zipSelectedFiles.isNotEmpty() -> {
                            val total = state.zipSelectedFiles.sumOf { it.sizeBytes }
                            zipPanel.tvZipSelectedSummary.text = getString(
                                R.string.selected_items_fmt,
                                state.zipSelectedFiles.size,
                                FormatUtils.formatFileSize(total)
                            )
                            zipPanel.btnZipClear.visibility = View.VISIBLE
                            zipPanel.tvZipFilesPreview.visibility = View.VISIBLE
                            zipPanel.tvZipFilesPreview.text = state.zipSelectedFiles.take(15)
                                .joinToString("\n") { "• ${it.displayName} (${FormatUtils.formatFileSize(it.sizeBytes)})" } +
                                if (state.zipSelectedFiles.size > 15) "\n… +${state.zipSelectedFiles.size - 15}" else ""
                        }

                        else -> {
                            zipPanel.tvZipSelectedSummary.text = getString(R.string.no_file_selected)
                            zipPanel.btnZipClear.visibility = View.GONE
                            zipPanel.tvZipFilesPreview.visibility = View.GONE
                        }
                    }

                    // Unzip single panel
                    val unzipPanel = binding.panelUnzip
                    val unzipSrc = state.unzipSourceFile
                    unzipPanel.tvUnzipSelectedFile.text = if (unzipSrc != null) {
                        "${unzipSrc.displayName}  •  ${FormatUtils.formatFileSize(unzipSrc.sizeBytes)}"
                    } else {
                        getString(R.string.no_file_selected)
                    }
                    val entries = state.unzipPreviewEntries.filter { !it.isDirectory }
                    if (entries.isNotEmpty()) {
                        val totalUncompressed = entries.sumOf { it.uncompressedSize }
                        unzipPanel.tvUnzipPreviewHeader.visibility = View.VISIBLE
                        unzipPanel.tvUnzipPreviewHeader.text = getString(
                            R.string.zip_preview_header_fmt,
                            entries.size,
                            FormatUtils.formatFileSize(totalUncompressed)
                        )
                        unzipPanel.tvUnzipEntriesPreview.visibility = View.VISIBLE
                        unzipPanel.tvUnzipEntriesPreview.text = entries.take(20)
                            .joinToString("\n") { "• ${it.name} (${FormatUtils.formatFileSize(it.uncompressedSize)})" } +
                            if (entries.size > 20) "\n… +${entries.size - 20}" else ""
                    } else {
                        unzipPanel.tvUnzipPreviewHeader.visibility = View.GONE
                        unzipPanel.tvUnzipEntriesPreview.visibility = View.GONE
                    }

                    // Join parts panel
                    if (state.selectedPartFiles.isNotEmpty()) {
                        val totalPartsBytes = state.selectedPartFiles.sumOf { it.sizeBytes }
                        val formatTag = if (state.detectedPartsFormat == SplitFormat.PKWARE_SPLIT_ZIP) {
                            getString(R.string.format_tag_pkware)
                        } else {
                            getString(R.string.format_tag_binary)
                        }
                        unzipPanel.tvPartsSummary.text = getString(
                            R.string.parts_detected_fmt,
                            state.selectedPartFiles.size,
                            FormatUtils.formatFileSize(totalPartsBytes),
                            formatTag
                        )
                        unzipPanel.btnPartsClear.visibility = View.VISIBLE
                        unzipPanel.tvPartsPreview.visibility = View.VISIBLE
                        unzipPanel.tvPartsPreview.text = state.selectedPartFiles.take(20)
                            .joinToString("\n") { "• ${it.displayName} (${FormatUtils.formatFileSize(it.sizeBytes)})" } +
                            if (state.selectedPartFiles.size > 20) "\n… +${state.selectedPartFiles.size - 20}" else ""
                    } else {
                        unzipPanel.tvPartsSummary.text = getString(R.string.no_file_selected)
                        unzipPanel.btnPartsClear.visibility = View.GONE
                        unzipPanel.tvPartsPreview.visibility = View.GONE
                    }

                    // Events
                    state.errorEvent?.let { err ->
                        showError(getString(R.string.error_prefix, err))
                        viewModel.consumeMessages()
                    }
                    state.infoEvent?.let { info ->
                        Snackbar.make(binding.root, info, Snackbar.LENGTH_SHORT).show()
                        viewModel.consumeMessages()
                    }
                }
            }
        }
    }

    private fun readSplitChunkBytes(): Long {
        val split = binding.panelSplit
        val amount = split.etSplitSize.text?.toString()?.trim()?.toDoubleOrNull() ?: 0.0
        val unit = when (split.toggleSplitUnit.checkedButtonId) {
            R.id.btnUnitKb -> SizeUnit.KB
            R.id.btnUnitGb -> SizeUnit.GB
            else -> SizeUnit.MB
        }
        return unit.toBytes(amount)
    }

    private fun updateSplitEstimate() {
        val split = binding.panelSplit
        val file = viewModel.uiState.value.splitSourceFile
        val chunkBytes = readSplitChunkBytes()
        if (file == null || file.sizeBytes <= 0L || chunkBytes <= 0L) {
            split.tvSplitEstimate.visibility = View.GONE
            return
        }
        val count = FormatUtils.estimatePartCount(file.sizeBytes, chunkBytes)
        split.tvSplitEstimate.visibility = View.VISIBLE
        split.tvSplitEstimate.text = if (count <= 1) {
            getString(R.string.single_part_warning)
        } else {
            getString(R.string.estimated_parts_fmt, count, FormatUtils.formatFileSize(chunkBytes))
        }
    }

    private fun validateChunkSizeOrAlert(chunkBytes: Long, format: SplitFormat): Boolean {
        if (chunkBytes <= 0L) {
            showError(getString(R.string.err_invalid_size))
            return false
        }
        if (format == SplitFormat.PKWARE_SPLIT_ZIP && chunkBytes < ArchiveEngine.MIN_PKWARE_CHUNK_BYTES) {
            showError(getString(R.string.err_min_size_pkware))
            return false
        }
        if (chunkBytes < ArchiveEngine.MIN_BINARY_CHUNK_BYTES) {
            showError(getString(R.string.err_min_size_binary))
            return false
        }
        return true
    }

    private fun shareLastResultFiles() {
        val uris = ArrayList(
            viewModel.uiState.value.lastResult?.outputFiles
                ?.mapNotNull { it.uriString?.let(Uri::parse) }
                .orEmpty()
        )
        if (uris.isEmpty()) {
            showError(getString(R.string.err_share_unavailable))
            return
        }
        val shareIntent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        try {
            startActivity(Intent.createChooser(shareIntent, getString(R.string.share_chooser_title)))
        } catch (_: Throwable) {
            Toast.makeText(this, getString(R.string.err_share_unavailable), Toast.LENGTH_SHORT).show()
        }
    }

    private fun takePersistablePermission(uri: Uri, write: Boolean) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // Some content providers do not grant persistable permissions; temporary URI access still works.
        }
    }

    private fun showError(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }
}
