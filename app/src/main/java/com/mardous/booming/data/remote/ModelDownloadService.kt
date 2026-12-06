package com.mardous.booming.data.remote

import com.mardous.booming.core.model.separation.ModelTransferException
import com.mardous.booming.core.model.separation.ModelTransferFailureReason
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class DownloadedArtifact(
    val byteSize: Long,
    val sha256: String,
)

internal fun createModelDownloadOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .followRedirects(true)
    .followSslRedirects(true)
    .cache(null)
    .build()

internal class ModelDownloadService(
    private val callFactory: Call.Factory = createModelDownloadOkHttpClient(),
    private val mirrorResolver: GitHubMirrorResolver = GitHubMirrorResolver(),
) {
    suspend fun downloadOfficial(
        spec: PinnedReleaseModelSpec,
        tempFile: File,
        onProgress: (usingMirror: Boolean, downloadedBytes: Long, totalBytes: Long?) -> Unit = { _, _, _ -> },
    ): Result<DownloadedArtifact> = withContext(Dispatchers.IO) {
        val candidates = mirrorResolver.resolve(spec.primaryUrl)
        var lastError: Throwable? = null

        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            try {
                val artifact = streamToTempFile(
                    url = candidate.url,
                    tempFile = tempFile,
                    maxBytes = spec.expectedByteSize,
                    expectedExactBytes = spec.expectedByteSize,
                    expectedSha256 = spec.expectedSha256,
                    onBytes = { read, reportedTotal ->
                        onProgress(candidate.usingMirror, read, reportedTotal ?: spec.expectedByteSize)
                    },
                )
                return@withContext Result.success(artifact)
            } catch (cancelled: CancellationException) {
                tempFile.delete()
                throw cancelled
            } catch (error: Throwable) {
                tempFile.delete()
                // OkHttp turns call.cancel() into IOException("Canceled"); stop before trying mirrors
                currentCoroutineContext().ensureActive()
                lastError = error
            }
        }

        Result.failure(
            lastError ?: ModelTransferException(
                reason = ModelTransferFailureReason.TRANSFER_FAILED,
                message = "All download attempts failed",
            ),
        )
    }

    suspend fun downloadCustomUrl(
        url: String,
        tempFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ): Result<DownloadedArtifact> = withContext(Dispatchers.IO) {
        val parsed = url.trim().toHttpUrlOrNull()
            ?: return@withContext Result.failure(
                ModelTransferException(
                    reason = ModelTransferFailureReason.INVALID_URL,
                    message = "Invalid download URL",
                ),
            )
        if (!parsed.isHttps) {
            return@withContext Result.failure(
                ModelTransferException(
                    reason = ModelTransferFailureReason.HTTPS_REQUIRED,
                    message = "Only HTTPS URLs are supported",
                ),
            )
        }

        try {
            val artifact = streamToTempFile(
                url = parsed.toString(),
                tempFile = tempFile,
                maxBytes = MAX_CUSTOM_MODEL_BYTES,
                expectedExactBytes = null,
                expectedSha256 = null,
                onBytes = onProgress,
            )
            Result.success(artifact)
        } catch (cancelled: CancellationException) {
            tempFile.delete()
            throw cancelled
        } catch (error: Throwable) {
            tempFile.delete()
            currentCoroutineContext().ensureActive()
            Result.failure(error)
        }
    }

    internal suspend fun streamToTempFile(
        url: String,
        tempFile: File,
        maxBytes: Long,
        expectedExactBytes: Long? = null,
        expectedSha256: String? = null,
        onBytes: (downloadedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ): DownloadedArtifact = withContext(Dispatchers.IO) {
        tempFile.parentFile?.mkdirs()
        tempFile.delete()

        val request = Request.Builder()
            .url(url)
            // Keep Content-Length aligned with raw artifact bytes
            .header("Accept-Encoding", "identity")
            .get()
            .build()

        val call = callFactory.newCall(request)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw ModelTransferException(
                        reason = ModelTransferFailureReason.HTTP_ERROR,
                        httpStatusCode = response.code,
                        message = "HTTP ${response.code} from $url",
                    )
                }

                val body = response.body
                val contentLength = body.contentLength()
                if (expectedExactBytes != null && contentLength >= 0L && contentLength != expectedExactBytes) {
                    throw ModelTransferException(
                        reason = ModelTransferFailureReason.INCOMPLETE_DOWNLOAD,
                        message = "Unexpected Content-Length $contentLength (expected $expectedExactBytes)",
                    )
                }
                if (contentLength > maxBytes) {
                    throw ModelTransferException(
                        reason = ModelTransferFailureReason.FILE_TOO_LARGE,
                        message = "Content-Length $contentLength exceeds limit $maxBytes",
                    )
                }

                val isHtmlContentType = body.contentType()?.let {
                    it.type.equals("text", ignoreCase = true) && it.subtype.equals("html", ignoreCase = true)
                } == true

                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(16 * 1024)
                val header = ByteArray(8)
                var headerCount = 0
                var totalRead = 0L

                FileOutputStream(tempFile, false).use { output ->
                    body.byteStream().use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            currentCoroutineContext().ensureActive()
                            if (read < 0) break
                            if (read == 0) continue

                            totalRead += read
                            if (totalRead > maxBytes) {
                                throw ModelTransferException(
                                    reason = if (expectedExactBytes != null) {
                                        ModelTransferFailureReason.INCOMPLETE_DOWNLOAD
                                    } else {
                                        ModelTransferFailureReason.FILE_TOO_LARGE
                                    },
                                    message = "Download exceeded limit $maxBytes bytes",
                                )
                            }

                            if (headerCount < header.size) {
                                val copyCount = minOf(read, header.size - headerCount)
                                System.arraycopy(buffer, 0, header, headerCount, copyCount)
                                headerCount += copyCount
                                if (isHtmlContentType && headerCount == header.size && !hasTfliteMagic(header)) {
                                    throw ModelTransferException(
                                        reason = ModelTransferFailureReason.HTML_ERROR_PAGE,
                                        message = "Received HTML error page instead of TFLite model",
                                    )
                                }
                            }

                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            onBytes(totalRead, contentLength.takeIf { it > 0L })
                        }
                    }
                    output.flush()
                    output.fd.sync()
                }

                if (totalRead <= 0L) {
                    throw ModelTransferException(
                        reason = ModelTransferFailureReason.EMPTY_FILE,
                        message = "Downloaded model is empty",
                    )
                }
                if (isHtmlContentType && (headerCount < header.size || !hasTfliteMagic(header))) {
                    throw ModelTransferException(
                        reason = ModelTransferFailureReason.HTML_ERROR_PAGE,
                        message = "Received HTML error page instead of TFLite model",
                    )
                }
                if (expectedExactBytes != null && totalRead != expectedExactBytes) {
                    throw ModelTransferException(
                        reason = ModelTransferFailureReason.INCOMPLETE_DOWNLOAD,
                        message = "Incomplete download: $totalRead != $expectedExactBytes bytes",
                    )
                }

                val sha256 = digest.digest().joinToString(separator = "") { "%02x".format(it) }
                if (expectedSha256 != null && !sha256.equals(expectedSha256, ignoreCase = true)) {
                    throw ModelTransferException(
                        reason = ModelTransferFailureReason.CHECKSUM_MISMATCH,
                        message = "SHA-256 mismatch: got $sha256",
                    )
                }

                DownloadedArtifact(byteSize = totalRead, sha256 = sha256)
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun hasTfliteMagic(header: ByteArray): Boolean =
        header.size >= 8 &&
            header[4] == 'T'.code.toByte() &&
            header[5] == 'F'.code.toByte() &&
            header[6] == 'L'.code.toByte() &&
            header[7] == '3'.code.toByte()

    companion object {
        const val MAX_CUSTOM_MODEL_BYTES = 64L * 1024L * 1024L
    }
}