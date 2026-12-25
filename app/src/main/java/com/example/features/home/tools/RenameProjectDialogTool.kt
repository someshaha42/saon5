package com.example.features.home.tools

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.InterFont
import com.example.ui.theme.LocalS5Palette

/**
 * Neumorphic dark-navy Rename Project dialog tool for the Home Screen.
 */
@Composable
fun RenameProjectDialog(
    name: String,
    onNameChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalS5Palette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.cardSurface,
        tonalElevation = 8.dp,
        shape = RoundedCornerShape(22.dp),
        title = {
            Text(
                "Rename Project",
                color = palette.textPrimary,
                fontFamily = InterFont,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                label = { Text("Project name", color = palette.textSecondary, fontFamily = InterFont) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = palette.textPrimary,
                    unfocusedTextColor = palette.textPrimary,
                    focusedBorderColor = palette.accentBlue,
                    unfocusedBorderColor = palette.borderSubtle,
                    focusedContainerColor = palette.cardRecessed,
                    unfocusedContainerColor = palette.cardRecessed,
                    cursorColor = palette.accentBlueBright
                )
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    "Save",
                    color = palette.accentBlueBright,
                    fontFamily = InterFont,
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    "Cancel",
                    color = palette.textSecondary,
                    fontFamily = InterFont
                )
            }
        }
    )
}
