package com.mardous.booming.playback.separation

import com.mardous.booming.data.preferences.DataStoreSourceSeparationPreferencesStore
import com.mardous.booming.data.preferences.SourceSeparationPreferencesStore
import com.mardous.booming.data.remote.ModelDownloadService
import com.mardous.booming.data.repository.RealSourceSeparationModelRepository
import com.mardous.booming.data.repository.SourceSeparationModelRepository
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module

val sourceSeparationModule = module {
    single { ModelDownloadService() }

    single {
        RealSourceSeparationModelRepository(
            context = androidContext(),
            downloadService = get(),
        )
    } bind SourceSeparationModelRepository::class

    single<SourceSeparationRuntimeProvider> {
        BundledCpuRuntimeProvider()
    }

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
            preferencesStore = get(),
            sharedPreferences = get(),
        )
    } bind SourceSeparationController::class
}