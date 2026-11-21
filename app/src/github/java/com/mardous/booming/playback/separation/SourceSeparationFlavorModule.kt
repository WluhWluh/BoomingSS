package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.SourceSeparationCapability
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module

val sourceSeparationFlavorModule = module {
    single {
        LiteRtRuntimeResolver(
            context = androidContext(),
            // Phase 2 appends DownloadedTrimmedLiteRtBackend as fallback/offline runtime
            backends = listOf(PlayServicesLiteRtBackend()),
            capability = SourceSeparationCapability(
                isVariantSupported = true,
                supportsDownloadableRuntime = true,
            ),
        )
    } bind SourceSeparationRuntimeProvider::class
}