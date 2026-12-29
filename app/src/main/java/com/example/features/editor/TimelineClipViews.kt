package com.example.features.editor

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.R
import com.example.core.model.EditorLayer
import com.example.ui.theme.InterFont
import com.example.ui.theme.JetBrainsMonoFont
import com.example.ui.theme.LocalS5Palette
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Duration badge shown inside a selected or actively trimmed clip (matches reference video pill).
 */
@Composable
internal fun TimelineClipDurationBadge(
    durationUs: Long,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(palette.timelineBadgeBg)
            .padding(horizontal = 4.dp, vertical = 1.dp)
    ) {
        Text(
            text = formatShortClipDuration(durationUs),
            color = palette.timelineTimerCurrent,
            fontFamily = JetBrainsMonoFont,
            fontWeight = FontWeight.SemiBold,
            fontSize = 9.5.sp,
            maxLines = 1,
            style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
        )
    }
}

/**
 * Audio clip waveform content rendered cleanly inside uniform-height track strips.
 */
@Composable
internal fun TimelineAudioClipContent(
    layer: EditorLayer,
    waveColor: Color,
    labelColor: Color,
    widthDp: Dp,
    startPad: Dp,
    endPad: Dp,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(vertical = 3.dp)
        ) {
            val barCount = (size.width / 3.dp.toPx()).toInt().coerceIn(8, 240)
            val step = size.width / barCount
            val mid = size.height / 2f
            for (i in 0 until barCount) {
                val envelope = 0.22f + 0.74f * abs(
                    sin(i * 0.34f + layer.id.hashCode() * 0.01f)
                ) * (0.65f + 0.35f * abs(sin(i * 0.87f)))
                val half = mid * envelope
                val x = i * step + step * 0.5f
                drawLine(
                    color = waveColor,
                    start = Offset(x, mid - half),
                    end = Offset(x, mid + half),
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
        if (widthDp >= 52.dp) {
            Text(
                text = layer.name,
                color = labelColor,
                fontFamily = InterFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = startPad, end = endPad)
            )
        }
    }
}

/**
 * VIDEO Layer Strip: seamless repeating frame thumbnails with integrated blue audio waveform overlay.
 */
@Composable
internal fun TimelineVideoFilmstrip(
    layer: EditorLayer,
    widthDp: Dp,
    modifier: Modifier = Modifier
) {
    val palette = LocalS5Palette.current
    val uriStr = layer.mediaUri
    val tileCount = remember(layer.id, layer.durationUs) {
        (layer.durationUs / 1_000_000f).roundToInt().coerceIn(2, 12)
    }

    Box(modifier = modifier) {
        Row(modifier = Modifier.fillMaxSize()) {
            for (i in 0 until tileCount) {
                key(layer.id, uriStr, i) {
                    if (!uriStr.isNullOrBlank()) {
                        val sampleTimeUs = remember(layer.durationUs, i, tileCount) {
                            (layer.durationUs * i) / tileCount
                        }
                        VideoFrameTile(
                            uriString = uriStr,
                            timeUs = sampleTimeUs,
                            contentDescription = if (i == 0) layer.name else null,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                        )
                    } else if (layer.useDemoArt) {
                        Image(
                            painter = painterResource(R.drawable.img_demo_scene),
                            contentDescription = if (i == 0) layer.name else null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(Color(layer.accentColorHex))
                        )
                    }
                }
            }
        }

        // Integrated bottom audio waveform overlay matching reference video
        if (!layer.audio.isMuted && widthDp >= 28.dp) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxSize()
            ) {
                Canvas(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxSize()
                ) {
                    val stripHeight = (size.height * 0.36f).coerceAtLeast(8.dp.toPx())
                    val stripTop = size.height - stripHeight
                    drawRect(
                        color = Color(0x6B041427),
                        topLeft = Offset(0f, stripTop),
                        size = androidx.compose.ui.geometry.Size(size.width, stripHeight)
                    )
                    val stepPx = 2.6.dp.toPx()
                    val barCount = (size.width / stepPx).toInt().coerceIn(4, 260)
                    val actualStep = size.width / barCount
                    val baseY = size.height - 1.dp.toPx()
                    for (i in 0 until barCount) {
                        val env = 0.18f + 0.78f * abs(
                            sin(i * 0.31f + layer.id.hashCode() * 0.013f)
                        ) * (0.55f + 0.45f * abs(sin(i * 0.89f + 0.6f)))
                        val h = (stripHeight - 2.dp.toPx()) * env
                        val x = i * actualStep + actualStep * 0.5f
                        drawLine(
                            color = palette.audioWave.copy(alpha = 0.92f),
                            start = Offset(x, baseY),
                            end = Offset(x, (baseY - h).coerceAtLeast(stripTop + 1.dp.toPx())),
                            strokeWidth = 1.5.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
        }
    }
}

/**
 * PHOTO / IMAGE / PNG Layer Strip: continuous panoramic strip with fixed decode size.
 */
@Composable
internal fun TimelinePanoramicImageStrip(
    layer: EditorLayer,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val uriStr = layer.mediaUri

    Box(modifier = modifier) {
        when {
            !uriStr.isNullOrBlank() -> {
                val request = remember(uriStr) {
                    ImageRequest.Builder(context)
                        .data(uriStr)
                        .size(640, 144)
                        .crossfade(false)
                        .build()
                }
                AsyncImage(
                    model = request,
                    contentDescription = layer.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            layer.useDemoArt -> {
                Image(
                    painter = painterResource(R.drawable.img_demo_scene),
                    contentDescription = layer.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(layer.accentColorHex))
                )
            }
        }
    }
}

@Composable
private fun VideoFrameTile(
    uriString: String,
    timeUs: Long,
    contentDescription: String?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var frame by remember(uriString, timeUs) {
        mutableStateOf<Bitmap?>(VideoThumbnailCache.get("$uriString@$timeUs"))
    }
    LaunchedEffect(uriString, timeUs) {
        if (frame == null) {
            frame = VideoThumbnailCache.loadFrame(context, uriString, timeUs)
        }
    }
    val bmp = frame
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    } else {
        AsyncImage(
            model = remember(uriString) {
                ImageRequest.Builder(context)
                    .data(uriString)
                    .size(320, 160)
                    .crossfade(false)
                    .build()
            },
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    }
}

internal fun formatShortClipDuration(durationUs: Long): String {
    val totalTenths = (durationUs / 100_000L).coerceAtLeast(0L)
    val mins = totalTenths / 600L
    val secs = (totalTenths % 600L) / 10L
    val tenths = totalTenths % 10L
    return if (mins > 0L) "%d:%02d.%ds".format(mins, secs, tenths) else "%d.%ds".format(secs, tenths)
}

internal fun chooseRulerStepSeconds(pxPerSec: Float): Int {
    val candidates = intArrayOf(1, 2, 5, 10, 15, 20, 30, 60, 120, 300, 600)
    val minSpacingDp = 74f
    for (step in candidates) {
        if (step * pxPerSec >= minSpacingDp) return step
    }
    return 600
}
