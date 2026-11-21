package com.mardous.booming.playback.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSeparationAbiGateTest {

    @Test
    fun `supported ABIs are allowed`() {
        for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64")) {
            val result = SourceSeparationAbiGate.evaluate(abi)
            assertTrue("Expected $abi to be allowed", result.allowed)
            assertEquals(abi, result.processAbi)
            assertNull(result.reason)
        }
    }

    @Test
    fun `32-bit x86 is rejected before LiteRT init`() {
        val result = SourceSeparationAbiGate.evaluate("x86")
        assertFalse(result.allowed)
        assertEquals("x86", result.processAbi)
        assertTrue(result.reason!!.contains("Unsupported"))
    }

    @Test
    fun `null process ABI is rejected`() {
        val result = SourceSeparationAbiGate.evaluate(null)
        assertFalse(result.allowed)
        assertNull(result.processAbi)
        assertTrue(result.reason!!.contains("Cannot determine"))
    }
}