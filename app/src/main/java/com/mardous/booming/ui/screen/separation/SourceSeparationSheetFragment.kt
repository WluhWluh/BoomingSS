package com.mardous.booming.ui.screen.separation

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.FragmentManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.mardous.booming.playback.separation.SourceSeparationController
import com.mardous.booming.ui.theme.BoomingMusicTheme
import org.koin.android.ext.android.inject

/**
 * Bottom-sheet host for the single-page real-time source separation control panel.
 */
class SourceSeparationSheetFragment : BottomSheetDialogFragment() {

    private val controller: SourceSeparationController by inject()

    private val importModelLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                controller.importLocalModel(uri)
            }
        }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
        return dialog
    }

    override fun onStart() {
        super.onStart()
        controller.refreshModelState()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val expandSetupIfNotReady =
            arguments?.getBoolean(ARG_EXPAND_SETUP_IF_NOT_READY, false) ?: false
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed,
            )
            setContent {
                BoomingMusicTheme {
                    SourceSeparationSheetScreen(
                        controller = controller,
                        expandSetupIfNotReady = expandSetupIfNotReady,
                        onLaunchLocalImport = {
                            importModelLauncher.launch(arrayOf("*/*"))
                        },
                    )
                }
            }
        }
    }

    companion object {
        const val TAG: String = "SourceSeparationSheet"
        private const val ARG_EXPAND_SETUP_IF_NOT_READY: String = "expand_setup_if_not_ready"

        fun newInstance(expandSetupIfNotReady: Boolean): SourceSeparationSheetFragment =
            SourceSeparationSheetFragment().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_EXPAND_SETUP_IF_NOT_READY, expandSetupIfNotReady)
                }
            }

        fun showIfNeeded(
            fragmentManager: FragmentManager,
            expandSetupIfNotReady: Boolean = false,
        ) {
            if (fragmentManager.isStateSaved) return
            if (fragmentManager.findFragmentByTag(TAG) != null) return
            newInstance(expandSetupIfNotReady = expandSetupIfNotReady)
                .show(fragmentManager, TAG)
        }
    }
}