package com.example.features.editor.tools

import android.os.SystemClock
import com.example.ui.icons.AppIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.LocalS5Palette
import kotlinx.coroutines.launch

/**
 * Centered Control Bar Play/Pause button (vertical splitter removed).
 * - Single tap toggles play/pause.
 * - Quick double-tap toggles fullscreen preview.
 */
@Composable
fun PlayPauseToolButton(
    isPlaying: Boolean,
    onTogglePlayPause: () -> Unit,
    onToggleFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val playInteraction = remember { MutableInteractionSource() }

    val latestOnTogglePlayPause by rememberUpdatedState(onTogglePlayPause)
    val latestOnToggleFullscreen by rememberUpdatedState(onToggleFullscreen)

    val playDesc = stringResource(R.string.cd_play_pause)

    Box(
        modifier = modifier.height(48.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(width = 56.dp, height = 44.dp)
                .clip(CircleShape)
                .background(
                    if (isPlaying) palette.accentBlueSurface
                    else androidx.compose.ui.graphics.Color.Transparent
                )
                .indication(playInteraction, ripple(bounded = true))
                .semantics {
                    role = Role.Button
                    contentDescription = playDesc
                }
                .pointerInput(Unit) {
                    val touchSlop = viewConfiguration.touchSlop
                    val doubleTapTimeoutMs = 250L
                    val maxSingleTapHoldMs = 360L
                    awaitEachGesture {
                        val down1 = awaitFirstDown(requireUnconsumed = false)
                        down1.consume()
                        val down1Time = SystemClock.uptimeMillis()
                        val press1 = PressInteraction.Press(down1.position)
                        scope.launch { playInteraction.emit(press1) }

                        var up1Time = -1L
                        var tap1SlopExceeded = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down1.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                up1Time = SystemClock.uptimeMillis()
                                break
                            }
                            if ((change.position - down1.position).getDistance() > touchSlop) {
                                tap1SlopExceeded = true
                            }
                        }
                        scope.launch { playInteraction.emit(PressInteraction.Release(press1)) }

                        if (tap1SlopExceeded || up1Time < 0L || (up1Time - down1Time) > maxSingleTapHoldMs) {
                            return@awaitEachGesture
                        }

                        val down2 = withTimeoutOrNull(doubleTapTimeoutMs) {
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.firstOrNull {
                                    it.pressed && it.changedToDownIgnoreConsumed()
                                }
                                if (pressed != null) {
                                    return@withTimeoutOrNull pressed
                                }
                            }
                            @Suppress("UNREACHABLE_CODE")
                            null
                        }

                        if (down2 == null) {
                            latestOnTogglePlayPause()
                        } else {
                            down2.consume()
                            val press2 = PressInteraction.Press(down2.position)
                            scope.launch { playInteraction.emit(press2) }
                            var tap2Valid = (down2.position - down1.position).getDistance() <= touchSlop * 2.5f
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down2.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                if ((change.position - down2.position).getDistance() > touchSlop) {
                                    tap2Valid = false
                                }
                            }
                            scope.launch { playInteraction.emit(PressInteraction.Release(press2)) }
                            if (tap2Valid) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                latestOnToggleFullscreen()
                            }
                        }
                    }
                }
                .testTag("control_play_button"),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isPlaying) AppIcons.Editor.pause else AppIcons.Editor.play,
                contentDescription = playDesc,
                tint = if (isPlaying) palette.accentBlue else palette.textPrimary,
                modifier = Modifier.size(30.dp)
            )
        }
    }
}
