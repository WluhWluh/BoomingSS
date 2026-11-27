package com.mardous.booming.ui.screen.separation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mardous.booming.playback.separation.SourceSeparationController

/**
 * [SourceSeparationUiBridge] implementation for LiteRT-enabled build flavors.
 */
internal class LiteRtSourceSeparationUiBridge(
    private val controller: SourceSeparationController,
) : SourceSeparationUiBridge {

    @Composable
    override fun CoverLyricsQuickControl(
        modifier: Modifier,
        availableHeight: Dp,
        onAvoidanceChanged: (endClearance: Dp, extraBottomPadding: Dp) -> Unit,
        onOpenSheet: (expandSetupIfNotReady: Boolean) -> Unit,
    ) {
        val uiState by controller.uiState.collectAsStateWithLifecycle()
        CoverLyricsQuickBlendControl(
            uiState = uiState,
            availableHeight = availableHeight,
            onAvoidanceChanged = onAvoidanceChanged,
            onEnable = { controller.setEnabled(true) },
            onDisable = { controller.setEnabled(false) },
            onBlendPreview = controller::previewBlend,
            onBlendCommit = controller::commitBlend,
            onOpenSheet = onOpenSheet,
            modifier = modifier,
        )
    }

    override fun openControlSheet(
        fragmentManager: FragmentManager,
        expandSetupIfNotReady: Boolean,
    ) {
        if (fragmentManager.isStateSaved) return
        if (fragmentManager.findFragmentByTag(SourceSeparationSheetFragment.TAG) != null) return
        SourceSeparationSheetFragment
            .newInstance(expandSetupIfNotReady = expandSetupIfNotReady)
            .show(fragmentManager, SourceSeparationSheetFragment.TAG)
    }
}