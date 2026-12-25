package com.example.features.home.tools

import androidx.compose.foundation.Image
import com.example.ui.icons.AppIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.core.model.EditorProject
import com.example.core.model.formatShortTimeUs
import com.example.ui.components.neumorphicPressScale
import com.example.ui.components.neumorphicRecessed
import com.example.ui.components.neumorphicSurface
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modern Dark Neumorphic + Glassmorphic Project Card for the Home Screen.
 */
@Composable
fun ProjectCardItem(
    project: EditorProject,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    var showMenu by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val dateFormat = remember { SimpleDateFormat("yyyy.MM.dd  a hh:mm", Locale.getDefault()) }
    val firstVisual = remember(project.layers) {
        project.layers.firstOrNull { it.mediaUri != null || it.useDemoArt }
    }
    val cardShape = RoundedCornerShape(20.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .neumorphicPressScale(interactionSource, pressedScale = 0.98f)
            .neumorphicSurface(shape = cardShape, elevation = 6.dp, selected = isSelected)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(12.dp)
            .testTag("project_item_card"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Recessed thumbnail frame
        Box(
            modifier = Modifier
                .size(72.dp)
                .neumorphicRecessed(shape = RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) {
            when {
                project.coverUri != null -> AsyncImage(
                    model = project.coverUri,
                    contentDescription = project.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp))
                )
                firstVisual?.mediaUri != null -> AsyncImage(
                    model = firstVisual.mediaUri,
                    contentDescription = project.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp))
                )
                firstVisual?.useDemoArt == true -> Image(
                    painter = painterResource(R.drawable.img_demo_scene),
                    contentDescription = project.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp))
                )
            }
        }

        Spacer(Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = project.name,
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = dateFormat.format(Date(project.modifiedAtMillis)),
                color = palette.textMuted,
                fontFamily = InterFont,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = AppIcons.Editor.smartphone,
                    contentDescription = null,
                    tint = palette.accentBlue,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "${project.aspectRatio.label}  |  ${formatShortTimeUs(project.endingPointUs)}  |  ${"%.1f".format(project.sizeKb)} KB",
                    color = palette.textSecondary,
                    fontFamily = JetBrainsMonoFont,
                    fontSize = 11.sp
                )
            }
        }

        if (isSelectionMode) {
            Icon(
                imageVector = if (isSelected) AppIcons.Common.checkCircle else AppIcons.Common.uncheckedCircle,
                contentDescription = if (isSelected) "Selected" else "Not selected",
                tint = if (isSelected) palette.accentBlueBright else palette.textMuted,
                modifier = Modifier.size(26.dp)
            )
        } else {
            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(
                        imageVector = AppIcons.Common.more,
                        contentDescription = "Project options",
                        tint = palette.textPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                    modifier = Modifier.background(palette.cardSurface)
                ) {
                    DropdownMenuItem(
                        text = { Text("Rename", color = palette.textPrimary, fontFamily = InterFont) },
                        onClick = { showMenu = false; onRename() }
                    )
                    DropdownMenuItem(
                        text = { Text("Duplicate", color = palette.textPrimary, fontFamily = InterFont) },
                        onClick = { showMenu = false; onDuplicate() }
                    )
                    DropdownMenuItem(
                        text = { Text("Delete", color = palette.dangerRed, fontFamily = InterFont) },
                        onClick = { showMenu = false; onDelete() }
                    )
                }
            }
        }
    }
}
