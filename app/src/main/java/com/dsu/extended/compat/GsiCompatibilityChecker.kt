package com.dsu.extended.compat

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import com.dsu.extended.R
import com.dsu.extended.core.StorageManager
import com.dsu.extended.model.DSUConstants
import com.dsu.extended.model.DSUInstallationSource
import com.dsu.extended.model.Session
import com.dsu.extended.model.Type

class GsiCompatibilityChecker(
    private val context: Context,
    private val session: Session,
    private val storageManager: StorageManager,
) {

    suspend fun check(
        source: DSUInstallationSource,
        onProgress: (Float) -> Unit = {},
    ): GsiCompatibilityReport = check(
        source = source,
        userdataBytes = session.userSelection.userSelectedUserdata,
        selectedName = session.userSelection.summaryLabel().trim(),
        reuseHostUserdata = session.userSelection.reuseHostUserdata,
        onProgress = onProgress,
    )

    suspend fun inspect(source: DSUInstallationSource): GsiCompatibilityReport =
        check(
            source = source,
            userdataBytes = DSUConstants.DEFAULT_USERDATA,
            selectedName = "",
            reuseHostUserdata = false,
            onProgress = {},
        )

    private suspend fun check(
        source: DSUInstallationSource,
        userdataBytes: Long,
        selectedName: String,
        reuseHostUserdata: Boolean,
        onProgress: (Float) -> Unit,
    ): GsiCompatibilityReport =
        withContext(Dispatchers.IO) {
            if (source.type == Type.MULTIPLE_IMAGES && source.images.isNotEmpty()) {
                return@withContext checkMultipleImages(
                    source = source,
                    userdataBytes = userdataBytes,
                    selectedName = selectedName,
                    reuseHostUserdata = reuseHostUserdata,
                    onProgress = onProgress,
                )
            }

            val uri = source.uri
            val storedSize = runCatching { storageManager.getFilesizeFromUri(uri) }.getOrDefault(-1L)
            val displayName = selectedName.ifBlank { resolvedName(uri) }
            val facts = analyzeSingleUri(
                uri = uri,
                displayName = displayName,
                storedSize = storedSize,
                declaredRawSize = source.fileSize,
                onProgress = onProgress,
            ).copy(reuseHostUserdata = reuseHostUserdata)

            val device = DeviceProfileReader().read()
            GsiCompatibilityEvaluator().evaluate(
                facts = facts,
                device = device,
                userdataBytes = userdataBytes,
                imageLabel = displayName,
            )
        }

    private suspend fun checkMultipleImages(
        source: DSUInstallationSource,
        userdataBytes: Long,
        selectedName: String,
        reuseHostUserdata: Boolean,
        onProgress: (Float) -> Unit,
    ): GsiCompatibilityReport {
        val images = source.images
        val perPartitionFacts = mutableListOf<Pair<String, GsiFacts>>()
        var totalRawSize = 0L
        var totalStoredSize = 0L

        images.forEachIndexed { index, partition ->
            val storedSize = runCatching { storageManager.getFilesizeFromUri(partition.uri) }.getOrDefault(-1L)
            val label = "${partition.partitionName}.img"
            val itemFacts = analyzeSingleUri(
                uri = partition.uri,
                displayName = label,
                storedSize = storedSize,
                declaredRawSize = partition.fileSize,
                onProgress = { itemProgress ->
                    val overall = (index.toFloat() + itemProgress) / images.size.toFloat()
                    onProgress(overall.coerceIn(0f, 1f))
                },
            )
            perPartitionFacts += partition.partitionName to itemFacts
            if (itemFacts.effectiveRawSize > 0L) {
                totalRawSize += itemFacts.effectiveRawSize
            }
            if (storedSize > 0L) {
                totalStoredSize += storedSize
            }
        }

        val targetPartitions = images.map { it.partitionName }.distinct()
        val systemFacts = perPartitionFacts.firstOrNull { it.first.equals("system", ignoreCase = true) }?.second
        val failingFacts = perPartitionFacts.firstOrNull { (_, f) ->
            f.error != null || f.hasGpt || f.hasSuper || f.hasBootMagic ||
                (f.scanComplete && f.fileSystem == ImageFileSystem.UNKNOWN)
        }?.second
        val primary = failingFacts ?: systemFacts ?: perPartitionFacts.first().second

        val combinedFacts = primary.copy(
            rawSizeBytes = totalRawSize.takeIf { it > 0L } ?: primary.rawSizeBytes,
            storedSizeBytes = totalStoredSize.takeIf { it > 0L } ?: primary.storedSizeBytes,
            declaredRawSizeBytes = totalRawSize.takeIf { it > 0L } ?: primary.declaredRawSizeBytes,
            targetPartitions = targetPartitions,
            reuseHostUserdata = reuseHostUserdata,
        )

        val label = selectedName.ifBlank {
            targetPartitions.joinToString(", ") { "/$it" }
        }
        val device = DeviceProfileReader().read()
        return GsiCompatibilityEvaluator().evaluate(
            facts = combinedFacts,
            device = device,
            userdataBytes = userdataBytes,
            imageLabel = label,
        )
    }

    private suspend fun analyzeSingleUri(
        uri: Uri,
        displayName: String,
        storedSize: Long,
        declaredRawSize: Long,
        onProgress: (Float) -> Unit,
    ): GsiFacts {
        val budget = ScanBudget()
        var seekable: SeekableSource? = null
        return try {
            seekable = openSeekable(uri)
            val input = GsiImageInput(
                displayName = displayName,
                storedSize = storedSize,
                declaredRawSize = declaredRawSize,
                seekable = seekable,
                streamFactory = {
                    val stream = runCatching { openStream(uri) }
                        .getOrElse { error -> seekable?.openStream() ?: throw error }
                    DeadlineInputStream(stream, budget)
                },
            )
            val job = kotlin.coroutines.coroutineContext[Job]
            GsiImageAnalyzer().analyze(
                input = input,
                isCancelled = { job?.isActive == false },
                budget = budget,
                onProgress = onProgress,
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            GsiFacts(
                storedSizeBytes = storedSize,
                declaredRawSizeBytes = declaredRawSize,
                error = t.message ?: t.javaClass.simpleName,
            )
        } finally {
            runCatching { seekable?.close() }
        }
    }

    private fun resolvedName(uri: Uri): String {
        return runCatching { storageManager.getFilenameFromUri(uri) }
            .getOrDefault("image")
            .ifBlank { "image" }
    }

    private fun openStream(uri: Uri): InputStream {
        return context.contentResolver.openInputStream(uri)
            ?: throw IOException(context.getString(R.string.compat_open_failed))
    }

    /**
     * SAF providers usually expose a real file descriptor, so ext4 metadata can
     * be read without decompressing or copying the whole image. Pipes and
     * providers that report no size fall back to sequential analysis.
     */
    private fun openSeekable(uri: Uri): SeekableSource? {
        return runCatching {
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
            try {
                val channel = stream.channel
                val size = channel.size()
                if (size <= 0L) {
                    stream.close()
                    null
                } else {
                    ChannelSeekableSource(channel, stream)
                }
            } catch (t: Throwable) {
                runCatching { stream.close() }
                null
            }
        }.getOrNull()
    }
}
