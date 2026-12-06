package com.mardous.booming.data.remote

import com.mardous.booming.core.model.separation.ModelTransferException
import com.mardous.booming.core.model.separation.ModelTransferFailureReason
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

class ModelDownloadServiceTest {

    private val tempDir = Files.createTempDirectory("model-download-test").toFile()

    @After
    fun cleanup() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `direct download succeeds on primary url without hitting mirrors`() = runBlocking {
        val payload = validPayload(64)
        val spec = testSpec(payload)
        val requestedUrls = mutableListOf<String>()
        var observedEncoding: String? = null

        val service = ModelDownloadService(
            callFactory = fakeClient { request ->
                requestedUrls += request.url.toString()
                observedEncoding = request.header("Accept-Encoding")
                okBinaryResponse(request, payload)
            },
        )

        val partFile = File(tempDir, "model.tflite.part")
        val mirrorFlags = mutableListOf<Boolean>()
        val result = service.downloadOfficial(spec, partFile) { usingMirror, _, _ ->
            mirrorFlags += usingMirror
        }

        assertTrue(result.isSuccess)
        assertEquals(listOf(spec.primaryUrl), requestedUrls)
        assertEquals("identity", observedEncoding)
        assertTrue(mirrorFlags.all { !it })
        assertArrayEquals(payload, partFile.readBytes())
    }

    @Test
    fun `falls back to mirrors after timeout and http error`() = runBlocking {
        val payload = validPayload(64)
        val spec = testSpec(payload)
        val requestedUrls = mutableListOf<String>()
        val mirrorFlags = mutableListOf<Boolean>()

        val service = ModelDownloadService(
            callFactory = fakeClient { request ->
                val url = request.url.toString()
                requestedUrls += url
                when {
                    url == spec.primaryUrl -> throw IOException("connect timeout")
                    url.startsWith("https://ghfast.top/") -> errorResponse(request, 503)
                    url.startsWith("https://gh-proxy.com/") -> okBinaryResponse(request, payload)
                    else -> errorResponse(request, 500)
                }
            },
        )

        val partFile = File(tempDir, "model.tflite.part")
        val result = service.downloadOfficial(spec, partFile) { usingMirror, _, _ ->
            mirrorFlags += usingMirror
        }

        assertTrue(result.isSuccess)
        assertEquals(3, requestedUrls.size)
        assertTrue(requestedUrls[2].startsWith("https://gh-proxy.com/"))
        assertTrue(mirrorFlags.isNotEmpty() && mirrorFlags.all { it })
        assertArrayEquals(payload, partFile.readBytes())
    }

    @Test
    fun `rejects truncated html and bad hash across all candidates and removes temp file`() = runBlocking {
        val payload = validPayload(64)
        val spec = testSpec(payload)
        val wrongHashPayload = validPayload(64).also { it[10] = 0x55 }

        val service = ModelDownloadService(
            callFactory = fakeClient { request ->
                val url = request.url.toString()
                when {
                    url == spec.primaryUrl -> okBinaryResponse(request, payload.copyOf(32))
                    url.startsWith("https://ghfast.top/") ->
                        htmlResponse(request, "<html>rate limited</html>")
                    url.startsWith("https://gh-proxy.com/") ->
                        okBinaryResponse(request, wrongHashPayload)
                    else -> errorResponse(request, 404)
                }
            },
        )

        val partFile = File(tempDir, "model.tflite.part")
        val result = service.downloadOfficial(spec, partFile)

        assertTrue(result.isFailure)
        assertFalse("Temp file must be deleted after failed attempts", partFile.exists())
    }

    @Test
    fun `cancellation stops immediately without retrying mirrors`() = runBlocking {
        val payload = validPayload(64 * 1024)
        val spec = testSpec(payload)
        val requestedUrls = mutableListOf<String>()

        val service = ModelDownloadService(
            callFactory = fakeClient { request ->
                requestedUrls += request.url.toString()
                okBinaryResponse(request, payload)
            },
        )

        val partFile = File(tempDir, "model.tflite.part")
        var caughtCancellation = false
        val job = launch {
            try {
                service.downloadOfficial(spec, partFile) { _, downloaded, _ ->
                    if (downloaded > 0L) throw CancellationException("User cancelled")
                }
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        job.join()

        assertTrue(caughtCancellation)
        assertEquals(listOf(spec.primaryUrl), requestedUrls)
        assertFalse(partFile.exists())
    }

    @Test
    fun `custom and official download failures report structured ModelTransferFailureReason`() = runBlocking {
        val payload = validPayload(64)
        val wrongHashPayload = validPayload(64).also { it[10] = 0x55 }
        val spec = testSpec(payload)
        val service = ModelDownloadService(
            callFactory = fakeClient { request ->
                when (request.url.encodedPath) {
                    "/not-found.tflite" -> errorResponse(request, 404)
                    "/empty.tflite" -> okBinaryResponse(request, ByteArray(0))
                    "/html.tflite" -> htmlResponse(request, "<html>error</html>")
                    "/truncated.tflite" -> okBinaryResponse(request, payload.copyOf(32))
                    "/bad-hash.tflite" -> okBinaryResponse(request, wrongHashPayload)
                    else -> errorResponse(request, 500)
                }
            },
        )
        val partFile = File(tempDir, "model.tflite.part")

        val invalidUrlErr = service.downloadCustomUrl("not a url", partFile).exceptionOrNull() as ModelTransferException
        assertEquals(ModelTransferFailureReason.INVALID_URL, invalidUrlErr.reason)

        val httpSchemeErr = service.downloadCustomUrl("http://example.com/model.tflite", partFile).exceptionOrNull() as ModelTransferException
        assertEquals(ModelTransferFailureReason.HTTPS_REQUIRED, httpSchemeErr.reason)

        val http404Err = service.downloadCustomUrl("https://example.com/not-found.tflite", partFile).exceptionOrNull() as ModelTransferException
        assertEquals(ModelTransferFailureReason.HTTP_ERROR, http404Err.reason)
        assertEquals(404, http404Err.httpStatusCode)

        val emptyErr = service.downloadCustomUrl("https://example.com/empty.tflite", partFile).exceptionOrNull() as ModelTransferException
        assertEquals(ModelTransferFailureReason.EMPTY_FILE, emptyErr.reason)

        val htmlErr = service.downloadCustomUrl("https://example.com/html.tflite", partFile).exceptionOrNull() as ModelTransferException
        assertEquals(ModelTransferFailureReason.HTML_ERROR_PAGE, htmlErr.reason)

        val truncatedSpec = spec.copy(primaryUrl = "https://example.com/truncated.tflite")
        val incompleteErr = service.downloadOfficial(truncatedSpec, partFile).exceptionOrNull() as ModelTransferException
        assertEquals(ModelTransferFailureReason.INCOMPLETE_DOWNLOAD, incompleteErr.reason)

        val badHashSpec = spec.copy(primaryUrl = "https://example.com/bad-hash.tflite")
        val checksumErr = service.downloadOfficial(badHashSpec, partFile).exceptionOrNull() as ModelTransferException
        assertEquals(ModelTransferFailureReason.CHECKSUM_MISMATCH, checksumErr.reason)
    }

    private fun fakeClient(handler: (okhttp3.Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun okBinaryResponse(request: okhttp3.Request, bytes: ByteArray): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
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

    private fun validPayload(size: Int): ByteArray = ByteArray(size) { (it and 0xff).toByte() }.apply {
        this[4] = 'T'.code.toByte()
        this[5] = 'F'.code.toByte()
        this[6] = 'L'.code.toByte()
        this[7] = '3'.code.toByte()
    }

    private fun testSpec(payload: ByteArray): PinnedReleaseModelSpec {
        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }
        return PinnedReleaseModelSpec(
            modelId = "test_model",
            contractId = "test_contract",
            releaseTag = "v1.0.0",
            assetFileName = "model.tflite",
            primaryUrl = "https://github.com/WluhWluh/causal-bs-tfc-tdf/releases/download/v1.0.0/model.tflite",
            expectedByteSize = payload.size.toLong(),
            expectedSha256 = sha256,
        )
    }
}