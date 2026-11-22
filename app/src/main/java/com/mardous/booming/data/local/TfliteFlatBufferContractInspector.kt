package com.mardous.booming.data.local

import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

sealed interface TfliteModelCheckResult {
    data object Compatible : TfliteModelCheckResult
    data object MissingFile : TfliteModelCheckResult

    data class InvalidFormat(
        /** Technical detail for logs and diagnostics. */
        val diagnostic: String,
    ) : TfliteModelCheckResult

    data class ContractMismatch(
        /** Technical detail for logs and diagnostics. */
        val diagnostic: String,
    ) : TfliteModelCheckResult
}

/** Reads model I/O metadata before LiteRT enters its native model-loading path. */
object TfliteFlatBufferContractInspector {

    private val expectedInputShapes = arrayOf(
        CausalBand5ModelContract.INPUT_PACKED_SHAPE,
        CausalBand5ModelContract.INPUT_ENV_SHAPE,
        CausalBand5ModelContract.INPUT_CACHE_SHAPE,
    )
    private val expectedOutputShapes = arrayOf(
        CausalBand5ModelContract.OUTPUT_VOCAL_SHAPE,
        CausalBand5ModelContract.OUTPUT_CACHE_SHAPE,
    )

    fun inspect(modelFile: File): TfliteModelCheckResult {
        if (!modelFile.exists()) return TfliteModelCheckResult.MissingFile
        if (!modelFile.isFile) {
            return TfliteModelCheckResult.InvalidFormat("Model path is not a file")
        }

        return try {
            RandomAccessFile(modelFile, "r").use { file ->
                FlatBufferReader(file).inspect(expectedInputShapes, expectedOutputShapes)
            }
        } catch (exception: InvalidTfliteFlatBuffer) {
            TfliteModelCheckResult.InvalidFormat(
                exception.message ?: "Malformed TFLite FlatBuffer",
            )
        } catch (exception: IOException) {
            if (modelFile.exists()) {
                TfliteModelCheckResult.InvalidFormat("Unable to read model file")
            } else {
                TfliteModelCheckResult.MissingFile
            }
        }
    }

    private class FlatBufferReader(
        private val file: RandomAccessFile,
    ) {
        private val fileLength = file.length()

        fun inspect(
            inputShapes: Array<IntArray>,
            outputShapes: Array<IntArray>,
        ): TfliteModelCheckResult {
            if (fileLength < 8L) invalid("File is shorter than a TFLite header")
            if (
                byteAt(4) != 'T'.code ||
                byteAt(5) != 'F'.code ||
                byteAt(6) != 'L'.code ||
                byteAt(7) != '3'.code
            ) {
                invalid("Missing TFL3 identifier")
            }

            val rootTable = checkedOffset(uintAt(0))
            val subgraphs = vector(rootTable, 2)
                ?: return TfliteModelCheckResult.ContractMismatch("Model has no subgraphs")
            if (subgraphs.size == 0) {
                return TfliteModelCheckResult.ContractMismatch("Model has no subgraphs")
            }

            val subgraph = tableAt(subgraphs, 0)
            val inputs = vector(subgraph, 1)
                ?: return TfliteModelCheckResult.ContractMismatch("Subgraph has no inputs")
            val outputs = vector(subgraph, 2)
                ?: return TfliteModelCheckResult.ContractMismatch("Subgraph has no outputs")

            if (inputs.size != inputShapes.size) {
                return TfliteModelCheckResult.ContractMismatch(
                    "Expected ${inputShapes.size} inputs, found ${inputs.size}",
                )
            }
            if (outputs.size != outputShapes.size) {
                return TfliteModelCheckResult.ContractMismatch(
                    "Expected ${outputShapes.size} outputs, found ${outputs.size}",
                )
            }

            val tensors = vector(subgraph, 0) ?: invalid("Subgraph has no tensor table")
            checkIo("input", inputs, tensors, inputShapes)?.let { return it }
            checkIo("output", outputs, tensors, outputShapes)?.let { return it }

            return TfliteModelCheckResult.Compatible
        }

        private fun checkIo(
            kind: String,
            indices: Vector,
            tensors: Vector,
            expectedShapes: Array<IntArray>,
        ): TfliteModelCheckResult.ContractMismatch? {
            expectedShapes.forEachIndexed { index, expectedShape ->
                val tensorIndex = intAt(vectorElement(indices, index))
                if (tensorIndex < 0 || tensorIndex >= tensors.size) {
                    invalid("$kind[$index] references an invalid tensor")
                }

                val tensor = tableAt(tensors, tensorIndex)
                val typeField = tableField(tensor, 1, 1)
                val tensorType = if (typeField == null) 0 else byteAt(typeField)
                if (tensorType != 0) {
                    return TfliteModelCheckResult.ContractMismatch(
                        "$kind[$index] must use FLOAT32, found type $tensorType",
                    )
                }

                val shape = vector(tensor, 0)
                    ?: return TfliteModelCheckResult.ContractMismatch(
                        "$kind[$index] has no shape",
                    )
                if (shape.size != expectedShape.size) {
                    return TfliteModelCheckResult.ContractMismatch(
                        "$kind[$index] expected shape ${expectedShape.contentToString()}, " +
                            "found rank ${shape.size}",
                    )
                }

                expectedShape.forEachIndexed { dimension, expectedSize ->
                    val actualSize = intAt(vectorElement(shape, dimension))
                    if (actualSize != expectedSize) {
                        return TfliteModelCheckResult.ContractMismatch(
                            "$kind[$index] dim[$dimension] expected $expectedSize, got $actualSize",
                        )
                    }
                }
            }

            return null
        }

        private fun vector(table: Int, fieldIndex: Int): Vector? {
            val field = tableField(table, fieldIndex, 4) ?: return null
            val vector = relativeTarget(field)
            val size = uintAt(vector)
            if (size > Int.MAX_VALUE) invalid("Vector is too large")

            val data = checkedOffset(vector.toLong() + 4L)
            val byteLength = size * 4L
            if (byteLength > fileLength - data.toLong()) {
                invalid("Vector extends past the end of the file")
            }

            return Vector(data, size.toInt())
        }

        private fun tableAt(vector: Vector, index: Int): Int {
            return tableAt(vectorElement(vector, index))
        }

        private fun tableAt(offset: Int): Int {
            val table = relativeTarget(offset)
            validateTable(table)
            return table
        }

        private fun validateTable(table: Int): Pair<Int, Int> {
            requireRange(table, 4)
            val distance = intAt(table)
            if (distance == 0) invalid("Table has no vtable")
            val vtable = checkedOffset(table.toLong() - distance.toLong())
            requireRange(vtable, 4)
            val vtableSize = unsignedShortAt(vtable)
            val tableSize = unsignedShortAt(vtable + 2)
            if (vtableSize < 4 || vtableSize % 2 != 0 || tableSize < 4) {
                invalid("Invalid table or vtable size")
            }
            requireRange(vtable, vtableSize)
            requireRange(table, tableSize)
            return vtable to tableSize
        }

        private fun tableField(
            table: Int,
            fieldIndex: Int,
            fieldSize: Int,
        ): Int? {
            val (vtable, tableSize) = validateTable(table)
            val vtableSize = unsignedShortAt(vtable)

            val entry = 4 + fieldIndex * 2
            if (entry + 2 > vtableSize) return null

            val fieldOffset = unsignedShortAt(vtable + entry)
            if (fieldOffset == 0) return null
            if (fieldOffset < 4 || fieldOffset > tableSize - fieldSize) {
                invalid("Table field extends past its object")
            }

            return checkedOffset(table.toLong() + fieldOffset)
        }

        private fun vectorElement(vector: Vector, index: Int): Int {
            if (index < 0 || index >= vector.size) invalid("Vector index is out of bounds")
            return checkedOffset(vector.data.toLong() + index.toLong() * 4L)
        }

        private fun relativeTarget(offset: Int): Int {
            return checkedOffset(offset.toLong() + uintAt(offset))
        }

        private fun intAt(offset: Int): Int {
            requireRange(offset, 4)
            file.seek(offset.toLong())
            return Integer.reverseBytes(file.readInt())
        }

        private fun uintAt(offset: Int): Long {
            return intAt(offset).toLong() and 0xffff_ffffL
        }

        private fun unsignedShortAt(offset: Int): Int {
            requireRange(offset, 2)
            file.seek(offset.toLong())
            return file.readUnsignedByte() or (file.readUnsignedByte() shl 8)
        }

        private fun byteAt(offset: Int): Int {
            requireRange(offset, 1)
            file.seek(offset.toLong())
            return file.readUnsignedByte()
        }

        private fun requireRange(offset: Int, size: Int) {
            if (offset < 0 || size < 0 || offset.toLong() > fileLength - size.toLong()) {
                invalid("FlatBuffer offset is out of bounds")
            }
        }

        private fun checkedOffset(offset: Long): Int {
            if (offset < 0L || offset > Int.MAX_VALUE) {
                invalid("FlatBuffer offset is out of range")
            }
            return offset.toInt()
        }

        private fun invalid(message: String): Nothing {
            throw InvalidTfliteFlatBuffer(message)
        }

        private data class Vector(
            val data: Int,
            val size: Int,
        )
    }
}

private class InvalidTfliteFlatBuffer(
    message: String,
) : RuntimeException(message)