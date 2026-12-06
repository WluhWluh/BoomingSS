package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BundledCpuInferenceSessionTest {

    private val testDir = Files.createTempDirectory("bundled-cpu-session-test").toFile()

    @After
    fun cleanup() {
        testDir.deleteRecursively()
    }

    private class FakeNativeBridge(
        private val createError: Throwable? = null,
        private val returnNullHandle: Boolean = false,
        private val executionNodes: Int = 1,
    ) : BsTfcTdfNativeBridge {
        private class SlotState(var acc: Float = 0f)

        var createCalls = 0
        var lastModelPath: String? = null
        var lastNumThreads: Int = -1
        var lastCreateThread: Thread? = null
        val configureHistory = mutableListOf<Int>()
        var destroyCalls = 0
        private var nextHandle = 100L
        private val openHandles = mutableMapOf<Long, MutableList<SlotState>>()

        override fun create(modelPath: String, numThreads: Int): Long {
            createCalls++
            lastModelPath = modelPath
            lastNumThreads = numThreads
            lastCreateThread = Thread.currentThread()
            createError?.let { throw it }
            if (returnNullHandle) return 0L
            val handle = nextHandle++
            openHandles[handle] = MutableList(1) { SlotState() }
            return handle
        }

        override fun configurePairCount(handle: Long, pairCount: Int) {
            val slots = requireNotNull(openHandles[handle]) { "Invalid handle $handle" }
            configureHistory += pairCount
            slots.clear()
            repeat(pairCount) { slots.add(SlotState()) }
        }

        override fun runPair(
            handle: Long,
            pairIndex: Int,
            packedIn: FloatArray,
            envIn: FloatArray,
            vocalOut: FloatArray,
        ) {
            val slots = requireNotNull(openHandles[handle]) { "Invalid handle $handle" }
            val state = slots[pairIndex]
            state.acc += packedIn[0] + envIn[0] * 0.01f
            vocalOut[0] = state.acc
        }

        override fun resetPairCache(handle: Long, pairIndex: Int) {
            val slots = requireNotNull(openHandles[handle]) { "Invalid handle $handle" }
            slots[pairIndex].acc = 0f
        }

        override fun resetCaches(handle: Long) {
            val slots = requireNotNull(openHandles[handle]) { "Invalid handle $handle" }
            slots.forEach { it.acc = 0f }
        }

        override fun getExecutionPlanNodes(handle: Long): Int {
            requireNotNull(openHandles[handle]) { "Invalid handle $handle" }
            return executionNodes
        }

        override fun destroy(handle: Long) {
            destroyCalls++
            openHandles.remove(handle)
        }
    }

    @Test
    fun `recommended cpu threads reserves one core and caps at four`() {
        assertEquals(1, BundledCpuRuntimeProvider.recommendedCpuThreads(0))
        assertEquals(1, BundledCpuRuntimeProvider.recommendedCpuThreads(1))
        assertEquals(1, BundledCpuRuntimeProvider.recommendedCpuThreads(2))
        assertEquals(2, BundledCpuRuntimeProvider.recommendedCpuThreads(3))
        assertEquals(3, BundledCpuRuntimeProvider.recommendedCpuThreads(4))
        assertEquals(4, BundledCpuRuntimeProvider.recommendedCpuThreads(5))
        assertEquals(4, BundledCpuRuntimeProvider.recommendedCpuThreads(8))
        assertEquals(4, BundledCpuRuntimeProvider.recommendedCpuThreads(16))
    }

    @Test
    fun `runtime provider applies default and explicit thread counts`() = runBlocking {
        val modelFile = writeValidModel(cacheShape = intArrayOf(1, 262_144))
        val bridge = FakeNativeBridge()
        val provider = BundledCpuRuntimeProvider(
            nativeBridge = bridge,
            availableProcessorsProvider = { 4 },
        )

        val defaultSession = provider.createSession(modelFile, numThreads = null).getOrThrow()
        assertEquals(3, defaultSession.actualCpuThreads)
        assertEquals(3, bridge.lastNumThreads)
        assertEquals(modelFile.absolutePath, bridge.lastModelPath)
        assertEquals(Thread.currentThread(), bridge.lastCreateThread)
        defaultSession.close()

        val explicitSession = provider.createSession(modelFile, numThreads = 2).getOrThrow()
        assertEquals(2, explicitSession.actualCpuThreads)
        assertEquals(2, bridge.lastNumThreads)
        explicitSession.close()
    }

    @Test
    fun `preflight rejects missing corrupt and mismatched models before calling native create`() {
        val bridge = FakeNativeBridge()

        val missingError = assertThrowsSessionCreation {
            BundledCpuInferenceSession.create(File(testDir, "missing.tflite"), 2, bridge)
        }
        assertEquals(SessionCreationFailureReason.MODEL_FILE_MISSING, missingError.reason)

        val corruptFile = File(testDir, "corrupt.tflite").apply { writeBytes(ByteArray(32) { 0x7f }) }
        val corruptError = assertThrowsSessionCreation {
            BundledCpuInferenceSession.create(corruptFile, 2, bridge)
        }
        assertEquals(SessionCreationFailureReason.INVALID_TFLITE_FORMAT, corruptError.reason)

        val mismatchFile = writeModel(
            inputShapes = listOf(
                CausalBand5ModelContract.INPUT_PACKED_SHAPE,
                CausalBand5ModelContract.INPUT_ENV_SHAPE,
                intArrayOf(1, 221_184),
            ),
            outputShapes = listOf(
                CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
                intArrayOf(1, 262_144),
            ),
        )
        val mismatchError = assertThrowsSessionCreation {
            BundledCpuInferenceSession.create(mismatchFile, 2, bridge)
        }
        assertEquals(SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH, mismatchError.reason)
        assertEquals("Native create must not be invoked after preflight failure", 0, bridge.createCalls)
    }

    @Test
    fun `native load and init errors map to expected failure reasons`() {
        val modelFile = writeValidModel()

        val linkError = assertThrowsSessionCreation {
            BundledCpuInferenceSession.create(
                modelFile = modelFile,
                numThreads = 2,
                nativeBridge = FakeNativeBridge(createError = UnsatisfiedLinkError("missing .so")),
            )
        }
        assertEquals(SessionCreationFailureReason.RUNTIME_UNAVAILABLE, linkError.reason)

        val initError = assertThrowsSessionCreation {
            BundledCpuInferenceSession.create(
                modelFile = modelFile,
                numThreads = 2,
                nativeBridge = FakeNativeBridge(createError = IllegalStateException("xnnpack failed")),
            )
        }
        assertEquals(SessionCreationFailureReason.DELEGATE_INIT_FAILED, initError.reason)

        val nullHandleError = assertThrowsSessionCreation {
            BundledCpuInferenceSession.create(
                modelFile = modelFile,
                numThreads = 2,
                nativeBridge = FakeNativeBridge(returnNullHandle = true),
            )
        }
        assertEquals(SessionCreationFailureReason.DELEGATE_INIT_FAILED, nullHandleError.reason)
    }

    @Test
    fun `elastic pair scaling preserves slot isolation idempotent reconfigure and safe close`() {
        val modelFile = writeValidModel()
        val bridge = FakeNativeBridge(executionNodes = 1)
        val session = BundledCpuInferenceSession.create(modelFile, numThreads = 4, nativeBridge = bridge)

        assertEquals(1, session.activePairCount)
        assertEquals(1, session.executionPlanNodes())

        session.configurePairCount(6)
        assertEquals(6, session.activePairCount)
        assertEquals(listOf(6), bridge.configureHistory)

        val packed = FloatArray(BundledCpuInferenceSession.PACKED_FLOAT_COUNT)
        val env = FloatArray(BundledCpuInferenceSession.ENV_FLOAT_COUNT)
        val vocal = FloatArray(BundledCpuInferenceSession.VOCAL_FLOAT_COUNT)
        val expected = FloatArray(6)

        for (step in 1..2) {
            for (p in 0 until 6) {
                val delta = (p + 1) * 10f
                packed[0] = delta
                session.runPair(p, packed, env, vocal)
                expected[p] += delta
                assertEquals("Slot $p state bleed on step $step", expected[p], vocal[0], 1e-5f)
            }
        }

        // Same-count configurePairCount(6) must be a no-op and must not wipe active caches.
        session.configurePairCount(6)
        assertEquals(listOf(6), bridge.configureHistory)
        packed[0] = 5f
        session.runPair(0, packed, env, vocal)
        expected[0] += 5f
        assertEquals(expected[0], vocal[0], 1e-5f)

        // resetPairCache(2) clears only slot 2.
        session.resetPairCache(2)
        expected[2] = 0f
        for (p in 0 until 6) {
            packed[0] = 1f
            session.runPair(p, packed, env, vocal)
            expected[p] += 1f
            assertEquals(expected[p], vocal[0], 1e-5f)
        }

        // resetCaches() clears all slots.
        session.resetCaches()
        packed[0] = 7f
        session.runPair(0, packed, env, vocal)
        assertEquals(7f, vocal[0], 1e-5f)

        // Expand up to 24 and shrink back to 1.
        session.configurePairCount(24)
        assertEquals(24, session.activePairCount)
        session.configurePairCount(1)
        assertEquals(1, session.activePairCount)
        assertEquals(listOf(6, 24, 1), bridge.configureHistory)

        // Idempotent close destroys native handle once; post-close calls fail fast.
        session.close()
        session.close()
        assertEquals(1, bridge.destroyCalls)

        var threwAfterClose = false
        try {
            session.configurePairCount(1)
        } catch (_: IllegalStateException) {
            threwAfterClose = true
        }
        assertTrue(threwAfterClose)
    }

    @Test
    fun `invalid pair counts indices and tensor lengths fail fast`() {
        val session = BundledCpuInferenceSession.create(writeValidModel(), 2, FakeNativeBridge())
        try {
            for (badCount in intArrayOf(0, -1, 25)) {
                var threw = false
                try {
                    session.configurePairCount(badCount)
                } catch (_: IllegalArgumentException) {
                    threw = true
                }
                assertTrue("Expected pairCount=$badCount to fail", threw)
            }

            val packed = FloatArray(BundledCpuInferenceSession.PACKED_FLOAT_COUNT)
            val env = FloatArray(BundledCpuInferenceSession.ENV_FLOAT_COUNT)
            val vocal = FloatArray(BundledCpuInferenceSession.VOCAL_FLOAT_COUNT)

            var threwPairIndex = false
            try {
                session.runPair(1, packed, env, vocal)
            } catch (_: IllegalArgumentException) {
                threwPairIndex = true
            }
            assertTrue(threwPairIndex)

            var threwPacked = false
            try {
                session.runPair(0, FloatArray(10), env, vocal)
            } catch (_: IllegalArgumentException) {
                threwPacked = true
            }
            assertTrue(threwPacked)

            var threwEnv = false
            try {
                session.runPair(0, packed, FloatArray(10), vocal)
            } catch (_: IllegalArgumentException) {
                threwEnv = true
            }
            assertTrue(threwEnv)

            var threwVocal = false
            try {
                session.runPair(0, packed, env, FloatArray(10))
            } catch (_: IllegalArgumentException) {
                threwVocal = true
            }
            assertTrue(threwVocal)
        } finally {
            session.close()
        }
    }

    private fun assertThrowsSessionCreation(block: () -> Unit): SessionCreationException {
        try {
            block()
        } catch (error: SessionCreationException) {
            return error
        }
        throw AssertionError("Expected SessionCreationException")
    }

    private fun writeValidModel(cacheShape: IntArray = CausalBand5ModelContract.INPUT_CACHE_SHAPE): File =
        writeModel(
            inputShapes = listOf(
                CausalBand5ModelContract.INPUT_PACKED_SHAPE,
                CausalBand5ModelContract.INPUT_ENV_SHAPE,
                cacheShape,
            ),
            outputShapes = listOf(
                CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
                cacheShape,
            ),
        )

    private fun writeModel(
        inputShapes: List<IntArray>,
        outputShapes: List<IntArray>,
    ): File {
        val bytes = MinimalTfliteBuilder(inputShapes, outputShapes).build()
        return File(testDir, "model-${System.nanoTime()}.tflite").apply { writeBytes(bytes) }
    }

    private class MinimalTfliteBuilder(
        private val inputShapes: List<IntArray>,
        private val outputShapes: List<IntArray>,
    ) {
        private val bytes = ByteArray(4096)
        private var position = 8

        fun build(): ByteArray {
            bytes[4] = 'T'.code.toByte()
            bytes[5] = 'F'.code.toByte()
            bytes[6] = 'L'.code.toByte()
            bytes[7] = '3'.code.toByte()

            val model = table(intArrayOf(0, 0, 4), objectSize = 8)
            val subgraphs = offsetVector(1)
            putOffset(model + 4, subgraphs.start)
            putInt(0, model)

            val subgraph = table(intArrayOf(4, 8, 12), objectSize = 16)
            putOffset(subgraphs.data, subgraph)

            val shapes = inputShapes + outputShapes
            val tensors = offsetVector(shapes.size)
            val inputs = intVector(inputShapes.indices.toList())
            val outputs = intVector(inputShapes.size until shapes.size)
            putOffset(subgraph + 4, tensors.start)
            putOffset(subgraph + 8, inputs.start)
            putOffset(subgraph + 12, outputs.start)

            shapes.forEachIndexed { index, shape ->
                val tensor = table(intArrayOf(4, 8), objectSize = 12)
                putOffset(tensors.data + index * 4, tensor)
                bytes[tensor + 8] = 0 // FLOAT32
                putOffset(tensor + 4, intVector(shape.toList()).start)
            }

            return bytes.copyOf(position)
        }

        private fun table(fieldOffsets: IntArray, objectSize: Int): Int {
            align(2)
            val vtable = position
            writeShort(4 + fieldOffsets.size * 2)
            writeShort(objectSize)
            fieldOffsets.forEach(::writeShort)

            align(4)
            val table = position
            writeInt(table - vtable)
            repeat(objectSize - 4) { writeByte(0) }
            return table
        }

        private fun offsetVector(size: Int): Vector {
            align(4)
            val start = position
            writeInt(size)
            val data = position
            repeat(size) { writeInt(0) }
            return Vector(start, data)
        }

        private fun intVector(values: Iterable<Int>): Vector {
            val elements = values.toList()
            align(4)
            val start = position
            writeInt(elements.size)
            val data = position
            elements.forEach(::writeInt)
            return Vector(start, data)
        }

        private fun putOffset(field: Int, target: Int) = putInt(field, target - field)

        private fun putInt(offset: Int, value: Int) {
            bytes[offset] = value.toByte()
            bytes[offset + 1] = (value ushr 8).toByte()
            bytes[offset + 2] = (value ushr 16).toByte()
            bytes[offset + 3] = (value ushr 24).toByte()
        }

        private fun writeInt(value: Int) {
            putInt(position, value)
            position += 4
        }

        private fun writeShort(value: Int) {
            bytes[position] = value.toByte()
            bytes[position + 1] = (value ushr 8).toByte()
            position += 2
        }

        private fun writeByte(value: Int) {
            bytes[position++] = value.toByte()
        }

        private fun align(alignment: Int) {
            while (position % alignment != 0) writeByte(0)
        }

        private data class Vector(val start: Int, val data: Int)
    }
}