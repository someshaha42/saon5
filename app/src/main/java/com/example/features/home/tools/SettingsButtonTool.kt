package com.example.features.home.tools

import androidx.compose.runtime.Composable
import com.example.ui.icons.AppIcons
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.components.NeumorphicIconCircleButton

/**
 * Glassmorphic neumorphic Settings button for the Home Screen header.
 */
@Composable
fun HomeSettingsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    NeumorphicIconCircleButton(
        icon = AppIcons.Home.settings,
        contentDescription = stringResource(R.string.cd_settings),
        onClick = onClick,
        visualSize = 38.dp,
        iconSize = 20.dp,
        modifier = modifier.testTag("home_settings_button")
    )
}
