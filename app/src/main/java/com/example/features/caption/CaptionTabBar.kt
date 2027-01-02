package com.example.features.caption

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.icons.AppIcons
import com.example.ui.theme.InterFont
import com.example.ui.theme.LocalS5Palette

enum class PrimaryTab { HOME, CAPTION, REMOVER, ERASER, AUDIO, UPSCALE, TTS }

/**
 * Clean 7-tab bottom navigation bar shared by Home, Caption, Remover, Eraser, Audio, Upscale, and TTS screens.
 * Matches S5 Editor's crisp flat bar aesthetic and guarantees 48.dp+ touch targets.
 */
@Composable
fun PrimaryBottomTabBar(
    activeTab: PrimaryTab,
    onSelectHome: () -> Unit,
    onSelectCaption: () -> Unit,
    onSelectRemover: () -> Unit = {},
    onSelectEraser: () -> Unit = {},
    onSelectAudio: () -> Unit = {},
    onSelectUpscale: () -> Unit = {},
    onSelectTts: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.toolbarSurface)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(palette.divider)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp)
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            PrimaryTabItem(
                icon = AppIcons.Home.home,
                label = stringResource(R.string.nav_home),
                selected = activeTab == PrimaryTab.HOME,
                testTag = "nav_tab_home",
                onClick = onSelectHome,
                modifier = Modifier.weight(1f)
            )
            PrimaryTabItem(
                icon = AppIcons.Caption.closedCaption,
                label = stringResource(R.string.nav_caption),
                selected = activeTab == PrimaryTab.CAPTION,
                testTag = "nav_tab_caption",
                onClick = onSelectCaption,
                modifier = Modifier.weight(1f)
            )
            PrimaryTabItem(
                icon = AppIcons.Remover.cutout,
                label = stringResource(R.string.nav_remover),
                selected = activeTab == PrimaryTab.REMOVER,
                testTag = "nav_tab_remover",
                onClick = onSelectRemover,
                modifier = Modifier.weight(1f)
            )
            PrimaryTabItem(
                icon = AppIcons.Eraser.brush,
                label = stringResource(R.string.nav_eraser),
                selected = activeTab == PrimaryTab.ERASER,
                testTag = "nav_tab_eraser",
                onClick = onSelectEraser,
                modifier = Modifier.weight(1f)
            )
            PrimaryTabItem(
                icon = AppIcons.AudioTool.tab,
                label = stringResource(R.string.nav_audio),
                selected = activeTab == PrimaryTab.AUDIO,
                testTag = "nav_tab_audio",
                onClick = onSelectAudio,
                modifier = Modifier.weight(1f)
            )
            PrimaryTabItem(
                icon = AppIcons.Upscale.tab,
                label = stringResource(R.string.nav_upscale),
                selected = activeTab == PrimaryTab.UPSCALE,
                testTag = "nav_tab_upscale",
                onClick = onSelectUpscale,
                modifier = Modifier.weight(1f)
            )
            PrimaryTabItem(
                icon = AppIcons.Tts.tab,
                label = stringResource(R.string.nav_tts),
                selected = activeTab == PrimaryTab.TTS,
                testTag = "nav_tab_tts",
                onClick = onSelectTts,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun PrimaryTabItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val interactionSource = remember { MutableInteractionSource() }
    val fg = if (selected) palette.accentBlue else palette.textMuted
    val pillBg = if (selected) palette.accentBlueSurface else Color.Transparent

    Box(
        modifier = modifier
            .height(54.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = true),
                onClick = onClick
            )
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(pillBg)
                .padding(horizontal = 4.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = fg,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = label,
                color = fg,
                fontFamily = InterFont,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                fontSize = 8.5.sp,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}
