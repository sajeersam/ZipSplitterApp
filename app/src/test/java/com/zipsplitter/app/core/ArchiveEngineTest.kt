package com.zipsplitter.app.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val engine = ArchiveEngine()

    private fun createRandomFile(dir: File, name: String, sizeBytes: Int, seed: Long = 42L): File {
        val file = File(dir, name)
        file.parentFile?.mkdirs()
        val rng = Random(seed)
        val bytes = ByteArray(sizeBytes)
        rng.nextBytes(bytes)
        file.writeBytes(bytes)
        return file
    }

    private fun sha256(file: File): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(file.readBytes())
        return md.digest()
    }

    @Test
    fun zipAndUnzipPreservesNestedFilesByteForByte() {
        val srcDir = tempFolder.newFolder("src")
        val f1 = createRandomFile(srcDir, "hello.txt", 4096, 1L)
        val f2 = createRandomFile(srcDir, "docs/report.bin", 120_000, 2L)

        val zipOut = File(tempFolder.root, "bundle.zip")
        engine.zipFiles(
            sources = listOf(
                ZipInputSource(f1, "hello.txt"),
                ZipInputSource(f2, "docs/report.bin")
            ),
            outputZipFile = zipOut,
            compressionLevel = ZipCompressionLevel.NORMAL
        )

        assertTrue(zipOut.exists() && zipOut.length() > 0L)
        val entries = engine.listZipEntries(zipOut)
        assertEquals(2, entries.size)

        val extractDir = tempFolder.newFolder("extracted")
        val extracted = engine.unzipFile(zipOut, extractDir)
        assertEquals(2, extracted.size)

        assertArrayEquals(sha256(f1), sha256(File(extractDir, "hello.txt")))
        assertArrayEquals(sha256(f2), sha256(File(extractDir, "docs/report.bin")))
    }

    @Test
    fun splitExistingZipBinaryPartsAndMergeRestoresExactZip() {
        val srcDir = tempFolder.newFolder("src_split")
        val payload = createRandomFile(srcDir, "video_sample.bin", 300_000, 99L)
        val originalZip = File(tempFolder.root, "sample.zip")

        engine.zipFiles(
            sources = listOf(ZipInputSource(payload, "video_sample.bin")),
            outputZipFile = originalZip,
            compressionLevel = ZipCompressionLevel.STORE
        )

        val chunkSize = 64 * 1024L // 64 KB
        val partsDir = tempFolder.newFolder("parts")
        val parts = engine.splitExistingFile(
            inputFile = originalZip,
            outputDir = partsDir,
            chunkSizeBytes = chunkSize,
            splitFormat = SplitFormat.BINARY_PARTS
        )

        val expectedParts = FormatUtils.estimatePartCount(originalZip.length(), chunkSize)
        assertEquals(expectedParts, parts.size)
        assertTrue(parts.first().name.endsWith(".zip.001"))
        parts.dropLast(1).forEach { part ->
            assertEquals(chunkSize, part.length())
        }
        assertTrue(parts.last().length() in 1..chunkSize)

        // Shuffle parts to verify sorting handles out-of-order inputs
        val shuffled = parts.reversed()
        val mergedZip = File(tempFolder.root, "reconstructed.zip")
        engine.mergeParts(shuffled, mergedZip)

        assertArrayEquals(sha256(originalZip), sha256(mergedZip))

        // Verify direct mergeAndUnzip also works
        val extractDir = tempFolder.newFolder("merged_unzip")
        val tmpDir = tempFolder.newFolder("tmp")
        val extracted = engine.mergeAndUnzip(shuffled, extractDir, tmpDir)
        assertEquals(1, extracted.size)
        assertArrayEquals(sha256(payload), sha256(File(extractDir, "video_sample.bin")))
    }

    @Test
    fun splitExistingZipPkwareFormatAndUnzipWorks() {
        val srcDir = tempFolder.newFolder("src_pkware")
        val f1 = createRandomFile(srcDir, "a.bin", 120_000, 10L)
        val f2 = createRandomFile(srcDir, "sub/b.bin", 120_000, 20L)

        val originalZip = File(tempFolder.root, "photos.zip")
        engine.zipFiles(
            sources = listOf(
                ZipInputSource(f1, "a.bin"),
                ZipInputSource(f2, "sub/b.bin")
            ),
            outputZipFile = originalZip,
            compressionLevel = ZipCompressionLevel.STORE
        )

        val partsDir = tempFolder.newFolder("pkware_parts")
        val tmpDir = tempFolder.newFolder("pkware_tmp")
        val parts = engine.splitExistingFile(
            inputFile = originalZip,
            outputDir = partsDir,
            chunkSizeBytes = 70_000L, // > 64 KB PKWARE minimum
            splitFormat = SplitFormat.PKWARE_SPLIT_ZIP,
            tempDir = tmpDir
        )

        assertTrue("Expected multiple PKWARE volumes, got ${parts.size}", parts.size >= 3)
        assertEquals(SplitFormat.PKWARE_SPLIT_ZIP, engine.detectSplitType(parts))
        assertTrue(parts.any { it.name.endsWith(".z01") })
        assertTrue(parts.any { it.name.endsWith(".zip") })

        val extractDir = tempFolder.newFolder("pkware_extracted")
        engine.mergeAndUnzip(parts.shuffled(), extractDir, tmpDir)
        assertArrayEquals(sha256(f1), sha256(File(extractDir, "a.bin")))
        assertArrayEquals(sha256(f2), sha256(File(extractDir, "sub/b.bin")))
    }

    @Test
    fun zipAndSplitFilesBinaryModeWorks() {
        val srcDir = tempFolder.newFolder("src_zns")
        val f1 = createRandomFile(srcDir, "data.bin", 150_000, 77L)
        val outDir = tempFolder.newFolder("out_zns")
        val tmpDir = tempFolder.newFolder("tmp_zns")

        val parts = engine.zipAndSplitFiles(
            sources = listOf(ZipInputSource(f1, "data.bin")),
            outputDir = outDir,
            archiveName = "backup.zip",
            chunkSizeBytes = 40_000L,
            splitFormat = SplitFormat.BINARY_PARTS,
            compressionLevel = ZipCompressionLevel.STORE,
            tempDir = tmpDir
        )

        assertTrue(parts.size >= 4)
        assertEquals("backup.zip", engine.inferMergedFileName(parts))

        val extractDir = tempFolder.newFolder("ext_zns")
        engine.mergeAndUnzip(parts, extractDir, tmpDir)
        assertArrayEquals(sha256(f1), sha256(File(extractDir, "data.bin")))
    }

    @Test(expected = SecurityException::class)
    fun unzipBlocksZipSlipPathTraversal() {
        val evilZip = File(tempFolder.root, "evil.zip")
        ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../escaped_evil.txt"))
            zos.write("malicious".toByteArray())
            zos.closeEntry()
        }

        val destDir = tempFolder.newFolder("safe_dest")
        engine.unzipFile(evilZip, destDir)
    }

    @Test
    fun sortSplitPartsHandlesMoreThanTenPartsNumerically() {
        val dir = tempFolder.newFolder("many_parts")
        val names = listOf("a.zip.010", "a.zip.002", "a.zip.001", "a.zip.012", "a.zip.009")
        val files = names.map { File(dir, it).apply { writeText("x") } }
        val sorted = engine.sortSplitParts(files).map { it.name }
        assertEquals(
            listOf("a.zip.001", "a.zip.002", "a.zip.009", "a.zip.010", "a.zip.012"),
            sorted
        )
    }

    @Test
    fun cancellationDeletesPartialSplitFiles() {
        val srcDir = tempFolder.newFolder("src_cancel")
        val input = createRandomFile(srcDir, "big.zip", 400_000, 5L)
        val outDir = tempFolder.newFolder("out_cancel")
        var progressCalls = 0
        var threw = false

        try {
            engine.splitExistingFile(
                inputFile = input,
                outputDir = outDir,
                chunkSizeBytes = 10_000L,
                splitFormat = SplitFormat.BINARY_PARTS,
                isCancelled = { progressCalls >= 3 },
                onProgress = { progressCalls++ }
            )
        } catch (_: OperationCancelledException) {
            threw = true
        }

        assertTrue(threw)
        assertFalse(outDir.listFiles()?.isNotEmpty() == true)
    }
}
