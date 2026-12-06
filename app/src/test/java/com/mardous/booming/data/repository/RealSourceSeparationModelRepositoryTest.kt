package com.mardous.booming.data.repository

import com.mardous.booming.core.model.separation.HashMatchStatus
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferFailureReason
import com.mardous.booming.core.model.separation.ModelTransferSource
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import com.mardous.booming.data.remote.ModelDownloadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import okio.Source
import okio.Timeout
import okio.buffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RealSourceSeparationModelRepositoryTest {

    private val storageDir = Files.createTempDirectory("model-repo-test").toFile()

    @After
    fun cleanup() {
        storageDir.deleteRecursively()
    }

    @Test
    fun `custom github url bypasses mirrors and commits with mismatch status`() = runBlocking {
        val official = tflitePayload(64, seed = 1)
        val custom = tflitePayload(96, seed = 2)
        val spec = testSpec(official)
        val requestedUrls = mutableListOf<String>()

        val repo = createRepository(spec) { request ->
            val url = request.url.toString()
            requestedUrls += url
            okBinaryResponse(request, custom)
        }

        val customUrl = "https://github.com/custom-user/custom-repo/releases/download/v1/retrained.tflite"
        val result = repo.downloadModelFromUrl(customUrl)

        assertTrue(result.isSuccess)
        assertEquals(listOf(customUrl), requestedUrls)
        val present = result.getOrThrow()
        assertEquals(HashMatchStatus.MISMATCH_WITH_PINNED, present.hashMatchStatus)
        assertTrue(present.isAvailableForSession)
        assertEquals(ModelTransferState.Idle, repo.transferState.value)
        assertArrayEquals(custom, present.file.readBytes())
        assertFalse(File(storageDir, "model.tflite.part").exists())
    }

    @Test
    fun `custom url guards reject cleartext empty oversize and html without overwriting existing model`() = runBlocking {
        val official = tflitePayload(64, seed = 3)
        val spec = testSpec(official)
        val repo = createRepository(spec) { request ->
            when (request.url.encodedPath) {
                "/official.tflite" -> okBinaryResponse(request, official)
                "/empty.tflite" -> okBinaryResponse(request, ByteArray(0))
                "/oversize.tflite" -> oversizeResponse(request, ModelDownloadService.MAX_CUSTOM_MODEL_BYTES + 1L)
                "/page.html" -> htmlResponse(request, "<html>not a model</html>")
                else -> errorResponse(request, 404)
            }
        }

        assertTrue(repo.downloadModelFromUrl("https://example.com/official.tflite").isSuccess)
        val originalFile = (repo.inspectLocalModel() as LocalModelState.Present).file
        assertArrayEquals(official, originalFile.readBytes())

        // 1. Cleartext http://
        assertTrue(repo.downloadModelFromUrl("http://example.com/official.tflite").isFailure)
        val httpsFailure = repo.transferState.value as ModelTransferState.LastTransferFailed
        assertEquals(ModelTransferSource.CUSTOM_URL, httpsFailure.source)
        assertEquals(ModelTransferFailureReason.HTTPS_REQUIRED, httpsFailure.reason)

        // 2. HTTP 404
        assertTrue(repo.downloadModelFromUrl("https://example.com/missing.tflite").isFailure)
        val httpFailure = repo.transferState.value as ModelTransferState.LastTransferFailed
        assertEquals(ModelTransferFailureReason.HTTP_ERROR, httpFailure.reason)
        assertEquals(404, httpFailure.httpStatusCode)

        // 3. Empty 0 B
        assertTrue(repo.downloadModelFromUrl("https://example.com/empty.tflite").isFailure)
        assertEquals(
            ModelTransferFailureReason.EMPTY_FILE,
            (repo.transferState.value as ModelTransferState.LastTransferFailed).reason,
        )

        // 4. > 64 MiB
        assertTrue(repo.downloadModelFromUrl("https://example.com/oversize.tflite").isFailure)
        assertEquals(
            ModelTransferFailureReason.FILE_TOO_LARGE,
            (repo.transferState.value as ModelTransferState.LastTransferFailed).reason,
        )

        // 5. HTML error page
        assertTrue(repo.downloadModelFromUrl("https://example.com/page.html").isFailure)
        assertEquals(
            ModelTransferFailureReason.HTML_ERROR_PAGE,
            (repo.transferState.value as ModelTransferState.LastTransferFailed).reason,
        )

        assertArrayEquals(official, originalFile.readBytes())
        assertFalse(File(storageDir, "model.tflite.part").exists())
    }

    @Test
    fun `saf stream import tracks hash status rejects oversize and detects external file swap`() = runBlocking {
        val official = tflitePayload(64, seed = 4)
        val custom = tflitePayload(80, seed = 5)
        val repo = createRepository(testSpec(official)) { errorResponse(it, 500) }

        val first = repo.importLocalStream { ByteArrayInputStream(official) }
        assertTrue(first.isSuccess)
        assertEquals(HashMatchStatus.MATCHES_PINNED, first.getOrThrow().hashMatchStatus)

        val second = repo.importLocalStream { ByteArrayInputStream(custom) }
        assertTrue(second.isSuccess)
        assertEquals(HashMatchStatus.MISMATCH_WITH_PINNED, second.getOrThrow().hashMatchStatus)

        // Streaming > 64 MiB must fail and preserve the existing model
        val oversize = repo.importLocalStream { RepeatingZeroStream(ModelDownloadService.MAX_CUSTOM_MODEL_BYTES + 1L) }
        assertTrue(oversize.isFailure)
        assertEquals(
            ModelTransferFailureReason.FILE_TOO_LARGE,
            (repo.transferState.value as ModelTransferState.LastTransferFailed).reason,
        )
        assertArrayEquals(custom, File(storageDir, "model.tflite").readBytes())

        // Simulate external replacement on disk -> cache invalidates and matches official hash again
        val modelFile = File(storageDir, "model.tflite")
        modelFile.writeBytes(official)
        val inspected = repo.inspectLocalModel() as LocalModelState.Present
        assertEquals(HashMatchStatus.MATCHES_PINNED, inspected.hashMatchStatus)
        assertEquals(sha256(official), inspected.sha256)
    }

    @Test
    fun `cancellation preserves existing model and inspect cleans orphan part and delete yields missing`() = runBlocking {
        val official = tflitePayload(64, seed = 6)
        val spec = testSpec(official)
        val firstChunkWritten = CountDownLatch(1)
        val allowSecondChunk = CountDownLatch(1)

        val repo = createRepository(spec) { request ->
            if (request.url.toString() == spec.primaryUrl) {
                okBinaryResponse(request, official)
            } else {
                blockedStreamResponse(
                    request = request,
                    chunk = tflitePayload(64, seed = 7),
                    onFirstChunk = { firstChunkWritten.countDown() },
                    awaitNext = { allowSecondChunk.await(5, TimeUnit.SECONDS) },
                )
            }
        }

        assertTrue(repo.downloadOfficialModel().isSuccess)

        var cancelled = false
        val job = launch(Dispatchers.Default) {
            try {
                repo.downloadModelFromUrl("https://example.com/slow.tflite")
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        assertTrue("Stream did not start in time", firstChunkWritten.await(5, TimeUnit.SECONDS))
        repo.cancelTransfer()
        allowSecondChunk.countDown()
        job.join()

        assertTrue(cancelled)
        assertEquals(ModelTransferState.Idle, repo.transferState.value)
        assertArrayEquals(official, File(storageDir, "model.tflite").readBytes())
        assertFalse(File(storageDir, "model.tflite.part").exists())

        // Orphan .part cleanup
        val orphanPart = File(storageDir, "model.tflite.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertTrue(repo.inspectLocalModel() is LocalModelState.Present)
        assertFalse(orphanPart.exists())

        // Delete removes model and turns inspect into Missing
        repo.deleteLocalModel()
        assertEquals(LocalModelState.Missing, repo.inspectLocalModel())
        assertFalse(File(storageDir, "model.tflite").exists())
    }

    private fun createRepository(
        spec: PinnedReleaseModelSpec,
        handler: (okhttp3.Request) -> Response,
    ): RealSourceSeparationModelRepository {
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return RealSourceSeparationModelRepository(
            storageDir = storageDir,
            downloadService = ModelDownloadService(callFactory = client),
            openUriStream = { null },
            pinnedSpec = spec,
        )
    }

    private fun okBinaryResponse(request: okhttp3.Request, bytes: ByteArray): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
            .build()

    private fun oversizeResponse(request: okhttp3.Request, reportedLength: Long): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(object : ResponseBody() {
                override fun contentType(): MediaType = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = reportedLength
                override fun source(): BufferedSource = Buffer()
            })
            .build()

    private fun htmlResponse(request: okhttp3.Request, html: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(html.toResponseBody("text/html; charset=utf-8".toMediaType()))
            .build()

    private fun errorResponse(request: okhttp3.Request, code: Int): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Error")
            .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
            .build()

    private fun blockedStreamResponse(
        request: okhttp3.Request,
        chunk: ByteArray,
        onFirstChunk: () -> Unit,
        awaitNext: () -> Boolean,
    ): Response {
        val source = object : Source {
            private var reads = 0

            override fun read(sink: Buffer, byteCount: Long): Long {
                return when (reads++) {
                    0 -> {
                        sink.write(chunk)
                        onFirstChunk()
                        chunk.size.toLong()
                    }
                    1 -> {
                        awaitNext()
                        sink.write(chunk)
                        chunk.size.toLong()
                    }
                    else -> -1L
                }
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(
                object : ResponseBody() {
                    private val buffered = source.buffer()
                    override fun contentType(): MediaType = "application/octet-stream".toMediaType()
                    override fun contentLength(): Long = -1L
                    override fun source(): BufferedSource = buffered
                },
            )
            .build()
    }

    private fun tflitePayload(size: Int, seed: Int): ByteArray = ByteArray(size) { ((it + seed) and 0xff).toByte() }.apply {
        this[4] = 'T'.code.toByte()
        this[5] = 'F'.code.toByte()
        this[6] = 'L'.code.toByte()
        this[7] = '3'.code.toByte()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun testSpec(payload: ByteArray): PinnedReleaseModelSpec = PinnedReleaseModelSpec(
        modelId = "test_model",
        contractId = "test_contract",
        releaseTag = "v1.0.0",
        assetFileName = "model.tflite",
        primaryUrl = "https://github.com/WluhWluh/causal-bs-tfc-tdf/releases/download/v1.0.0/model.tflite",
        expectedByteSize = payload.size.toLong(),
        expectedSha256 = sha256(payload),
    )

    private class RepeatingZeroStream(private var remaining: Long) : InputStream() {
        override fun read(): Int = if (remaining-- > 0L) 0 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val count = minOf(len.toLong(), remaining).toInt()
            b.fill(0, off, off + count)
            remaining -= count
            return count
        }
    }
}