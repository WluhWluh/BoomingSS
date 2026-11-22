package com.mardous.booming.playback.separation

import com.mardous.booming.data.repository.SourceSeparationModelRepository
import org.junit.Assert.assertNull
import org.junit.Test
import org.koin.dsl.koinApplication

class FdroidSeparationModuleTest {

    @Test
    fun `fdroid flavor module leaves runtime provider unregistered`() {
        val app = koinApplication {
            modules(sourceSeparationFlavorModule)
        }
        try {
            assertNull(app.koin.getOrNull<SourceSeparationRuntimeProvider>())
            assertNull(app.koin.getOrNull<SourceSeparationModelRepository>())
        } finally {
            app.close()
        }
    }
}