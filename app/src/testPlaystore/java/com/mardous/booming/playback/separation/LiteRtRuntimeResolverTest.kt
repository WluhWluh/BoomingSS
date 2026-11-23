package com.mardous.booming.playback.separation

import android.content.Context
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LiteRtRuntimeResolverTest {

    private val tempDir = Files.createTempDirectory("litert-resolver-test").toFile()

    @After
    fun cleanup() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `invalid or missing models fail preflight without initializing LiteRT environment`() = runBlocking {
        val backend = FakeBackend()
        var sessionFactoryCalls = 0
        val resolver = createResolver(backend) { _, _, _, threads, onClosed ->
            sessionFactoryCalls++
            FakeSession(threads, onClosed)
        }

        // 1. Missing file
        val missingFile = File(tempDir, "model.tflite")
        val missingResult = resolver.createSession(missingFile)
        assertFailureReason(SessionCreationFailureReason.MODEL_FILE_MISSING, missingResult)

        // 2. Truncated TFL3 header (would SIGSEGV in native LiteRtCreateModelFromFile if not blocked)
        val validBytes = buildContractModelBytes()
        missingFile.writeBytes(validBytes.copyOf(32))
        val truncatedResult = resolver.createSession(missingFile)
        assertFailureReason(SessionCreationFailureReason.INVALID_TFLITE_FORMAT, truncatedResult)

        // 3. Wrong output shape
        val mismatchedBytes = buildContractModelBytes(
            outputShapes = listOf(
                intArrayOf(1, 8, 1023, 4),
                CausalBand5ModelContract.OUTPUT_CACHE_SHAPE,
            ),
        )
        missingFile.writeBytes(mismatchedBytes)
        val mismatchResult = resolver.createSession(missingFile)
        assertFailureReason(SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH, mismatchResult)

        // Proof that LiteRT Environment and native session factory were never touched
        assertEquals(0, backend.createEnvironmentCalls)
        assertEquals(0, sessionFactoryCalls)
        assertEquals(SourceSeparationRuntimeState.Idle, resolver.state.value)
    }

    @Test
    fun `replacing corrupted file on disk recovers on next createSession without restart`() = runBlocking {
        val backend = FakeBackend()
        val resolver = createResolver(backend) { _, _, _, threads, onClosed ->
            FakeSession(threads, onClosed)
        }

        val modelFile = File(tempDir, "model.tflite").apply {
            writeBytes(ByteArray(24) { 0x42 })
        }

        // First attempt fails on corrupted bytes
        val firstAttempt = resolver.createSession(modelFile)
        assertFailureReason(SessionCreationFailureReason.INVALID_TFLITE_FORMAT, firstAttempt)
        assertEquals(0, backend.createEnvironmentCalls)

        // Overwrite the exact same file path with a valid v7 FlatBuffer -> immediate recovery
        modelFile.writeBytes(buildContractModelBytes())
        val recovered = resolver.createSession(modelFile)
        assertTrue("Expected instant recovery, got ${recovered.exceptionOrNull()}", recovered.isSuccess)
        assertEquals(1, backend.createEnvironmentCalls)

        val session = recovered.getOrThrow()
        // Request release while session is still open -> deferred until session.close()
        resolver.release()
        assertFalse("Environment must stay alive while session is open", backend.envClosed)

        session.close()
        assertTrue("Environment must close once active session closes", backend.envClosed)
        assertEquals(SourceSeparationRuntimeState.Idle, resolver.state.value)
    }

    @Test
    fun `delegate init failure releases refcount and maps to DELEGATE_INIT_FAILED`() = runBlocking {
        val backend = FakeBackend()
        val resolver = createResolver(backend) { _, _, _, _, _ ->
            throw IllegalStateException("Simulated XNNPACK compile error")
        }

        val modelFile = File(tempDir, "model.tflite").apply {
            writeBytes(buildContractModelBytes())
        }

        val result = resolver.createSession(modelFile)
        assertFailureReason(SessionCreationFailureReason.DELEGATE_INIT_FAILED, result)
        assertEquals(1, backend.createEnvironmentCalls)

        // Refcount must be back to 0 so release() immediately closes the cached environment
        resolver.release()
        assertTrue(backend.envClosed)
        assertEquals(SourceSeparationRuntimeState.Idle, resolver.state.value)
    }

    private fun createResolver(
        backend: FakeBackend,
        sessionFactory: (RuntimeBackendId, AutoCloseable, File, Int, () -> Unit) -> SourceSeparationInferenceSession,
    ): LiteRtRuntimeResolver = LiteRtRuntimeResolver(
        context = null,
        backends = listOf(backend),
        capability = SourceSeparationCapability(
            isVariantSupported = true,
            supportsDownloadableRuntime = false,
        ),
        abiChecker = { AbiGateResult(allowed = true, processAbi = "arm64-v8a") },
        sessionFactory = sessionFactory,
    )

    private fun assertFailureReason(
        expected: SessionCreationFailureReason,
        result: Result<SourceSeparationInferenceSession>,
    ) {
        assertTrue("Expected failure, got success", result.isFailure)
        val error = result.exceptionOrNull() as? SessionCreationException
        assertEquals(expected, error?.reason)
    }

    private class FakeBackend : LiteRtEnvironmentBackend {
        override val id: RuntimeBackendId = RuntimeBackendId.PLAY_SERVICES_CPU
        var createEnvironmentCalls = 0
        var envClosed = false

        override suspend fun probe(context: Context?): SourceSeparationRuntimeState =
            SourceSeparationRuntimeState.Ready(id)

        override suspend fun createEnvironment(
            context: Context?,
            allowDownload: Boolean,
        ): Result<AutoCloseable> {
            createEnvironmentCalls++
            envClosed = false
            return Result.success(AutoCloseable { envClosed = true })
        }

        override fun recommendedCpuThreads(processAbi: String?, availableProcessors: Int): Int =
            if (processAbi == "armeabi-v7a") 1 else 4
    }

    private class FakeSession(
        override val actualCpuThreads: Int,
        private val onClosed: () -> Unit,
    ) : SourceSeparationInferenceSession {
        override val backendId: RuntimeBackendId = RuntimeBackendId.PLAY_SERVICES_CPU
        private var closed = false

        override fun runPair(
            pairIndex: Int,
            packedInput: FloatArray,
            envInput: FloatArray,
            vocalOutput: FloatArray,
        ) = Unit

        override fun configurePairCount(pairCount: Int) = Unit

        override fun resetPairCache(pairIndex: Int) = Unit

        override fun resetCaches() = Unit

        override fun close() {
            if (!closed) {
                closed = true
                onClosed()
            }
        }
    }

    private fun buildContractModelBytes(
        inputShapes: List<IntArray> = listOf(
            CausalBand5ModelContract.INPUT_PACKED_SHAPE,
            CausalBand5ModelContract.INPUT_ENV_SHAPE,
            CausalBand5ModelContract.INPUT_CACHE_SHAPE,
        ),
        outputShapes: List<IntArray> = listOf(
            CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
            CausalBand5ModelContract.OUTPUT_CACHE_SHAPE,
        ),
    ): ByteArray {
        val bytes = ByteArray(2048)
        var position = 8

        fun align(alignment: Int) {
            val remainder = position % alignment
            if (remainder != 0) position += alignment - remainder
        }
        fun putInt(offset: Int, value: Int) {
            bytes[offset] = value.toByte()
            bytes[offset + 1] = (value ushr 8).toByte()
            bytes[offset + 2] = (value ushr 16).toByte()
            bytes[offset + 3] = (value ushr 24).toByte()
        }
        fun writeInt(value: Int) {
            putInt(position, value)
            position += 4
        }
        fun writeShort(value: Int) {
            bytes[position] = value.toByte()
            bytes[position + 1] = (value ushr 8).toByte()
            position += 2
        }
        fun putOffset(field: Int, target: Int) = putInt(field, target - field)
        fun table(fieldOffsets: IntArray, objectSize: Int): Int {
            align(2)
            val vtable = position
            writeShort(4 + fieldOffsets.size * 2)
            writeShort(objectSize)
            fieldOffsets.forEach(::writeShort)
            align(4)
            val table = position
            writeInt(table - vtable)
            position += objectSize - 4
            return table
        }
        fun offsetVector(size: Int): Pair<Int, Int> {
            align(4)
            val start = position
            writeInt(size)
            val data = position
            position += size * 4
            return start to data
        }
        fun intVector(values: Iterable<Int>): Int {
            val list = values.toList()
            align(4)
            val start = position
            writeInt(list.size)
            list.forEach(::writeInt)
            return start
        }

        bytes[4] = 'T'.code.toByte()
        bytes[5] = 'F'.code.toByte()
        bytes[6] = 'L'.code.toByte()
        bytes[7] = '3'.code.toByte()

        val model = table(intArrayOf(0, 0, 4), objectSize = 8)
        val (subgraphsStart, subgraphsData) = offsetVector(1)
        putOffset(model + 4, subgraphsStart)
        putInt(0, model)

        val subgraph = table(intArrayOf(4, 8, 12), objectSize = 16)
        putOffset(subgraphsData, subgraph)

        val shapes = inputShapes + outputShapes
        val (tensorsStart, tensorsData) = offsetVector(shapes.size)
        putOffset(subgraph + 4, tensorsStart)
        putOffset(subgraph + 8, intVector(inputShapes.indices))
        putOffset(subgraph + 12, intVector(inputShapes.size until shapes.size))

        shapes.forEachIndexed { index, shape ->
            val tensor = table(intArrayOf(4, 8), objectSize = 12)
            putOffset(tensorsData + index * 4, tensor)
            bytes[tensor + 8] = 0 // FLOAT32
            putOffset(tensor + 4, intVector(shape.toList()))
        }
        return bytes.copyOf(position)
    }
}