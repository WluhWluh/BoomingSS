package com.mardous.booming.playback.separation

import android.content.SharedPreferences
import android.net.Uri
import io.github.wluhwluh.separation.media3.model.SourceSeparationState
import io.github.wluhwluh.separation.media3.playback.SourceSeparationController as LibSourceSeparationController
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoomingSourceSeparationControllerTest {

    @Test
    fun `hydrates quickControlsVisible asynchronously, forwards actions, and force-disables when hidden`() = runBlocking {
        val delegate = RecordingLibController(
            initialState = SourceSeparationState(isHydrating = false),
        )
        val fakePrefs = FakeSharedPreferences(initialVisible = false)

        val controller = BoomingSourceSeparationController(
            delegate = delegate,
            sharedPreferences = fakePrefs.asSharedPreferences(),
            ioDispatcher = Dispatchers.Default,
        )

        waitForCondition { !controller.uiState.value.isHydrating }
        assertFalse(controller.uiState.value.quickControlsVisible)
        assertTrue(
            "Hydrating quickControlsVisible=false must force-disable separation",
            delegate.calls.contains("forceDisableNow"),
        )
        delegate.calls.clear()

        controller.onQuickControlsVisibilityChanged(true)
        waitForCondition { controller.uiState.value.quickControlsVisible }
        assertTrue(controller.uiState.value.quickControlsVisible)
        assertTrue(delegate.calls.isEmpty())

        controller.setEnabled(true)
        controller.previewBlend(0.25f)
        controller.commitBlend(0.8f)
        controller.resetBlend()
        controller.onQuickControlsVisibilityChanged(false)
        waitForCondition { !controller.uiState.value.quickControlsVisible }
        controller.refreshModelState()
        controller.downloadOfficialModel()
        controller.downloadModelFromUrl("https://example.com/model.tflite")
        controller.cancelModelTransfer()
        controller.deleteModel()

        delegate.mutableState.value = delegate.mutableState.value.copy(enabled = true, liveBlend = 0.8f)
        waitForCondition { controller.uiState.value.enabled && controller.uiState.value.liveBlend == 0.8f }
        assertEquals(
            listOf(
                "setEnabled(true)",
                "previewBlend(0.25)",
                "commitBlend(0.8)",
                "resetBlend",
                "forceDisableNow",
                "refreshModelState",
                "downloadOfficialModel",
                "downloadModelFromUrl(https://example.com/model.tflite)",
                "cancelModelTransfer",
                "deleteModel",
            ),
            delegate.calls,
        )

        controller.close()
        assertEquals("close() must unregister SharedPreferences listener", 0, fakePrefs.listeners.size)
    }

    @Test
    fun `observes out-of-band SharedPreferences updates including preference clear and force-disables on false`() = runBlocking {
        val delegate = RecordingLibController(
            initialState = SourceSeparationState(isHydrating = false),
        )
        val fakePrefs = FakeSharedPreferences(initialVisible = true)

        val controller = BoomingSourceSeparationController(
            delegate = delegate,
            sharedPreferences = fakePrefs.asSharedPreferences(),
            ioDispatcher = Dispatchers.Default,
        )

        waitForCondition { !controller.uiState.value.isHydrating && fakePrefs.listeners.isNotEmpty() }
        assertTrue(controller.uiState.value.quickControlsVisible)
        assertTrue(delegate.calls.isEmpty())

        // Out-of-band preference change (e.g., Settings Backup/Restore) hides quick controls.
        fakePrefs.setVisibleAndNotify(false, key = SourceSeparationController.PREF_QUICK_CONTROLS_VISIBLE)
        waitForCondition { !controller.uiState.value.quickControlsVisible }
        assertEquals(listOf("forceDisableNow"), delegate.calls)

        // Preference clear dispatches key == null -> restores default (true).
        fakePrefs.setVisibleAndNotify(true, key = null)
        waitForCondition { controller.uiState.value.quickControlsVisible }
        assertEquals(listOf("forceDisableNow"), delegate.calls)

        controller.close()
        assertEquals(0, fakePrefs.listeners.size)
    }

    @Test
    fun `explicit visibility update before async hydration finishes is not overwritten`() = runBlocking {
        val delegate = RecordingLibController(
            initialState = SourceSeparationState(isHydrating = false),
        )
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        var unregistered = false
        val slowSource = object : QuickControlsPreferenceSource {
            override fun readVisible(): Boolean {
                readStarted.countDown()
                assertTrue(releaseRead.await(2, TimeUnit.SECONDS))
                return true
            }

            override fun registerListener(onChanged: (Boolean) -> Unit): () -> Unit = {
                unregistered = true
            }
        }

        val controller = BoomingSourceSeparationController(
            delegate = delegate,
            quickControlsPreferenceSource = slowSource,
            ioDispatcher = Dispatchers.Default,
        )

        assertTrue(readStarted.await(2, TimeUnit.SECONDS))
        assertTrue("uiState.isHydrating should remain true until quick-controls preference loads", controller.uiState.value.isHydrating)

        // User hides quick controls while initial SharedPreferences disk read is still in flight.
        controller.onQuickControlsVisibilityChanged(false)
        releaseRead.countDown()

        waitForCondition { !controller.uiState.value.isHydrating }
        assertFalse(
            "Explicit quickControlsVisible=false must not be clobbered by stale initial read=true",
            controller.uiState.value.quickControlsVisible,
        )
        assertEquals(listOf("forceDisableNow"), delegate.calls)

        controller.close()
        assertTrue(unregistered)
    }

    private suspend fun waitForCondition(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            if (System.currentTimeMillis() > deadline) {
                error("Timed out waiting for condition")
            }
            delay(10)
        }
    }

    private class FakeSharedPreferences(initialVisible: Boolean) {
        @Volatile
        var visible: Boolean = initialVisible
        val listeners = CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()

        private val proxy: SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getBoolean" -> {
                    val key = args?.getOrNull(0) as? String
                    val defaultValue = args?.getOrNull(1) as? Boolean ?: true
                    if (key == SourceSeparationController.PREF_QUICK_CONTROLS_VISIBLE) visible else defaultValue
                }
                "registerOnSharedPreferenceChangeListener" -> {
                    val listener = args?.getOrNull(0) as? SharedPreferences.OnSharedPreferenceChangeListener
                    if (listener != null && !listeners.contains(listener)) {
                        listeners.add(listener)
                    }
                    null
                }
                "unregisterOnSharedPreferenceChangeListener" -> {
                    val listener = args?.getOrNull(0) as? SharedPreferences.OnSharedPreferenceChangeListener
                    if (listener != null) {
                        listeners.remove(listener)
                    }
                    null
                }
                else -> null
            }
        } as SharedPreferences

        fun asSharedPreferences(): SharedPreferences = proxy

        fun setVisibleAndNotify(newVisible: Boolean, key: String?) {
            visible = newVisible
            listeners.forEach { it.onSharedPreferenceChanged(proxy, key) }
        }
    }

    private class RecordingLibController(
        initialState: SourceSeparationState = SourceSeparationState(),
    ) : LibSourceSeparationController {
        val mutableState = MutableStateFlow(initialState)
        override val state: StateFlow<SourceSeparationState> = mutableState
        val calls = CopyOnWriteArrayList<String>()

        override fun setEnabled(enabled: Boolean) { calls += "setEnabled($enabled)" }
        override fun previewBlend(blend: Float) { calls += "previewBlend($blend)" }
        override fun commitBlend(blend: Float) { calls += "commitBlend($blend)" }
        override fun resetBlend() { calls += "resetBlend" }
        override fun forceDisableNow() { calls += "forceDisableNow" }
        override fun refreshModelState() { calls += "refreshModelState" }
        override fun downloadOfficialModel() { calls += "downloadOfficialModel" }
        override fun downloadModelFromUrl(url: String) { calls += "downloadModelFromUrl($url)" }
        override fun importLocalModel(uri: Uri) { calls += "importLocalModel($uri)" }
        override fun cancelModelTransfer() { calls += "cancelModelTransfer" }
        override fun deleteModel() { calls += "deleteModel" }
    }
}
