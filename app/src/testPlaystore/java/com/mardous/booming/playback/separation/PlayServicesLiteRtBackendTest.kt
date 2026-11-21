package com.mardous.booming.playback.separation

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayServicesLiteRtBackendTest {

    private val backend = PlayServicesLiteRtBackend()

    @Test
    fun `armeabi-v7a locks to 1 thread regardless of core count`() {
        for (cores in listOf(1, 2, 4, 8)) {
            assertEquals(1, backend.recommendedCpuThreads("armeabi-v7a", cores))
        }
    }

    @Test
    fun `64-bit ABIs reserve one core and clamp within 1 to 4 threads`() {
        assertEquals(1, backend.recommendedCpuThreads("arm64-v8a", 1))
        assertEquals(1, backend.recommendedCpuThreads("arm64-v8a", 2))
        assertEquals(3, backend.recommendedCpuThreads("arm64-v8a", 4))
        assertEquals(4, backend.recommendedCpuThreads("arm64-v8a", 8))
        assertEquals(4, backend.recommendedCpuThreads("x86_64", 8))
    }
}