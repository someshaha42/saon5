package com.example.features.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.example.core.service.WorkspaceFocusLayout
import com.example.core.service.WorkspaceFocusService
import com.example.ui.theme.LocalS5Palette

/**
 * Clean flat open container for EVERY option panel (solid bright surface, subtle single top hairline).
 */
@Composable
fun WorkspacePanelFrame(
    @Suppress("UNUSED_PARAMETER") focusService: WorkspaceFocusService,
    @Suppress("UNUSED_PARAMETER") layout: WorkspaceFocusLayout,
    @Suppress("UNUSED_PARAMETER") onCollapseClose: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val palette = LocalS5Palette.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.cardSurface)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            content()
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(1.dp)
                .zIndex(14f)
                .background(palette.divider)
        )
    }
}
