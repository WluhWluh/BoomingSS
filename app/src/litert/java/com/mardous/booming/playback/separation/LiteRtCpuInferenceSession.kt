package com.mardous.booming.playback.separation

import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.RuntimeBackendId
import java.io.File

internal class LiteRtCpuInferenceSession private constructor(
    override val backendId: RuntimeBackendId,
    override val actualCpuThreads: Int,
    private val compiledModel: CompiledModel,
    private val inputBuffers: MutableList<TensorBuffer>,
    private val outputBuffers: MutableList<TensorBuffer>,
    private val onClosed: () -> Unit,
) : SourceSeparationInferenceSession {

    // Track original allocations separately from swapped ping-pong cache buffers for clean close
    private val allOwnedBuffers: List<TensorBuffer> = inputBuffers.toList() + outputBuffers.toList()
    private val zeroCache = FloatArray(CausalBand5ModelContract.CACHE_FLOAT_COUNT)
    private var cachePrimed = false
    private var closed = false

    override fun runPair(
        pairIndex: Int,
        packedInput: FloatArray,
        envInput: FloatArray,
        vocalOutput: FloatArray,
    ) {
        check(!closed) { "LiteRtCpuInferenceSession is already closed" }
        // Phase 1 skeleton targets stereo pair 0; Phase 3 adds per-pair ping-pong buffers (1..4 pairs)
        require(pairIndex == 0) { "Phase 1 session only supports pairIndex=0, got $pairIndex" }

        inputBuffers[0].writeFloat(packedInput)
        inputBuffers[1].writeFloat(envInput)
        if (!cachePrimed) {
            inputBuffers[2].writeFloat(zeroCache)
            cachePrimed = true
        }

        // Must use List overload; Map overload hits a SIGABRT bug on Play Services runtime
        compiledModel.run(inputBuffers, outputBuffers)

        val vocal = outputBuffers[0].readFloat()
        System.arraycopy(vocal, 0, vocalOutput, 0, minOf(vocal.size, vocalOutput.size))

        // Ping-pong swap avoids copying 221,184 floats per block
        val nextCache = outputBuffers[1]
        outputBuffers[1] = inputBuffers[2]
        inputBuffers[2] = nextCache
    }

    override fun resetCaches() {
        check(!closed) { "LiteRtCpuInferenceSession is already closed" }
        inputBuffers[2].writeFloat(zeroCache)
        cachePrimed = true
    }

    override fun close() {
        if (closed) return
        closed = true
        // Close TensorBuffers strictly before CompiledModel, then notify resolver refcount
        try {
            allOwnedBuffers.forEach { buffer -> runCatching { buffer.close() } }
        } finally {
            try {
                runCatching { compiledModel.close() }
            } finally {
                onClosed()
            }
        }
    }

    companion object {
        fun create(
            backendId: RuntimeBackendId,
            environment: Environment,
            modelFile: File,
            numThreads: Int,
            onClosed: () -> Unit,
        ): LiteRtCpuInferenceSession {
            val safeThreads = numThreads.coerceAtLeast(1)
            val options = CompiledModel.Options(Accelerator.CPU).apply {
                cpuOptions = CompiledModel.CpuOptions(numThreads = safeThreads)
            }
            // Explicit optionalEnv is required; omitting it falls back to dlopen("libLiteRt.so") and crashes
            val model = CompiledModel.create(modelFile.absolutePath, options, environment)
            val inputs = mutableListOf<TensorBuffer>()
            val outputs = mutableListOf<TensorBuffer>()
            try {
                inputs.addAll(model.createInputBuffers())
                outputs.addAll(model.createOutputBuffers())
                require(inputs.size == CausalBand5ModelContract.INPUT_COUNT) {
                    "Expected ${CausalBand5ModelContract.INPUT_COUNT} inputs, got ${inputs.size}"
                }
                require(outputs.size == CausalBand5ModelContract.OUTPUT_COUNT) {
                    "Expected ${CausalBand5ModelContract.OUTPUT_COUNT} outputs, got ${outputs.size}"
                }
                return LiteRtCpuInferenceSession(
                    backendId = backendId,
                    actualCpuThreads = safeThreads,
                    compiledModel = model,
                    inputBuffers = inputs,
                    outputBuffers = outputs,
                    onClosed = onClosed,
                )
            } catch (t: Throwable) {
                inputs.forEach { runCatching { it.close() } }
                outputs.forEach { runCatching { it.close() } }
                runCatching { model.close() }
                throw t
            }
        }
    }
}