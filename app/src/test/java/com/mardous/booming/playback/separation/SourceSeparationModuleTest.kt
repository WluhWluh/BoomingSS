package com.mardous.booming.playback.separation

import android.content.SharedPreferences
import android.net.Uri
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import com.mardous.booming.data.preferences.SourceSeparationPreferencesStore
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.lang.reflect.Proxy

class SourceSeparationModuleTest {

    private class StubModelRepository : SourceSeparationModelRepository {
        override val pinnedSpec: PinnedReleaseModelSpec = CausalBand5ModelContract.OFFICIAL_MODEL_SPEC
        override val transferState: StateFlow<ModelTransferState> = MutableStateFlow(ModelTransferState.Idle)
        override suspend fun inspectLocalModel(): LocalModelState = LocalModelState.Missing
        override suspend fun downloadOfficialModel() = Result.failure<LocalModelState.Present>(UnsupportedOperationException())
        override suspend fun downloadModelFromUrl(url: String) = Result.failure<LocalModelState.Present>(UnsupportedOperationException())
        override suspend fun importLocalModel(uri: Uri) = Result.failure<LocalModelState.Present>(UnsupportedOperationException())
        override fun cancelTransfer() = Unit
        override suspend fun deleteLocalModel() = Unit
    }

    private class StubPreferencesStore : SourceSeparationPreferencesStore {
        override suspend fun readSavedBlend(): Float = SourceSeparationMixCurve.DEFAULT_BLEND
        override suspend fun writeSavedBlend(blend: Float) = Unit
    }

    @Test
    fun `sourceSeparationModule wires bundled runtime coordinator hooks and controller`() {
        val fakePrefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBoolean" -> args?.getOrNull(1) ?: true
                else -> null
            }
        } as SharedPreferences

        val testOverrides = module {
            single<SourceSeparationModelRepository> { StubModelRepository() }
            single<SourceSeparationPreferencesStore> { StubPreferencesStore() }
            single<SharedPreferences> { fakePrefs }
        }

        val app = koinApplication {
            allowOverride(true)
            modules(sourceSeparationModule, testOverrides)
        }
        var controller: RealSourceSeparationController? = null
        try {
            val runtimeProvider = app.koin.get<SourceSeparationRuntimeProvider>()
            val hooks = app.koin.get<SourceSeparationPlaybackHooks>()
            val coordinator = app.koin.get<PlaybackSeparationCoordinator>()
            val resolvedController = app.koin.get<SourceSeparationController>()
            controller = resolvedController as? RealSourceSeparationController

            assertTrue(runtimeProvider is BundledCpuRuntimeProvider)
            assertSame(coordinator, hooks)
            assertTrue(resolvedController is RealSourceSeparationController)
            hooks.release()
        } finally {
            controller?.close()
            app.close()
        }
    }
}