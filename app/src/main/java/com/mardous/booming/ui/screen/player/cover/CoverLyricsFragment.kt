package com.mardous.booming.ui.screen.player.cover

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.Fragment
import com.mardous.booming.MainActivity
import com.mardous.booming.R
import com.mardous.booming.extensions.currentFragment
import com.mardous.booming.ui.component.base.goToDestination
import com.mardous.booming.ui.screen.lyrics.CoverLyricsScreen
import com.mardous.booming.ui.screen.lyrics.LyricsFragment
import com.mardous.booming.ui.screen.lyrics.LyricsViewModel
import com.mardous.booming.ui.screen.player.PlayerViewModel
import com.mardous.booming.ui.screen.separation.SourceSeparationUiBridge
import com.mardous.booming.ui.theme.BoomingMusicTheme
import org.koin.android.ext.android.getKoin
import org.koin.androidx.viewmodel.ext.android.activityViewModel

class CoverLyricsFragment : Fragment() {

    private val lyricsViewModel: LyricsViewModel by activityViewModel()
    private val playerViewModel: PlayerViewModel by activityViewModel()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val separationUiBridge = getKoin().getOrNull<SourceSeparationUiBridge>()
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
            )
            setContent {
                BoomingMusicTheme {
                    CoverLyricsScreen(
                        lyricsViewModel = lyricsViewModel,
                        playerViewModel = playerViewModel,
                        onExpandClick = {
                            if (currentFragment(R.id.fragment_container) is LyricsFragment) {
                                (activity as? MainActivity)?.collapsePanel()
                            } else {
                                goToDestination(requireActivity(), R.id.nav_lyrics)
                            }
                        },
                        trailingOverlayControl = separationUiBridge?.let { bridge ->
                            { availableHeight, onAvoidanceChanged ->
                                bridge.CoverLyricsQuickControl(
                                    modifier = Modifier,
                                    availableHeight = availableHeight,
                                    onAvoidanceChanged = onAvoidanceChanged,
                                    onOpenSheet = { expandSetupIfNotReady ->
                                        activity?.supportFragmentManager?.let { fragmentManager ->
                                            bridge.openControlSheet(
                                                fragmentManager = fragmentManager,
                                                expandSetupIfNotReady = expandSetupIfNotReady,
                                            )
                                        }
                                    },
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}