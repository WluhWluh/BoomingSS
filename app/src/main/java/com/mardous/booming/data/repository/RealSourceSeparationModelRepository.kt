package com.mardous.booming.data.repository

import android.content.Context
import android.net.Uri
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.HashMatchStatus
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferException
import com.mardous.booming.core.model.separation.ModelTransferFailureReason
import com.mardous.booming.core.model.separation.ModelTransferSource
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import com.mardous.booming.data.remote.DownloadedArtifact
import com.mardous.booming.data.remote.ModelDownloadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal class RealSourceSeparationModelRepository(
    private val storageDir: File,
    private val downloadService: ModelDownloadService,
    private val openUriStream: (Uri) -> InputStream?,
    override val pinnedSpec: PinnedReleaseModelSpec = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC,
) : SourceSeparationModelRepository {

    constructor(
        context: Context,
        downloadService: ModelDownloadService,
        pinnedSpec: PinnedReleaseModelSpec = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC,
    ) : this(
        // noBackupFilesDir keeps ~2.5 MiB weights out of Android Auto Backup while persisting across cache clears
        storageDir = File(context.applicationContext.noBackupFilesDir, MODEL_DIR_NAME),
        downloadService = downloadService,
        openUriStream = { uri -> context.applicationContext.contentResolver.openInputStream(uri) },
        pinnedSpec = pinnedSpec,
    )

    private val modelFile: File get() = File(storageDir, MODEL_FILE_NAME)
    private val partFile: File get() = File(storageDir, PART_FILE_NAME)

    private val transferMutex = Mutex()

    @Volatile
    private var activeTransferJob: Job? = null

    @Volatile
    private var cachedHash: CachedModelHash? = null

    private val _transferState = MutableStateFlow<ModelTransferState>(ModelTransferState.Idle)
    override val transferState: StateFlow<ModelTransferState> = _transferState.asStateFlow()

    override suspend fun inspectLocalModel(): LocalModelState = withContext(Dispatchers.IO) {
        if (transferMutex.tryLock()) {
            try {
                if (partFile.exists()) partFile.delete()
            } finally {
                transferMutex.unlock()
            }
        }
        snapshotCurrentModel()
    }

    override suspend fun downloadOfficialModel(): Result<LocalModelState.Present> =
        runTransfer(ModelTransferSource.OFFICIAL) {
            downloadService.downloadOfficial(
                spec = pinnedSpec,
                tempFile = partFile,
                onProgress = { usingMirror, downloaded, total ->
                    _transferState.value = ModelTransferState.Transferring(
                        source = ModelTransferSource.OFFICIAL,
                        usingMirror = usingMirror,
                        downloadedBytes = downloaded,
                        totalBytes = total,
                    )
                },
            ).getOrThrow()
        }

    override suspend fun downloadModelFromUrl(url: String): Result<LocalModelState.Present> =
        runTransfer(ModelTransferSource.CUSTOM_URL) {
            downloadService.downloadCustomUrl(
                url = url,
                tempFile = partFile,
                onProgress = { downloaded, total ->
                    _transferState.value = ModelTransferState.Transferring(
                        source = ModelTransferSource.CUSTOM_URL,
                        usingMirror = false,
                        downloadedBytes = downloaded,
                        totalBytes = total,
                    )
                },
            ).getOrThrow()
        }

    override suspend fun importLocalModel(uri: Uri): Result<LocalModelState.Present> =
        importLocalStream { openUriStream(uri) }

    internal suspend fun importLocalStream(
        openStream: () -> InputStream?,
    ): Result<LocalModelState.Present> = runTransfer(ModelTransferSource.LOCAL_URI) {
        streamLocalInputToTempFile(openStream)
    }

    override fun cancelTransfer() {
        activeTransferJob?.cancel()
    }

    override suspend fun deleteLocalModel() {
        cancelTransfer()
        withContext(Dispatchers.IO) {
            transferMutex.withLock {
                cachedHash = null
                partFile.delete()
                modelFile.delete()
            }
        }
    }

    private suspend fun runTransfer(
        source: ModelTransferSource,
        block: suspend () -> DownloadedArtifact,
    ): Result<LocalModelState.Present> = transferMutex.withLock {
        withContext(Dispatchers.IO) {
            _transferState.value = ModelTransferState.Transferring(
                source = source,
                usingMirror = false,
                downloadedBytes = 0L,
                totalBytes = if (source == ModelTransferSource.OFFICIAL) pinnedSpec.expectedByteSize else null,
            )

            val job = currentCoroutineContext()[Job]
            activeTransferJob = job
            try {
                val artifact = block()
                commitTempFile(partFile, modelFile)

                val byteSize = modelFile.length()
                val modifiedMs = modelFile.lastModified()
                cachedHash = CachedModelHash(byteSize, modifiedMs, artifact.sha256)

                _transferState.value = ModelTransferState.Idle
                Result.success(buildPresentState(byteSize, artifact.sha256))
            } catch (cancelled: CancellationException) {
                partFile.delete()
                _transferState.value = ModelTransferState.Idle
                throw cancelled
            } catch (error: Throwable) {
                partFile.delete()
                currentCoroutineContext().ensureActive()
                val transferError = error as? ModelTransferException
                _transferState.value = ModelTransferState.LastTransferFailed(
                    source = source,
                    reason = transferError?.reason ?: ModelTransferFailureReason.TRANSFER_FAILED,
                    httpStatusCode = transferError?.httpStatusCode,
                    detail = error.message,
                )
                Result.failure(error)
            } finally {
                if (activeTransferJob === job) {
                    activeTransferJob = null
                }
            }
        }
    }

    private suspend fun streamLocalInputToTempFile(
        openStream: () -> InputStream?,
    ): DownloadedArtifact {
        storageDir.mkdirs()
        partFile.delete()

        val input = openStream() ?: throw ModelTransferException(
            reason = ModelTransferFailureReason.UNABLE_TO_OPEN_FILE,
            message = "Unable to open selected model file",
        )
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        var totalRead = 0L

        try {
            input.use { stream ->
                FileOutputStream(partFile, false).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue

                        totalRead += read
                        if (totalRead > ModelDownloadService.MAX_CUSTOM_MODEL_BYTES) {
                            throw ModelTransferException(
                                reason = ModelTransferFailureReason.FILE_TOO_LARGE,
                                message = "Selected model exceeds 64 MiB limit",
                            )
                        }

                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        _transferState.value = ModelTransferState.Transferring(
                            source = ModelTransferSource.LOCAL_URI,
                            usingMirror = false,
                            downloadedBytes = totalRead,
                            totalBytes = null,
                        )
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (totalRead <= 0L) {
                throw ModelTransferException(
                    reason = ModelTransferFailureReason.EMPTY_FILE,
                    message = "Selected model file is empty",
                )
            }
            val sha256 = digest.digest().joinToString(separator = "") { "%02x".format(it) }
            return DownloadedArtifact(byteSize = totalRead, sha256 = sha256)
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
    }

    private fun snapshotCurrentModel(): LocalModelState {
        val file = modelFile
        if (!file.isFile) {
            cachedHash = null
            return LocalModelState.Missing
        }
        val byteSize = file.length()
        if (byteSize <= 0L) {
            cachedHash = null
            return LocalModelState.Missing
        }
        val modifiedMs = file.lastModified()
        val existing = cachedHash
        val sha256 = if (existing != null && existing.byteSize == byteSize && existing.lastModifiedMs == modifiedMs) {
            existing.sha256
        } else {
            computeFileSha256(file).also { hash ->
                cachedHash = CachedModelHash(byteSize, modifiedMs, hash)
            }
        }
        return buildPresentState(byteSize, sha256)
    }

    private fun buildPresentState(byteSize: Long, sha256: String): LocalModelState.Present {
        val status = if (sha256.equals(pinnedSpec.expectedSha256, ignoreCase = true)) {
            HashMatchStatus.MATCHES_PINNED
        } else {
            HashMatchStatus.MISMATCH_WITH_PINNED
        }
        return LocalModelState.Present(
            file = modelFile,
            byteSize = byteSize,
            sha256 = sha256,
            hashMatchStatus = status,
        )
    }

    private fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString(separator = "") { "%02x".format(it) }
    }

    private fun commitTempFile(source: File, target: File) {
        target.parentFile?.mkdirs()
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private data class CachedModelHash(
        val byteSize: Long,
        val lastModifiedMs: Long,
        val sha256: String,
    )

    companion object {
        private const val MODEL_DIR_NAME = "source_separation"
        private const val MODEL_FILE_NAME = "model.tflite"
        private const val PART_FILE_NAME = "model.tflite.part"
    }
}