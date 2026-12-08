package com.mardous.booming.playback.separation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import io.github.wluhwluh.separation.core.model.SourceSeparationMixCurve
import io.github.wluhwluh.separation.core.repository.SourceSeparationModelRepository
import io.github.wluhwluh.separation.core.runtime.NativeCpuRuntimeProvider
import io.github.wluhwluh.separation.core.runtime.SourceSeparationRuntimeProvider
import io.github.wluhwluh.separation.media3.Media3SourceSeparation
import io.github.wluhwluh.separation.media3.playback.PlaybackSeparationCoordinator
import io.github.wluhwluh.separation.media3.playback.SourceSeparationPlaybackHooks
import io.github.wluhwluh.separation.media3.preferences.SourceSeparationPreferencesStore
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class SourceSeparationModuleTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakePreferencesStore : SourceSeparationPreferencesStore {
        override suspend fun readSavedBlend(): Float = SourceSeparationMixCurve.DEFAULT_BLEND
        override suspend fun writeSavedBlend(blend: Float) = Unit
    }

    @Test
    fun `sourceSeparationModule wires separation facade hooks and controller`() {
        val testContext: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = tempFolder.root
            override fun getNoBackupFilesDir(): File = tempFolder.root
            override fun getCacheDir(): File = tempFolder.root
            override fun getSystemService(name: String): Any? = null
            override fun getPackageName(): String = "com.mardous.booming.test"
        }

        val proxyPrefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBoolean" -> (args?.getOrNull(1) as? Boolean) ?: true
                else -> null
            }
        } as SharedPreferences

        val app = koinApplication {
            androidContext(testContext)
            modules(
                sourceSeparationModule,
                module {
                    single<SourceSeparationPreferencesStore> { FakePreferencesStore() }
                    single { proxyPrefs }
                },
            )
        }
        try {
            val facade = app.koin.get<Media3SourceSeparation>()
            val runtimeProvider = app.koin.get<SourceSeparationRuntimeProvider>()
            val repository = app.koin.get<SourceSeparationModelRepository>()
            val hooks = app.koin.get<SourceSeparationPlaybackHooks>()
            val coordinator = app.koin.get<PlaybackSeparationCoordinator>()
            val resolvedController = app.koin.get<SourceSeparationController>()

            assertTrue(runtimeProvider is NativeCpuRuntimeProvider)
            assertEquals(BoomingModelSpec.OFFICIAL_MODEL_SPEC, repository.pinnedSpec)
            assertSame(coordinator, hooks)
            assertSame(facade.playbackHooks, hooks)
            assertTrue(resolvedController is BoomingSourceSeparationController)
            (resolvedController as BoomingSourceSeparationController).close()
            facade.close()
        } finally {
            app.close()
        }
    }
}
