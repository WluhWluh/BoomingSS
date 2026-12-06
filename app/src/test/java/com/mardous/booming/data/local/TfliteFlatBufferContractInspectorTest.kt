package com.mardous.booming.data.local

import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class TfliteFlatBufferContractInspectorTest {

    private val testDirectory = Files.createTempDirectory("tflite-contract-test").toFile()

    @After
    fun removeTemporaryFiles() {
        testDirectory.deleteRecursively()
    }

    @Test
    fun `model with expected io is compatible`() {
        assertEquals(
            TfliteModelCheckResult.Compatible,
            inspect(modelBytes()),
        )
    }

    @Test
    fun `random bytes have invalid format`() {
        assertInvalidFormat(ByteArray(16) { 0x7f.toByte() })
    }

    @Test
    fun `truncated flatbuffer has invalid format`() {
        val model = modelBytes()
        assertInvalidFormat(model.copyOf(model.size - 1))
    }

    @Test
    fun `missing model file is reported`() {
        assertEquals(
            TfliteModelCheckResult.MissingFile,
            TfliteFlatBufferContractInspector.inspect(File(testDirectory, "missing.tflite")),
        )
    }

    @Test
    fun `wrong input count does not match the contract`() {
        assertContractMismatch(
            modelBytes(inputShapes = expectedInputShapes.dropLast(1)),
        )
    }

    @Test
    fun `wrong output count does not match the contract`() {
        assertContractMismatch(
            modelBytes(outputShapes = expectedOutputShapes.dropLast(1)),
        )
    }

    @Test
    fun `wrong tensor shape does not match the contract`() {
        assertContractMismatch(
            modelBytes(
                outputShapes = listOf(
                    intArrayOf(1, 8, 1024, 8),
                    expectedOutputShapes[1],
                ),
            ),
        )
    }

    @Test
    fun `non float32 io does not match the contract`() {
        assertContractMismatch(
            modelBytes(tensorTypes = listOf(0, 0, 0, 1, 0)),
        )
    }

    @Test
    fun `local fp16 and fp32 artifacts match the contract`() {
        val modelPaths = listOf(
            System.getenv("BSS_MODEL_FP16"),
            System.getenv("BSS_MODEL_FP32"),
        ).filterNotNull().filter { it.isNotBlank() }

        assumeTrue(
            "Set BSS_MODEL_FP16 and BSS_MODEL_FP32 to run this local artifact check",
            modelPaths.size == 2,
        )

        modelPaths.map(::File).forEach { modelFile ->
            assertEquals(
                modelFile.name,
                TfliteModelCheckResult.Compatible,
                TfliteFlatBufferContractInspector.inspect(modelFile),
            )
        }
    }

    /** Keeps malformed relative offsets outside the native CPU loading path. */
    @Test
    fun `out of bounds root table has invalid format`() {
        val model = modelBytes()
        model[0] = 0xff.toByte()
        model[1] = 0xff.toByte()
        model[2] = 0xff.toByte()
        model[3] = 0x7f.toByte()

        assertInvalidFormat(model)
    }

    @Test
    fun `dynamic cache sizes 262144 and 16384 are compatible`() {
        for (cacheShape in listOf(intArrayOf(1, 262_144), intArrayOf(1, 16_384), intArrayOf(1, 4, 4_096))) {
            assertEquals(
                TfliteModelCheckResult.Compatible,
                inspect(
                    modelBytes(
                        inputShapes = listOf(
                            CausalBand5ModelContract.INPUT_PACKED_SHAPE,
                            CausalBand5ModelContract.INPUT_ENV_SHAPE,
                            cacheShape,
                        ),
                        outputShapes = listOf(
                            CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
                            cacheShape,
                        ),
                    ),
                ),
            )
        }
    }

    @Test
    fun `mismatched input and output cache sizes do not match the contract`() {
        assertContractMismatch(
            modelBytes(
                inputShapes = listOf(
                    CausalBand5ModelContract.INPUT_PACKED_SHAPE,
                    CausalBand5ModelContract.INPUT_ENV_SHAPE,
                    intArrayOf(1, 262_144),
                ),
                outputShapes = listOf(
                    CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
                    intArrayOf(1, 221_184),
                ),
            ),
        )
    }

    @Test
    fun `empty zero or negative cache dimensions do not match the contract`() {
        for (badShape in listOf(intArrayOf(), intArrayOf(1, 0), intArrayOf(1, -1))) {
            assertContractMismatch(
                modelBytes(
                    inputShapes = listOf(
                        CausalBand5ModelContract.INPUT_PACKED_SHAPE,
                        CausalBand5ModelContract.INPUT_ENV_SHAPE,
                        badShape,
                    ),
                    outputShapes = listOf(
                        CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
                        badShape,
                    ),
                ),
            )
        }
    }

    @Test
    fun `cache exceeding 16M floats or overflowing int32 does not match the contract`() {
        for (oversizeShape in listOf(
            intArrayOf(1, CausalBand5ModelContract.MAX_CACHE_FLOAT_COUNT + 1),
            intArrayOf(65_536, 65_536),
        )) {
            assertContractMismatch(
                modelBytes(
                    inputShapes = listOf(
                        CausalBand5ModelContract.INPUT_PACKED_SHAPE,
                        CausalBand5ModelContract.INPUT_ENV_SHAPE,
                        oversizeShape,
                    ),
                    outputShapes = listOf(
                        CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
                        oversizeShape,
                    ),
                ),
            )
        }
    }

    @Test
    fun `non float32 cache tensor does not match the contract`() {
        assertContractMismatch(modelBytes(tensorTypes = listOf(0, 0, 1, 0, 0)))
        assertContractMismatch(modelBytes(tensorTypes = listOf(0, 0, 0, 0, 1)))
    }

    private fun inspect(bytes: ByteArray): TfliteModelCheckResult {
        val modelFile = File(testDirectory, "model-${System.nanoTime()}.tflite")
        modelFile.writeBytes(bytes)
        return TfliteFlatBufferContractInspector.inspect(modelFile)
    }

    private fun assertInvalidFormat(bytes: ByteArray) {
        val result = inspect(bytes)
        assertTrue("Expected invalid format, found $result", result is TfliteModelCheckResult.InvalidFormat)
    }

    private fun assertContractMismatch(bytes: ByteArray) {
        val result = inspect(bytes)
        assertTrue("Expected contract mismatch, found $result", result is TfliteModelCheckResult.ContractMismatch)
    }

    private fun modelBytes(
        inputShapes: List<IntArray> = expectedInputShapes,
        outputShapes: List<IntArray> = expectedOutputShapes,
        tensorTypes: List<Int> = List(inputShapes.size + outputShapes.size) { 0 },
    ): ByteArray {
        return FlatBufferFixtureBuilder(inputShapes, outputShapes, tensorTypes).build()
    }

    private val expectedInputShapes = listOf(
        CausalBand5ModelContract.INPUT_PACKED_SHAPE,
        CausalBand5ModelContract.INPUT_ENV_SHAPE,
        CausalBand5ModelContract.INPUT_CACHE_SHAPE,
    )

    private val expectedOutputShapes = listOf(
        CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
        CausalBand5ModelContract.OUTPUT_CACHE_SHAPE,
    )

    /** Builds only the TFLite tables required by the inspector tests. */
    private class FlatBufferFixtureBuilder(
        private val inputShapes: List<IntArray>,
        private val outputShapes: List<IntArray>,
        private val tensorTypes: List<Int>,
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
                putByte(tensor + 8, tensorTypes[index])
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

        private fun putOffset(field: Int, target: Int) {
            putInt(field, target - field)
        }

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

        private fun putByte(offset: Int, value: Int) {
            bytes[offset] = value.toByte()
        }

        private fun align(alignment: Int) {
            while (position % alignment != 0) writeByte(0)
        }

        private data class Vector(
            val start: Int,
            val data: Int,
        )
    }
}