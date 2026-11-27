package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.data.preferences.DataStoreSourceSeparationPreferencesStore
import com.mardous.booming.data.preferences.SourceSeparationPreferencesStore
import com.mardous.booming.data.remote.ModelDownloadService
import com.mardous.booming.data.repository.RealSourceSeparationModelRepository
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import com.mardous.booming.ui.screen.separation.LiteRtSourceSeparationUiBridge
import com.mardous.booming.ui.screen.separation.SourceSeparationUiBridge
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module

val sourceSeparationFlavorModule = module {
    single { ModelDownloadService() }

    single {
        RealSourceSeparationModelRepository(
            context = androidContext(),
            downloadService = get(),
        )
    } bind SourceSeparationModelRepository::class

    single {
        LiteRtRuntimeResolver(
            context = androidContext(),
            // Future extension: append DownloadedTrimmedLiteRtBackend as fallback/offline runtime
            backends = listOf(PlayServicesLiteRtBackend()),
            capability = SourceSeparationCapability(
                isVariantSupported = true,
                supportsDownloadableRuntime = true,
            ),
        )
    } bind SourceSeparationRuntimeProvider::class

    single {
        PlaybackSeparationCoordinator(
            runtimeProvider = get(),
            modelRepository = get(),
        )
    } bind SourceSeparationPlaybackHooks::class

    single<SourceSeparationPreferencesStore> {
        DataStoreSourceSeparationPreferencesStore(
            context = androidContext(),
        )
    }

    single {
        RealSourceSeparationController(
            coordinator = get(),
            modelRepository = get(),
            runtimeProvider = get(),
            preferencesStore = get(),
            sharedPreferences = get(),
        )
    } bind SourceSeparationController::class

    single {
        LiteRtSourceSeparationUiBridge(
            controller = get(),
        )
    } bind SourceSeparationUiBridge::class
}