package com.mardous.booming.playback.separation

import android.content.SharedPreferences
import io.github.wluhwluh.separation.core.repository.SourceSeparationModelRepository
import io.github.wluhwluh.separation.core.runtime.SourceSeparationRuntimeProvider
import io.github.wluhwluh.separation.media3.Media3SourceSeparation
import io.github.wluhwluh.separation.media3.Media3SourceSeparationConfig
import io.github.wluhwluh.separation.media3.playback.PlaybackSeparationCoordinator
import io.github.wluhwluh.separation.media3.playback.SourceSeparationPlaybackHooks
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

/**
 * Koin dependency wiring for Booming Music's source separation stack (`media3-causal-separation`).
 */
val sourceSeparationModule = module {
    single {
        Media3SourceSeparation.create(
            context = androidContext(),
            config = Media3SourceSeparationConfig(
                pinnedModelSpec = BoomingModelSpec.OFFICIAL_MODEL_SPEC,
                preferencesStore = getOrNull(),
            ),
        )
    }

    single<SourceSeparationRuntimeProvider> { get<Media3SourceSeparation>().runtimeProvider }
    single<SourceSeparationModelRepository> { get<Media3SourceSeparation>().modelRepository }
    single<PlaybackSeparationCoordinator> { get<Media3SourceSeparation>().coordinator }
    single<SourceSeparationPlaybackHooks> { get<Media3SourceSeparation>().playbackHooks }

    single<SourceSeparationController> {
        BoomingSourceSeparationController(
            delegate = get<Media3SourceSeparation>().controller,
            sharedPreferences = get<SharedPreferences>(),
        )
    }
}
