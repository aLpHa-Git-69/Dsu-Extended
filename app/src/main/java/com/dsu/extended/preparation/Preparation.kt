package com.dsu.extended.preparation

import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Job
import com.dsu.extended.core.StorageManager
import com.dsu.extended.model.DSUConstants
import com.dsu.extended.model.DSUInstallationSource
import com.dsu.extended.model.DsuPartitionSpec
import com.dsu.extended.model.ImagePartition
import com.dsu.extended.model.SelectedPartitionImage
import com.dsu.extended.model.Session

class Preparation(
    private val storageManager: StorageManager,
    private val session: Session,
    private val job: Job,
    private val onStepUpdate: (step: InstallationStep) -> Unit,
    private val onPreparationProgressUpdate: (progress: Float) -> Unit,
    private val onCanceled: () -> Unit,
    private val onPreparationFinished: suspend (preparedDSU: DSUInstallationSource) -> Unit,
) : suspend () -> Unit {

    private val userSelectedImageSize = session.userSelection.userSelectedImageSize
    private val userSelectedFileUri = session.userSelection.selectedFileUri
    private val selectedPartitions = session.userSelection.selectedPartitions

    override suspend fun invoke() {
        if (session.preferences.useBuiltinInstaller && session.isRoot()) {
            prepareRooted()
            return
        }
        prepareForDSU()
    }

    private suspend fun prepareRooted() {
        val source: DSUInstallationSource = if (selectedPartitions.isNotEmpty()) {
            prepareRootedPartitions(selectedPartitions)
        } else {
            val ext = getExtension(userSelectedFileUri)
            when (ext) {
                "img" -> {
                    DSUInstallationSource.SingleSystemImage(
                        userSelectedFileUri,
                        storageManager.getFilesizeFromUri(userSelectedFileUri),
                    )
                }

                "xz", "gz", "gzip" -> {
                    val result = extractFile(userSelectedFileUri)
                    DSUInstallationSource.SingleSystemImage(result.first, result.second)
                }

                "zip" -> {
                    DSUInstallationSource.DsuPackage(userSelectedFileUri)
                }

                else -> {
                    throw IOException("Unsupported file type: .$ext")
                }
            }
        }
        if (!job.isCancelled) {
            onPreparationFinished(source)
        } else {
            onCanceled()
        }
    }

    private fun prepareRootedPartitions(partitions: List<SelectedPartitionImage>): DSUInstallationSource {
        if (partitions.size == 1 && partitions.first().partitionName.equals("system", ignoreCase = true)) {
            val item = partitions.first()
            val ext = getExtension(item.uri, item.fileName)
            return when (ext) {
                "img" -> DSUInstallationSource.SingleSystemImage(
                    item.uri,
                    storageManager.getFilesizeFromUri(item.uri),
                )

                "xz", "gz", "gzip" -> {
                    val result = extractFile(item.uri, "system")
                    DSUInstallationSource.SingleSystemImage(result.first, result.second)
                }

                else -> throw IOException("Unsupported file type: .$ext")
            }
        }

        val prepared = mutableListOf<ImagePartition>()
        for (item in partitions) {
            if (job.isCancelled) break
            val partitionName = DsuPartitionSpec.normalizePartitionName(item.partitionName)
            if (!DsuPartitionSpec.isSupportedPartitionName(partitionName)) {
                throw IOException("Unsupported DSU partition: ${item.partitionName}")
            }
            val ext = getExtension(item.uri, item.fileName)
            val (imgUri, imgSize) = when (ext) {
                "img" -> item.uri to storageManager.getFilesizeFromUri(item.uri)
                "xz", "gz", "gzip" -> extractFile(item.uri, partitionName)
                else -> throw IOException("Unsupported file type: .$ext")
            }
            prepared += ImagePartition(
                partitionName = partitionName,
                uri = imgUri,
                fileSize = imgSize,
            )
        }
        return DSUInstallationSource.MultipleImages(prepared)
    }

    private suspend fun prepareForDSU() {
        storageManager.cleanWorkspaceFolder(true)

        val source: DSUInstallationSource = if (session.userSelection.isCustomPartitionSelection()) {
            val zipUri = packPartitionsIntoStoredZip(selectedPartitions)
            DSUInstallationSource.DsuPackage(zipUri)
        } else {
            val singleUri = selectedPartitions.firstOrNull()?.uri ?: userSelectedFileUri
            val singleName = selectedPartitions.firstOrNull()?.fileName
            val fileExtension = getExtension(singleUri, singleName)
            val preparedFilePair =
                when (fileExtension) {
                    "xz" -> prepareXz(singleUri)
                    "img" -> prepareImage(singleUri)
                    "gz", "gzip" -> prepareGz(singleUri)
                    "zip" -> prepareZip(singleUri)
                    else -> throw IOException("Unsupported file type: .$fileExtension")
                }

            val preparedUri = preparedFilePair.first
            val preparedFileSize = preparedFilePair.second

            if (fileExtension == "zip") {
                DSUInstallationSource.DsuPackage(preparedUri)
            } else {
                DSUInstallationSource.SingleSystemImage(preparedUri, preparedFileSize)
            }
        }

        onStepUpdate(InstallationStep.WAITING_USER_CONFIRMATION)

        storageManager.cleanWorkspaceFolder(job.isCancelled)

        if (!job.isCancelled) {
            onPreparationFinished(source)
        } else {
            onCanceled()
        }
    }

    /**
     * Packages one or more non-system / multi-partition images into a STORED
     * ZIP archive (`<partition>.img` entries with exact size and CRC32 in the
     * local header), which AOSP's DynamicSystemInstallationService requires.
     */
    private fun packPartitionsIntoStoredZip(partitions: List<SelectedPartitionImage>): Uri {
        val rawEntries = mutableListOf<Pair<String, Uri>>()
        for (item in partitions) {
            if (job.isCancelled) break
            val partitionName = DsuPartitionSpec.normalizePartitionName(item.partitionName)
            if (!DsuPartitionSpec.isSupportedPartitionName(partitionName)) {
                throw IOException("Unsupported DSU partition: ${item.partitionName}")
            }
            val ext = getExtension(item.uri, item.fileName)
            val rawUri = when (ext) {
                "img" -> item.uri
                "xz", "gz", "gzip" -> extractFile(item.uri, partitionName).first
                else -> throw IOException("Unsupported file type: .$ext")
            }
            rawEntries += "$partitionName.img" to rawUri
        }

        onStepUpdate(InstallationStep.COMPRESSING_TO_GZ)
        val zipFile = storageManager.createDocumentFile("dsu_partitions.zip")
        val totalBytes = rawEntries.sumOf { (_, uri) -> storageManager.getFilesizeFromUri(uri).coerceAtLeast(0L) }
        var writtenTotal = 0L
        val buffer = ByteArray(ZIP_BUFFER_BYTES)

        ZipOutputStream(BufferedOutputStream(storageManager.openOutputStream(zipFile.uri), ZIP_BUFFER_BYTES)).use { zos ->
            for ((entryName, uri) in rawEntries) {
                if (job.isCancelled) break
                val (size, crcValue) = computeSizeAndCrc(uri, buffer)
                val entry = ZipEntry(entryName).apply {
                    method = ZipEntry.STORED
                    this.size = size
                    compressedSize = size
                    crc = crcValue
                }
                zos.putNextEntry(entry)
                BufferedInputStream(storageManager.openInputStream(uri), ZIP_BUFFER_BYTES).use { input ->
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1 && !job.isCancelled) {
                        if (read == 0) continue
                        zos.write(buffer, 0, read)
                        writtenTotal += read.toLong()
                        if (totalBytes > 0L) {
                            onPreparationProgressUpdate((writtenTotal.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
                zos.closeEntry()
            }
        }
        return zipFile.uri
    }

    private fun computeSizeAndCrc(uri: Uri, buffer: ByteArray): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        BufferedInputStream(storageManager.openInputStream(uri), ZIP_BUFFER_BYTES).use { input ->
            var read: Int
            while (input.read(buffer).also { read = it } != -1 && !job.isCancelled) {
                if (read == 0) continue
                crc.update(buffer, 0, read)
                size += read.toLong()
            }
        }
        return size to crc.value
    }

    private fun prepareZip(zipFile: Uri): Pair<Uri, Long> {
        val uri = getSafeUri(zipFile)
        return Pair(uri, -1)
    }

    private fun prepareXz(xzFile: Uri): Pair<Uri, Long> {
        val outputFile = getFileName(xzFile)
        onStepUpdate(InstallationStep.DECOMPRESSING_XZ)
        val imgFile = FileUnPacker(
            storageManager,
            xzFile,
            outputFile,
            job,
            onPreparationProgressUpdate,
        ).unpack()
        return prepareImage(imgFile.first)
    }

    private fun prepareImage(imageFile: Uri): Pair<Uri, Long> {
        val outputFile = "${getFileName(imageFile)}.img.gz"
        onStepUpdate(InstallationStep.COMPRESSING_TO_GZ)
        val compressedFilePair = FileUnPacker(
            storageManager,
            imageFile,
            outputFile,
            job,
            onPreparationProgressUpdate,
        ).pack()
        return Pair(compressedFilePair.first, storageManager.getFilesizeFromUri(imageFile))
    }

    private fun prepareGz(gzFile: Uri): Pair<Uri, Long> {
        val uri = getSafeUri(gzFile)
        if (userSelectedImageSize != DSUConstants.DEFAULT_IMAGE_SIZE) {
            return Pair(uri, userSelectedImageSize)
        }

        onStepUpdate(InstallationStep.PROCESSING)
        val fileSize = storageManager.getFilesizeFromUri(uri)

        // GZIP ISIZE (last 4 bytes, unsigned little-endian) stores uncompressed size mod 2^32.
        // For compressed files below 3 GiB, read the footer directly to avoid scanning the stream.
        if (fileSize in 5L until FAST_GZIP_SIZE_LIMIT_BYTES) {
            try {
                storageManager.openInputStream(uri).use { inputStream ->
                    var bytesToSkip = fileSize - 4L
                    while (bytesToSkip > 0L) {
                        val skipped = inputStream.skip(bytesToSkip)
                        if (skipped <= 0L) break
                        bytesToSkip -= skipped
                    }
                    if (bytesToSkip == 0L) {
                        val bytes = ByteArray(4)
                        var readTotal = 0
                        while (readTotal < 4) {
                            val r = inputStream.read(bytes, readTotal, 4 - readTotal)
                            if (r < 0) break
                            readTotal += r
                        }
                        if (readTotal == 4) {
                            val imageSize =
                                (bytes[0].toLong() and 0xFFL) or
                                    ((bytes[1].toLong() and 0xFFL) shl 8) or
                                    ((bytes[2].toLong() and 0xFFL) shl 16) or
                                    ((bytes[3].toLong() and 0xFFL) shl 24)
                            if (imageSize > fileSize) {
                                return Pair(uri, imageSize)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Fall back to streaming uncompressed byte count below.
            }
        }

        // Count uncompressed bytes in memory without writing a multi-gigabyte copy to storage.
        onStepUpdate(InstallationStep.DECOMPRESSING_GZIP)
        val uncompressedSize = FileUnPacker(
            storageManager = storageManager,
            inputFile = uri,
            outputFile = getFileName(uri),
            installationJob = job,
            onProgressChange = onPreparationProgressUpdate,
        ).measureUncompressedSize()
        return Pair(uri, uncompressedSize)
    }

    private fun extractFile(uri: Uri): Pair<Uri, Long> {
        return extractFile(uri, "system")
    }

    private fun extractFile(uri: Uri, partitionName: String): Pair<Uri, Long> {
        onStepUpdate(InstallationStep.EXTRACTING_FILE)
        return FileUnPacker(
            storageManager,
            uri,
            "$partitionName.img",
            job,
            onPreparationProgressUpdate,
        ).unpack()
    }

    private fun getSafeUri(uri: Uri): Uri {
        onStepUpdate(InstallationStep.COPYING_FILE)
        return storageManager.getUriSafe(uri)
    }

    private fun getFileName(uri: Uri): String {
        return storageManager.getFilenameFromUri(uri)
            .substringBeforeLast(".")
    }

    private fun getExtension(uri: Uri, explicitName: String? = null): String {
        val name = explicitName?.takeIf { it.isNotBlank() } ?: storageManager.getFilenameFromUri(uri)
        return name
            .substringAfterLast(".", "")
            .lowercase(Locale.ROOT)
    }

    private companion object {
        const val FAST_GZIP_SIZE_LIMIT_BYTES = 3L * 1024L * 1024L * 1024L
        const val ZIP_BUFFER_BYTES = 256 * 1024
    }
}
