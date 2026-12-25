package com.example.core.service

import androidx.compose.runtime.Stable
import com.example.core.model.EditorMode
import com.example.core.model.OptionPanelType

/**
 * Immutable physical layout metrics produced by [WorkspaceFocusService].
 */
data class WorkspaceFocusLayout(
    val isFocusActive: Boolean,
    val focusedLayerId: String?,
    val canvasHeightDp: Float,
    val controlBarHeightDp: Float,
    val focusedStripHeightDp: Float,
    val panelHeightDp: Float
)

/**
 * Centralized workspace layout service governing ALL option panels uniformly:
 * 1. Canvas height stays 100% FIXED across Normal Edit mode and Option Panel mode (zero jump/resize).
 * 2. Normal Edit mode always shows 5 full layer rows cleanly above the compact bottom toolbar.
 * 3. Option Panel mode shows a clean `48.dp` focused single-layer row (no ruler bar) with
 *    floating [ ✕  ✓ ] on the left and floating [ ◇+  ∠ ] on the right.
 */
@Stable
class WorkspaceFocusService {

    companion object {
        const val CONTROL_BAR_HEIGHT_DP = 48f
        // Clean single focused layer row without ruler bar: 6dp top + 36dp track + 6dp bottom
        const val FOCUSED_STRIP_HEIGHT_DP = 48f
        const val NORMAL_BOTTOM_TOOLBAR_HEIGHT_DP = 61f
        // 28dp ruler + 8dp gap + (5 * 36dp tracks) + (4 * 12dp gaps) + 8dp breathing room = 272dp
        const val NORMAL_FIVE_LAYER_VISIBLE_TIMELINE_DP = 272f
        const val NORMAL_LOWER_SECTION_HEIGHT_DP =
            CONTROL_BAR_HEIGHT_DP + NORMAL_FIVE_LAYER_VISIBLE_TIMELINE_DP + NORMAL_BOTTOM_TOOLBAR_HEIGHT_DP
        const val MIN_OPEN_PANEL_HEIGHT_DP = 120f
    }

    fun computeLayout(
        workspaceHeightDp: Float,
        editorMode: EditorMode,
        activeOptionPanel: OptionPanelType?,
        selectedLayerId: String?,
        @Suppress("UNUSED_PARAMETER") normalCanvasFraction: Float
    ): WorkspaceFocusLayout {
        val safeWorkspace = workspaceHeightDp.coerceAtLeast(320f)
        // Identical fixed canvas height in BOTH Normal Edit mode and Option Panel mode.
        val fixedCanvasDp = (safeWorkspace - NORMAL_LOWER_SECTION_HEIGHT_DP)
            .coerceIn(safeWorkspace * 0.34f, safeWorkspace * 0.72f)
        val isFocusActive = editorMode == EditorMode.OPTION_PANEL && activeOptionPanel != null

        if (!isFocusActive) {
            return WorkspaceFocusLayout(
                isFocusActive = false,
                focusedLayerId = null,
                canvasHeightDp = fixedCanvasDp,
                controlBarHeightDp = CONTROL_BAR_HEIGHT_DP,
                focusedStripHeightDp = 0f,
                panelHeightDp = 0f
            )
        }

        val panelDp = (safeWorkspace - fixedCanvasDp - CONTROL_BAR_HEIGHT_DP - FOCUSED_STRIP_HEIGHT_DP)
            .coerceAtLeast(MIN_OPEN_PANEL_HEIGHT_DP)

        return WorkspaceFocusLayout(
            isFocusActive = true,
            focusedLayerId = selectedLayerId,
            canvasHeightDp = fixedCanvasDp,
            controlBarHeightDp = CONTROL_BAR_HEIGHT_DP,
            focusedStripHeightDp = FOCUSED_STRIP_HEIGHT_DP,
            panelHeightDp = panelDp
        )
    }
}
