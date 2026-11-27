package com.mardous.booming.playback.separation

import com.mardous.booming.data.repository.SourceSeparationModelRepository
import com.mardous.booming.ui.screen.separation.SourceSeparationUiBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.dsl.koinApplication

class FdroidSeparationModuleTest {

    @Test
    fun `fdroid flavor module leaves separation runtime hooks controller and ui bridge unregistered`() {
        val app = koinApplication {
            modules(sourceSeparationFlavorModule)
        }
        try {
            assertNull(app.koin.getOrNull<SourceSeparationRuntimeProvider>())
            assertNull(app.koin.getOrNull<SourceSeparationModelRepository>())
            assertNull(app.koin.getOrNull<SourceSeparationPlaybackHooks>())
            assertNull(app.koin.getOrNull<SourceSeparationController>())
            assertNull(app.koin.getOrNull<SourceSeparationUiBridge>())
        } finally {
            app.close()
        }
    }

    @Test
    fun `effectiveAudioOffloadFlow passes through and deduplicates when hooks are null`() = runBlocking {
        withTimeout(3_000L) {
            val userOffload = MutableStateFlow(true)
            val received = Channel<Boolean>(Channel.UNLIMITED)
            val job = launch(Dispatchers.Default) {
                effectiveAudioOffloadFlow(userOffload, separationOffloadBlocked = null)
                    .collect { received.send(it) }
            }
            try {
                assertEquals(true, received.receive())
                // Repeated identical emissions must be deduplicated cleanly.
                userOffload.value = true
                userOffload.value = false
                assertEquals(false, received.receive())
                userOffload.value = false
                userOffload.value = true
                assertEquals(true, received.receive())
                delay(50)
                assertTrue(received.tryReceive().isFailure)
            } finally {
                job.cancel()
            }
        }
    }
}