package com.mardous.booming.playback.separation

import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
import com.mardous.booming.data.local.TfliteFlatBufferContractInspector
import com.mardous.booming.data.local.TfliteModelCheckResult
import java.io.File

/** Thin internal wrapper over LiteRT [TensorBuffer] so multi-slot pooling & teardown can be unit-tested on JVM. */
internal interface LiteRtBufferHandle : AutoCloseable {
    fun writeFloat(data: FloatArray)
    fun readFloat(): FloatArray
}

/** Thin internal wrapper over LiteRT [CompiledModel] (always invokes positional `List` overloads). */
internal interface LiteRtCompiledModelHandle : AutoCloseable {
    fun createInputBuffers(): List<LiteRtBufferHandle>
    fun createOutputBuffers(): List<LiteRtBufferHandle>
    fun run(inputs: List<LiteRtBufferHandle>, outputs: List<LiteRtBufferHandle>)
}

private class RealLiteRtBufferHandle(
    val raw: TensorBuffer,
) : LiteRtBufferHandle {
    override fun writeFloat(data: FloatArray) = raw.writeFloat(data)
    override fun readFloat(): FloatArray = raw.readFloat()
    override fun close() = raw.close()
}

private class RealLiteRtCompiledModelHandle(
    private val raw: CompiledModel,
) : LiteRtCompiledModelHandle {
    // Reused raw Lists eliminate per-block wrapper list allocations on the audio worker thread.
    private val rawInputs = ArrayList<TensorBuffer>(CausalBand5ModelContract.INPUT_COUNT)
    private val rawOutputs = ArrayList<TensorBuffer>(CausalBand5ModelContract.OUTPUT_COUNT)

    override fun createInputBuffers(): List<LiteRtBufferHandle> =
        raw.createInputBuffers().map(::RealLiteRtBufferHandle)

    override fun createOutputBuffers(): List<LiteRtBufferHandle> =
        raw.createOutputBuffers().map(::RealLiteRtBufferHandle)

    override fun run(inputs: List<LiteRtBufferHandle>, outputs: List<LiteRtBufferHandle>) {
        rawInputs.clear()
        for (i in inputs.indices) {
            rawInputs.add((inputs[i] as RealLiteRtBufferHandle).raw)
        }
        rawOutputs.clear()
        for (i in outputs.indices) {
            rawOutputs.add((outputs[i] as RealLiteRtBufferHandle).raw)
        }
        // Must use positional List overload; Map overload hits a SIGABRT bug on Play Services runtime.
        raw.run(rawInputs, rawOutputs)
    }

    override fun close() = raw.close()
}

/**
 * Single-delegate, multi-slot LiteRT CPU inference session (`1..24` serial channel-pair slots).
 *
 * Maintains exactly ONE [CompiledModel] and one shared `(packed, env, vocal)` buffer set, while
 * lazily growing or shrinking independent `(cacheIn, cacheOut)` ping-pong buffer pairs per active
 * slot (`1` pair for stereo, `3` for 5.1, `4` for 7.1, `6` for 7.1.4 Atmos, `14` for 22.2).
 */
internal class LiteRtCpuInferenceSession private constructor(
    override val backendId: RuntimeBackendId,
    override val actualCpuThreads: Int,
    private val compiledModel: LiteRtCompiledModelHandle,
    private val packedBuffer: LiteRtBufferHandle,
    private val envBuffer: LiteRtBufferHandle,
    private val vocalBuffer: LiteRtBufferHandle,
    initialCacheIn: LiteRtBufferHandle,
    initialCacheOut: LiteRtBufferHandle,
    private val onClosed: () -> Unit,
) : SourceSeparationInferenceSession {

    private class PairCacheSlot(
        var cacheIn: LiteRtBufferHandle,
        var cacheOut: LiteRtBufferHandle,
        var primed: Boolean = false,
    )

    private val pairSlots = ArrayList<PairCacheSlot>(1).apply {
        add(PairCacheSlot(cacheIn = initialCacheIn, cacheOut = initialCacheOut, primed = false))
    }

    // Reused binding lists avoid per-block List allocations while keeping active handles swap-safe.
    private val runInputs = arrayListOf(packedBuffer, envBuffer, initialCacheIn)
    private val runOutputs = arrayListOf(vocalBuffer, initialCacheOut)
    private val zeroCache = FloatArray(CausalBand5ModelContract.CACHE_FLOAT_COUNT)
    private var closed = false

    internal val activePairCount: Int
        get() = pairSlots.size

    override fun configurePairCount(pairCount: Int) {
        check(!closed) { "LiteRtCpuInferenceSession is already closed" }
        require(pairCount in MIN_PAIR_COUNT..MAX_PAIR_COUNT) {
            "pairCount must be in $MIN_PAIR_COUNT..$MAX_PAIR_COUNT, got $pairCount"
        }
        val current = pairSlots.size
        if (pairCount == current) return

        if (pairCount > current) {
            val toAdd = pairCount - current
            val newlyAllocated = ArrayList<PairCacheSlot>(toAdd)
            var pendingIn: List<LiteRtBufferHandle>? = null
            var keptCacheIn: LiteRtBufferHandle? = null
            var pendingOut: List<LiteRtBufferHandle>? = null
            try {
                repeat(toAdd) {
                    val extraIn = compiledModel.createInputBuffers()
                    pendingIn = extraIn
                    if (extraIn.size != CausalBand5ModelContract.INPUT_COUNT) {
                        throw SessionCreationException(
                            reason = SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH,
                            message = "Expected ${CausalBand5ModelContract.INPUT_COUNT} input buffers during slot expansion, got ${extraIn.size}",
                        )
                    }
                    // Immediately release unused shared-slot duplicates (packed=0, env=1); keep cacheIn=2.
                    runCatching { extraIn[0].close() }
                    runCatching { extraIn[1].close() }
                    val cacheIn = extraIn[2]
                    pendingIn = null
                    keptCacheIn = cacheIn

                    val extraOut = compiledModel.createOutputBuffers()
                    pendingOut = extraOut
                    if (extraOut.size != CausalBand5ModelContract.OUTPUT_COUNT) {
                        throw SessionCreationException(
                            reason = SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH,
                            message = "Expected ${CausalBand5ModelContract.OUTPUT_COUNT} output buffers during slot expansion, got ${extraOut.size}",
                        )
                    }
                    // Immediately release unused vocal duplicate (vocal=0); keep cacheOut=1.
                    runCatching { extraOut[0].close() }
                    val cacheOut = extraOut[1]
                    pendingOut = null

                    newlyAllocated.add(PairCacheSlot(cacheIn = cacheIn, cacheOut = cacheOut, primed = false))
                    keptCacheIn = null
                }
            } catch (t: Throwable) {
                pendingIn?.forEach { runCatching { it.close() } }
                pendingOut?.forEach { runCatching { it.close() } }
                runCatching { keptCacheIn?.close() }
                for (i in newlyAllocated.lastIndex downTo 0) {
                    runCatching { newlyAllocated[i].cacheOut.close() }
                    runCatching { newlyAllocated[i].cacheIn.close() }
                }
                throw t
            }
            pairSlots.addAll(newlyAllocated)
        } else {
            for (i in pairSlots.lastIndex downTo pairCount) {
                val removed = pairSlots.removeAt(i)
                runCatching { removed.cacheOut.close() }
                runCatching { removed.cacheIn.close() }
            }
            runInputs[2] = pairSlots[0].cacheIn
            runOutputs[1] = pairSlots[0].cacheOut
        }

        // Per interface contract: changing active pair count clears all active slot caches.
        for (i in pairSlots.indices) {
            pairSlots[i].primed = false
        }
    }

    override fun runPair(
        pairIndex: Int,
        packedInput: FloatArray,
        envInput: FloatArray,
        vocalOutput: FloatArray,
    ) {
        check(!closed) { "LiteRtCpuInferenceSession is already closed" }
        require(pairIndex in 0 until pairSlots.size) {
            "pairIndex $pairIndex out of active range 0 until ${pairSlots.size}"
        }
        require(packedInput.size == PACKED_FLOAT_COUNT) {
            "packedInput length must be $PACKED_FLOAT_COUNT, got ${packedInput.size}"
        }
        require(envInput.size == ENV_FLOAT_COUNT) {
            "envInput length must be $ENV_FLOAT_COUNT, got ${envInput.size}"
        }
        require(vocalOutput.size >= VOCAL_FLOAT_COUNT) {
            "vocalOutput length must be >= $VOCAL_FLOAT_COUNT, got ${vocalOutput.size}"
        }

        val slot = pairSlots[pairIndex]
        packedBuffer.writeFloat(packedInput)
        envBuffer.writeFloat(envInput)
        if (!slot.primed) {
            slot.cacheIn.writeFloat(zeroCache)
            slot.primed = true
        }

        runInputs[2] = slot.cacheIn
        runOutputs[1] = slot.cacheOut
        compiledModel.run(runInputs, runOutputs)

        val vocal = vocalBuffer.readFloat()
        System.arraycopy(vocal, 0, vocalOutput, 0, minOf(vocal.size, vocalOutput.size))

        // True ping-pong swap: zero-copy feedback of 221,184 recurrent cache floats for this slot.
        val nextCacheIn = slot.cacheOut
        slot.cacheOut = slot.cacheIn
        slot.cacheIn = nextCacheIn
    }

    override fun resetPairCache(pairIndex: Int) {
        check(!closed) { "LiteRtCpuInferenceSession is already closed" }
        require(pairIndex in 0 until pairSlots.size) {
            "pairIndex $pairIndex out of active range 0 until ${pairSlots.size}"
        }
        pairSlots[pairIndex].primed = false
    }

    override fun resetCaches() {
        check(!closed) { "LiteRtCpuInferenceSession is already closed" }
        for (i in pairSlots.indices) {
            pairSlots[i].primed = false
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        // Strict reverse teardown: pair cache buffers -> shared I/O buffers -> CompiledModel -> onClosed().
        try {
            for (i in pairSlots.lastIndex downTo 0) {
                val slot = pairSlots[i]
                runCatching { slot.cacheOut.close() }
                runCatching { slot.cacheIn.close() }
            }
            pairSlots.clear()
            runCatching { vocalBuffer.close() }
            runCatching { envBuffer.close() }
            runCatching { packedBuffer.close() }
        } finally {
            try {
                runCatching { compiledModel.close() }
            } finally {
                onClosed()
            }
        }
    }

    companion object {
        const val MIN_PAIR_COUNT = 1
        const val MAX_PAIR_COUNT = AudioFormatGate.MAX_CHANNEL_COUNT // 24
        const val PACKED_FLOAT_COUNT = 1 * 8 * 1_024 * 4             // 32,768
        const val ENV_FLOAT_COUNT = 1 * 8 * 128 * 4                  // 4,096
        const val VOCAL_FLOAT_COUNT = 1 * 8 * 1_024 * 4              // 32,768

        internal fun validateModelContractOrThrow(modelFile: File) {
            when (val check = TfliteFlatBufferContractInspector.inspect(modelFile)) {
                is TfliteModelCheckResult.Compatible -> Unit
                is TfliteModelCheckResult.MissingFile -> throw SessionCreationException(
                    reason = SessionCreationFailureReason.MODEL_FILE_MISSING,
                    message = "Model file does not exist: ${modelFile.path}",
                )
                is TfliteModelCheckResult.InvalidFormat -> throw SessionCreationException(
                    reason = SessionCreationFailureReason.INVALID_TFLITE_FORMAT,
                    message = check.diagnostic,
                )
                is TfliteModelCheckResult.ContractMismatch -> throw SessionCreationException(
                    reason = SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH,
                    message = check.diagnostic,
                )
            }
        }

        fun create(
            backendId: RuntimeBackendId,
            environment: Environment,
            modelFile: File,
            numThreads: Int,
            onClosed: () -> Unit,
        ): LiteRtCpuInferenceSession {
            validateModelContractOrThrow(modelFile)

            val safeThreads = numThreads.coerceAtLeast(1)
            val options = CompiledModel.Options(Accelerator.CPU).apply {
                cpuOptions = CompiledModel.CpuOptions(numThreads = safeThreads)
            }

            val handle = try {
                // Explicit optionalEnv is required; omitting it falls back to dlopen("libLiteRt.so") and crashes.
                RealLiteRtCompiledModelHandle(
                    CompiledModel.create(modelFile.absolutePath, options, environment),
                )
            } catch (t: Throwable) {
                throw SessionCreationException(
                    reason = SessionCreationFailureReason.DELEGATE_INIT_FAILED,
                    message = t.message ?: "Failed to compile LiteRT CPU model",
                    cause = t,
                )
            }
            return createFromHandle(
                backendId = backendId,
                actualCpuThreads = safeThreads,
                compiledModel = handle,
                onClosed = onClosed,
            )
        }

        internal fun createFromHandle(
            backendId: RuntimeBackendId,
            actualCpuThreads: Int,
            compiledModel: LiteRtCompiledModelHandle,
            onClosed: () -> Unit,
        ): LiteRtCpuInferenceSession {
            val inputs = mutableListOf<LiteRtBufferHandle>()
            val outputs = mutableListOf<LiteRtBufferHandle>()
            try {
                inputs.addAll(compiledModel.createInputBuffers())
                outputs.addAll(compiledModel.createOutputBuffers())
                if (inputs.size != CausalBand5ModelContract.INPUT_COUNT ||
                    outputs.size != CausalBand5ModelContract.OUTPUT_COUNT
                ) {
                    throw SessionCreationException(
                        reason = SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH,
                        message = "Expected ${CausalBand5ModelContract.INPUT_COUNT} inputs and " +
                            "${CausalBand5ModelContract.OUTPUT_COUNT} outputs, got ${inputs.size} and ${outputs.size}",
                    )
                }
                return LiteRtCpuInferenceSession(
                    backendId = backendId,
                    actualCpuThreads = actualCpuThreads.coerceAtLeast(1),
                    compiledModel = compiledModel,
                    packedBuffer = inputs[0],
                    envBuffer = inputs[1],
                    vocalBuffer = outputs[0],
                    initialCacheIn = inputs[2],
                    initialCacheOut = outputs[1],
                    onClosed = onClosed,
                )
            } catch (t: Throwable) {
                // Do not call onClosed() here: LiteRtRuntimeResolver decrements refcount in its own catch block.
                outputs.forEach { runCatching { it.close() } }
                inputs.forEach { runCatching { it.close() } }
                runCatching { compiledModel.close() }
                if (t is SessionCreationException) throw t
                throw SessionCreationException(
                    reason = SessionCreationFailureReason.DELEGATE_INIT_FAILED,
                    message = t.message ?: "Failed to allocate LiteRT TensorBuffers",
                    cause = t,
                )
            }
        }
    }
}