package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SessionCreationException
import com.mardous.booming.core.model.separation.SessionCreationFailureReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtCpuInferenceSessionTest {

    /**
     * Stateful in-memory fake of [LiteRtCompiledModelHandle] that simulates recurrent cache feedback:
     *   `cacheOut[0] = cacheIn[0] + packed[0]`
     *   `vocal[0]    = cacheOut[0]`
     * and records every buffer allocation, `run` binding, and teardown event in strict order.
     */
    private class FakeCompiledModelHandle(
        private val failOnCreateInputCall: Int = -1,
        private val failOnCreateOutputCall: Int = -1,
        private val throwOnFirstBufferClose: Boolean = false,
    ) : LiteRtCompiledModelHandle {
        val events = mutableListOf<String>()
        val createdBuffers = mutableListOf<FakeBufferHandle>()
        var createInputCalls = 0
        var createOutputCalls = 0
        var runCalls = 0
        var modelClosed = false
        private var nextBufferId = 0
        private var threwOnCloseOnce = false

        val openBufferCount: Int
            get() = createdBuffers.count { !it.closed }

        override fun createInputBuffers(): List<LiteRtBufferHandle> {
            createInputCalls++
            if (createInputCalls == failOnCreateInputCall) {
                throw RuntimeException("Simulated createInputBuffers OOM on call #$createInputCalls")
            }
            val tag = if (createInputCalls == 1) "shared" else "extraIn#$createInputCalls"
            return listOf(
                alloc("$tag:packed", LiteRtCpuInferenceSession.PACKED_FLOAT_COUNT),
                alloc("$tag:env", LiteRtCpuInferenceSession.ENV_FLOAT_COUNT),
                alloc("$tag:cacheIn", CausalBand5ModelContract.CACHE_FLOAT_COUNT),
            )
        }

        override fun createOutputBuffers(): List<LiteRtBufferHandle> {
            createOutputCalls++
            if (createOutputCalls == failOnCreateOutputCall) {
                throw RuntimeException("Simulated createOutputBuffers OOM on call #$createOutputCalls")
            }
            val tag = if (createOutputCalls == 1) "shared" else "extraOut#$createOutputCalls"
            return listOf(
                alloc("$tag:vocal", LiteRtCpuInferenceSession.VOCAL_FLOAT_COUNT),
                alloc("$tag:cacheOut", CausalBand5ModelContract.CACHE_FLOAT_COUNT),
            )
        }

        override fun run(inputs: List<LiteRtBufferHandle>, outputs: List<LiteRtBufferHandle>) {
            require(!modelClosed) { "Model already closed" }
            require(inputs.size == 3 && outputs.size == 2)
            val packed = inputs[0] as FakeBufferHandle
            val env = inputs[1] as FakeBufferHandle
            val cacheIn = inputs[2] as FakeBufferHandle
            val vocal = outputs[0] as FakeBufferHandle
            val cacheOut = outputs[1] as FakeBufferHandle
            // Enforce true ping-pong invariant: cache input and output handles must never alias.
            assertNotSame("cacheIn and cacheOut aliased on run #$runCalls", cacheIn, cacheOut)
            assertTrue("Running on closed buffer", !packed.closed && !env.closed && !cacheIn.closed && !vocal.closed && !cacheOut.closed)

            val nextState = cacheIn.data[0] + packed.data[0] + env.data[0] * 0.01f
            cacheOut.data[0] = nextState
            vocal.data[0] = nextState
            runCalls++
            events.add("run:${cacheIn.id}->${cacheOut.id}")
        }

        override fun close() {
            modelClosed = true
            events.add("close:model")
        }

        private fun alloc(label: String, size: Int): FakeBufferHandle {
            val buf = FakeBufferHandle(id = nextBufferId++, label = label, size = size) { b ->
                events.add("close:buf:${b.label}#${b.id}")
                if (throwOnFirstBufferClose && !threwOnCloseOnce) {
                    threwOnCloseOnce = true
                    throw RuntimeException("Simulated native buffer close error")
                }
            }
            createdBuffers.add(buf)
            return buf
        }
    }

    private class FakeBufferHandle(
        val id: Int,
        val label: String,
        size: Int,
        private val onClose: (FakeBufferHandle) -> Unit,
    ) : LiteRtBufferHandle {
        val data = FloatArray(size)
        var closed = false

        override fun writeFloat(data: FloatArray) {
            check(!closed) { "writeFloat on closed buffer $label#$id" }
            require(data.size == this.data.size) { "Size mismatch: ${data.size} != ${this.data.size}" }
            System.arraycopy(data, 0, this.data, 0, data.size)
        }

        override fun readFloat(): FloatArray {
            check(!closed) { "readFloat on closed buffer $label#$id" }
            return data.copyOf()
        }

        override fun close() {
            if (closed) return
            closed = true
            onClose(this)
        }
    }

    @Test
    fun `elastic 1 to 14 to 1 pair scaling keeps single model isolates slots and frees unused handles`() {
        val model = FakeCompiledModelHandle()
        var closedCallbacks = 0
        val session = LiteRtCpuInferenceSession.createFromHandle(
            backendId = RuntimeBackendId.PLAY_SERVICES_CPU,
            actualCpuThreads = 4,
            compiledModel = model,
            onClosed = { closedCallbacks++ },
        )

        // Initial 1 pair: 3 shared (packed, env, vocal) + 2 cache handles = 5 live handles.
        assertEquals(1, session.activePairCount)
        assertEquals(5, model.openBufferCount)

        // Expand 1 -> 3 (5.1) -> 6 (7.1.4 Atmos) -> 14 (22.2) -> shrink to 2 -> shrink to 1.
        session.configurePairCount(3)
        assertEquals(3, session.activePairCount)
        assertEquals(3 + 3 * 2, model.openBufferCount)

        session.configurePairCount(6)
        assertEquals(6, session.activePairCount)
        assertEquals(3 + 6 * 2, model.openBufferCount)

        // Run 3 sequential blocks interleaved across all 6 slots with distinct slot increments.
        val packed = FloatArray(LiteRtCpuInferenceSession.PACKED_FLOAT_COUNT)
        val env = FloatArray(LiteRtCpuInferenceSession.ENV_FLOAT_COUNT)
        val vocal = FloatArray(LiteRtCpuInferenceSession.VOCAL_FLOAT_COUNT)
        val expected = FloatArray(6)

        for (step in 1..3) {
            for (p in 0 until 6) {
                val delta = (p + 1) * 10.0f
                packed[0] = delta
                env[0] = 0.0f
                session.runPair(p, packed, env, vocal)
                expected[p] += delta
                assertEquals("Cross-slot bleed on step=$step pair=$p", expected[p], vocal[0], 1e-5f)
            }
        }

        // Verify ping-pong actually alternated cache buffers for slot 0 across consecutive runs.
        val slot0Runs = model.events.filter { it.startsWith("run:") }.filterIndexed { idx, _ -> idx % 6 == 0 }
        assertEquals(3, slot0Runs.size)
        val (in0, out0) = slot0Runs[0].removePrefix("run:").split("->")
        val (in1, out1) = slot0Runs[1].removePrefix("run:").split("->")
        assertEquals("Block 1 cacheIn must be Block 0 cacheOut", out0, in1)
        assertEquals("Block 1 cacheOut must be Block 0 cacheIn", in0, out1)

        // resetPairCache(2) must clear ONLY slot 2; slots 0, 1, 3, 4, 5 retain state.
        session.resetPairCache(2)
        expected[2] = 0.0f
        for (p in 0 until 6) {
            val delta = (p + 1).toFloat()
            packed[0] = delta
            session.runPair(p, packed, env, vocal)
            expected[p] += delta
            assertEquals("resetPairCache(2) affected wrong slot $p", expected[p], vocal[0], 1e-5f)
        }

        // Same-count configurePairCount(6) is a no-op and preserves state.
        session.configurePairCount(6)
        packed[0] = 5.0f
        session.runPair(0, packed, env, vocal)
        expected[0] += 5.0f
        assertEquals(expected[0], vocal[0], 1e-5f)

        // Expand to 14 (22.2 layout) -> clears existing caches and keeps exact handle count.
        session.configurePairCount(14)
        assertEquals(14, session.activePairCount)
        assertEquals(3 + 14 * 2, model.openBufferCount)
        packed[0] = 7.0f
        session.runPair(0, packed, env, vocal)
        assertEquals("Expected cleared cache after pairCount change", 7.0f, vocal[0], 1e-5f)

        // Shrink 14 -> 2 -> 1 frees excess cache handles immediately.
        session.configurePairCount(2)
        assertEquals(2, session.activePairCount)
        assertEquals(3 + 2 * 2, model.openBufferCount)

        session.configurePairCount(1)
        assertEquals(1, session.activePairCount)
        assertEquals(5, model.openBufferCount)

        session.close()
        assertEquals(0, model.openBufferCount)
        assertTrue(model.modelClosed)
        assertEquals(1, closedCallbacks)
    }

    @Test
    fun `expansion failure rolls back partially allocated buffers with zero leaks and preserves existing slots`() {
        // Call 1 is initial create; calls 2, 3 succeed (slots 1, 2); call 4 fails on createOutputBuffers (slot 3).
        val model = FakeCompiledModelHandle(failOnCreateOutputCall = 4)
        val session = LiteRtCpuInferenceSession.createFromHandle(
            backendId = RuntimeBackendId.PLAY_SERVICES_CPU,
            actualCpuThreads = 4,
            compiledModel = model,
            onClosed = {},
        )

        val packed = FloatArray(LiteRtCpuInferenceSession.PACKED_FLOAT_COUNT)
        val env = FloatArray(LiteRtCpuInferenceSession.ENV_FLOAT_COUNT)
        val vocal = FloatArray(LiteRtCpuInferenceSession.VOCAL_FLOAT_COUNT)
        packed[0] = 42.0f
        session.runPair(0, packed, env, vocal)
        assertEquals(42.0f, vocal[0], 1e-5f)

        var threw = false
        try {
            session.configurePairCount(6)
        } catch (_: RuntimeException) {
            threw = true
        }
        assertTrue("Expected expansion failure", threw)

        // Slot count rolled back cleanly to 1, zero leaked buffers, slot 0 state still intact!
        assertEquals(1, session.activePairCount)
        assertEquals(5, model.openBufferCount)
        packed[0] = 8.0f
        session.runPair(0, packed, env, vocal)
        assertEquals(50.0f, vocal[0], 1e-5f)

        session.close()
        assertEquals(0, model.openBufferCount)
    }

    @Test
    fun `creation failure closes buffers and model without invoking onClosed`() {
        val model = FakeCompiledModelHandle(failOnCreateOutputCall = 1)
        var onClosedCalls = 0
        var caught: SessionCreationException? = null
        try {
            LiteRtCpuInferenceSession.createFromHandle(
                backendId = RuntimeBackendId.PLAY_SERVICES_CPU,
                actualCpuThreads = 2,
                compiledModel = model,
                onClosed = { onClosedCalls++ },
            )
        } catch (e: SessionCreationException) {
            caught = e
        }

        assertEquals(SessionCreationFailureReason.DELEGATE_INIT_FAILED, caught?.reason)
        assertEquals(0, model.openBufferCount)
        assertTrue(model.modelClosed)
        assertEquals("Resolver handles refcount on creation failure; onClosed must not fire", 0, onClosedCalls)
    }

    @Test
    fun `close enforces strict reverse teardown order survives buffer close throw and is idempotent`() {
        val model = FakeCompiledModelHandle(throwOnFirstBufferClose = true)
        val order = mutableListOf<String>()
        val session = LiteRtCpuInferenceSession.createFromHandle(
            backendId = RuntimeBackendId.DOWNLOADED_TRIMMED_CPU,
            actualCpuThreads = 4,
            compiledModel = model,
            onClosed = { order.add("onClosed") },
        )
        session.configurePairCount(3)
        model.events.clear()

        session.close()
        session.close() // idempotent second call

        val combined = model.events + order
        val lastBufClose = combined.indexOfLast { it.startsWith("close:buf:") }
        val sharedPackedClose = combined.indexOfFirst { it.contains("shared:packed") }
        val lastPairCacheClose = combined.indexOfLast { it.contains("cacheIn") || it.contains("cacheOut") }
        val modelClose = combined.indexOf("close:model")
        val onClosedIdx = combined.indexOf("onClosed")

        assertEquals(0, model.openBufferCount)
        assertTrue("Pair caches must close before shared buffers", lastPairCacheClose < sharedPackedClose)
        assertTrue("All buffers must close before model", lastBufClose < modelClose)
        assertTrue("Model must close before onClosed", modelClose < onClosedIdx)
        assertEquals("onClosed must fire exactly once", 1, order.size)

        // Post-close calls must fail fast with IllegalStateException.
        var threwAfterClose = false
        try {
            session.configurePairCount(1)
        } catch (_: IllegalStateException) {
            threwAfterClose = true
        }
        assertTrue(threwAfterClose)
    }

    @Test
    fun `invalid pairCount pairIndex and tensor sizes fail fast`() {
        val model = FakeCompiledModelHandle()
        val session = LiteRtCpuInferenceSession.createFromHandle(
            backendId = RuntimeBackendId.PLAY_SERVICES_CPU,
            actualCpuThreads = 4,
            compiledModel = model,
            onClosed = {},
        )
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
            val packed = FloatArray(LiteRtCpuInferenceSession.PACKED_FLOAT_COUNT)
            val env = FloatArray(LiteRtCpuInferenceSession.ENV_FLOAT_COUNT)
            val vocal = FloatArray(LiteRtCpuInferenceSession.VOCAL_FLOAT_COUNT)

            var threwIdx = false
            try {
                session.runPair(1, packed, env, vocal)
            } catch (_: IllegalArgumentException) {
                threwIdx = true
            }
            assertTrue("Expected out-of-range pairIndex to fail", threwIdx)

            var threwSize = false
            try {
                session.runPair(0, FloatArray(10), env, vocal)
            } catch (_: IllegalArgumentException) {
                threwSize = true
            }
            assertTrue("Expected bad packedInput size to fail", threwSize)
        } finally {
            session.close()
        }
    }
}