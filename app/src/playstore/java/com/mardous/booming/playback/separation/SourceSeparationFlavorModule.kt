package com.mardous.booming.playback.separation

import com.mardous.booming.core.model.separation.SourceSeparationCapability
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module

val sourceSeparationFlavorModule = module {
    single {
        LiteRtRuntimeResolver(
            context = androidContext(),
            backends = listOf(PlayServicesLiteRtBackend()),
            capability = SourceSeparationCapability(
                isVariantSupported = true,
                supportsDownloadableRuntime = false,
            ),
        )
    } bind SourceSeparationRuntimeProvider::class
}