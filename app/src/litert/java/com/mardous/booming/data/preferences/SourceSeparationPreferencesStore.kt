package com.mardous.booming.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mardous.booming.core.model.separation.SourceSeparationMixCurve
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import java.io.IOException

private val Context.sourceSeparationDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "source_separation",
)

/**
 * Persistence abstraction for source-separation mix preferences.
 */
interface SourceSeparationPreferencesStore {
    /** Reads the last persisted blend ratio, falling back to unity (`0.5f`) when absent or corrupt. */
    suspend fun readSavedBlend(): Float

    /** Persists a sanitized blend ratio in `[0.0f, 1.0f]`. */
    suspend fun writeSavedBlend(blend: Float)
}

/**
 * [SourceSeparationPreferencesStore] backed by Jetpack Preferences DataStore (`source_separation`).
 */
class DataStoreSourceSeparationPreferencesStore(
    context: Context,
) : SourceSeparationPreferencesStore {

    private val appContext = context.applicationContext

    override suspend fun readSavedBlend(): Float {
        val preferences = appContext.sourceSeparationDataStore.data
            .catch { error ->
                if (error is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw error
                }
            }
            .first()
        val stored = preferences[SAVED_BLEND_KEY] ?: SourceSeparationMixCurve.DEFAULT_BLEND
        return SourceSeparationMixCurve.sanitizeBlend(stored)
    }

    override suspend fun writeSavedBlend(blend: Float) {
        val sanitized = SourceSeparationMixCurve.sanitizeBlend(blend)
        appContext.sourceSeparationDataStore.edit { preferences ->
            preferences[SAVED_BLEND_KEY] = sanitized
        }
    }

    private companion object {
        val SAVED_BLEND_KEY = floatPreferencesKey("saved_blend")
    }
}