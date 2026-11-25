package com.mardous.booming.playback.separation

import android.net.Uri
import com.mardous.booming.core.model.separation.CausalBand5ModelContract
import com.mardous.booming.core.model.separation.LocalModelState
import com.mardous.booming.core.model.separation.ModelTransferState
import com.mardous.booming.core.model.separation.PinnedReleaseModelSpec
import com.mardous.booming.core.model.separation.RuntimeBackendId
import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.core.model.separation.SourceSeparationRuntimeState
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File

class GithubSeparationModuleTest {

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

    private class StubRuntimeProvider : SourceSeparationRuntimeProvider {
        override val capability = SourceSeparationCapability(
            isVariantSupported = true,
            supportsDownloadableRuntime = true,
        )
        override val state: StateFlow<SourceSeparationRuntimeState> =
            MutableStateFlow(SourceSeparationRuntimeState.Ready(RuntimeBackendId.PLAY_SERVICES_CPU))

        override suspend fun probe() = state.value
        override suspend fun ensureReady(allowDownload: Boolean) = Result.success(RuntimeBackendId.PLAY_SERVICES_CPU)
        override suspend fun createSession(modelFile: File, numThreads: Int?) =
            Result.failure<SourceSeparationInferenceSession>(UnsupportedOperationException())

        override fun release() = Unit
    }

    @Test
    fun `github flavor module binds coordinator and playback hooks to same singleton`() {
        val testOverrides = module {
            single<SourceSeparationModelRepository> { StubModelRepository() }
            single<SourceSeparationRuntimeProvider> { StubRuntimeProvider() }
        }
        val app = koinApplication {
            allowOverride(true)
            modules(sourceSeparationFlavorModule, testOverrides)
        }
        try {
            val hooks = app.koin.getOrNull<SourceSeparationPlaybackHooks>()
            val coordinator = app.koin.getOrNull<PlaybackSeparationCoordinator>()
            assertNotNull(hooks)
            assertNotNull(coordinator)
            assertSame(coordinator, hooks)
            hooks?.release()
        } finally {
            app.close()
        }
    }
}