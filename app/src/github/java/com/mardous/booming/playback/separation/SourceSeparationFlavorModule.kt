package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.SourceSeparationCapability
import com.mardous.booming.data.remote.ModelDownloadService
import com.mardous.booming.data.repository.RealSourceSeparationModelRepository
import com.mardous.booming.data.repository.SourceSeparationModelRepository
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
}