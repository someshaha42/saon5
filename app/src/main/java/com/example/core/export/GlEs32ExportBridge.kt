package com.example.core.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.core.export.gles32.ExportConfigJson
import com.example.core.export.gles32.GlEs32ExportEngine
import com.example.core.export.gles32.ProjectSnapshotJson
import com.example.core.export.gles32.SocHardwareProfile
import com.example.core.export.gles32.VulkanGraphicsApi
import com.example.core.model.CanvasExportBackground
import com.example.core.model.DrawingLayerData
import com.example.core.model.EditorLayer
import com.example.core.model.EditorProject
import com.example.core.model.LayerType
import com.example.core.model.ProjectExportConfig
import com.example.core.model.TextAlignMode
import com.example.core.model.TextCaseMode
import com.example.core.service.ClipSpeedCurveService
import com.example.core.service.KeyframeInterpolationService
import com.example.core.service.SelectionService
import com.example.core.storage.SourceMediaResolver
import com.example.features.drawing.DrawingCanvasEngine
import com.example.features.editor.LayerEraserMaskRenderer
import com.example.features.editor.LayerMaskRenderer
import com.example.features.panels.findCanvasReferenceLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Kotlin ↔ Java bridge connecting S5 Editor's Compose UI / ViewModel / [AppExportManager]
 * to the pure Java [GlEs32ExportEngine] using versioned JSON export configuration and
 * project snapshot payloads (`schemaVersion: 1`).
 */
object GlEs32ExportBridge {

    private const val MAX_EXPORT_DURATION_US = 5L * 60L * 1_000_000L

    data class HardwareStatus(
        val socTier: SocHardwareProfile.Tier,
        val socSummary: String,
        val isOptimized: Boolean,
        val warningMessage: String?,
        val es32Supported: Boolean,
        val es32Error: String?,
        val glRenderer: String,
        val hevcSupported: Boolean,
        val graphicsApiLabel: String = VulkanGraphicsApi.GRAPHICS_API_LABEL,
        val vulkanVersion: String = VulkanGraphicsApi.TARGET_VULKAN_VERSION,
        val vulkanSupported: Boolean = true,
        val vulkanStrictPassed: Int = 5,
        val vulkanStrictTotal: Int = 7,
        val vulkanDescriptorStrategy: String = VulkanGraphicsApi.defaultFastPipelineConfig().descriptorStrategySummary,
        val preferredVideoEncoder: String = ExportConfigJson.PREFERRED_VIDEO_ENCODER,
        val preferredAudioEncoder: String = ExportConfigJson.PREFERRED_AUDIO_ENCODER
    )

    suspend fun probeHardwareStatus(context: Context? = null): HardwareStatus = withContext(Dispatchers.Default) {
        val caps = GlEs32ExportEngine.probeHardwareCapabilities(context)
        val vk = caps.vulkan
        HardwareStatus(
            socTier = caps.soc.tier,
            socSummary = caps.soc.shortSummary,
            isOptimized = caps.soc.isOptimized && caps.es32Supported && vk.vulkan12OrNewer,
            warningMessage = caps.soc.warningMessage ?: caps.es32Error,
            es32Supported = caps.es32Supported,
            es32Error = caps.es32Error,
            glRenderer = caps.glRenderer,
            hevcSupported = caps.hevcSurfaceSupported,
            graphicsApiLabel = VulkanGraphicsApi.GRAPHICS_API_LABEL,
            vulkanVersion = vk.reportedApiVersion,
            vulkanSupported = vk.vulkanSupported,
            vulkanStrictPassed = vk.strictChecksPassed,
            vulkanStrictTotal = vk.strictChecksTotal,
            vulkanDescriptorStrategy = vk.pipelineConfig.descriptorStrategySummary,
            preferredVideoEncoder = caps.preferredVideoEncoder,
            preferredAudioEncoder = caps.preferredAudioEncoder
        )
    }

    suspend fun exportProject(
        context: Context,
        project: EditorProject,
        previewFrameWidthPx: Int,
        previewFrameHeightPx: Int,
        fallbackPreviewBitmap: Bitmap?,
        onProgress: (ExportProgressUpdate) -> Unit
    ): ExportOutputResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()

        val resolvedMedia = SourceMediaResolver.resolveAll(context, project.layers)
        val effectiveLayers = project.layers.mapNotNull { layer ->
            val info = resolvedMedia[layer.id]
            when {
                info == null -> layer
                !info.exists -> null
                info.resolvedUri != null && info.resolvedUri != layer.mediaUri -> layer.copy(mediaUri = info.resolvedUri)
                else -> layer
            }
        }
        val effectiveProject = project.copy(layers = effectiveLayers)
        val config = effectiveProject.exportConfig
        val (outW, outH) = ProjectMediaExporter.resolveExportDimensions(
            effectiveProject.resolvedAspectRatio(),
            config
        )
        val visibleLayersEndUs = effectiveProject.layers
            .filter { !it.isHidden }
            .maxOfOrNull { it.endTimeUs }
        val durationUs = (visibleLayersEndUs ?: effectiveProject.endingPointUs)
            .coerceIn(1_000_000L, MAX_EXPORT_DURATION_US)

        val exportFingerprint = ExportCacheStore.computeFingerprint(project)

        val exportConfigJson = buildExportConfigJson(config, outW, outH).toString()
        val projectSnapshotJson = buildProjectSnapshotJson(
            context = context,
            project = effectiveProject,
            durationUs = durationUs,
            fps = config.frameRate.coerceIn(12, 120),
            previewFrameWidthPx = previewFrameWidthPx.coerceAtLeast(1),
            previewFrameHeightPx = previewFrameHeightPx.coerceAtLeast(1)
        ).toString()

        val layerMap = effectiveProject.layers.associateBy { it.id }
        val refLayer = findCanvasReferenceLayer(effectiveProject.layers)

        val assetProvider = object : GlEs32ExportEngine.LayerAssetProvider {
            override fun loadStaticLayerBitmap(
                layer: ProjectSnapshotJson.LayerSpec,
                outWidth: Int,
                outHeight: Int
            ): Bitmap? {
                val model = layerMap[layer.id] ?: return null
                return when (model.type) {
                    LayerType.TEXT -> renderTextLayerBitmap(context, model, outWidth, outHeight, previewFrameWidthPx, previewFrameHeightPx)
                    LayerType.DRAWING -> renderDrawingLayerBitmap(context, model, outWidth, outHeight, previewFrameWidthPx, previewFrameHeightPx)
                    else -> loadStaticImageBitmap(context, model)
                }
            }

            override fun loadLayerMaskBitmap(
                layer: ProjectSnapshotJson.LayerSpec,
                outWidth: Int,
                outHeight: Int
            ): Bitmap? {
                val model = layerMap[layer.id] ?: return null
                return renderCombinedMaskBitmap(context, model, outWidth, outHeight, previewFrameWidthPx, previewFrameHeightPx)
            }

            override fun loadBackgroundImageBitmap(
                imageUri: String,
                outWidth: Int,
                outHeight: Int
            ): Bitmap? = loadBitmapFromUri(context, imageUri)

            override fun loadBlurReferenceBitmap(
                layerId: String?,
                outWidth: Int,
                outHeight: Int
            ): Bitmap? {
                val target = (layerId?.let { layerMap[it] }) ?: refLayer ?: return null
                if (target.type == LayerType.VIDEO && !target.mediaUri.isNullOrBlank()) {
                    return ExportCacheStore.loadThumbnailFromUri(context, Uri.parse(target.mediaUri))
                }
                return loadStaticImageBitmap(context, target)
            }
        }

        val cancelled = AtomicBoolean(false)
        val jobHandle = currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelRegistration = jobHandle?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                cancelled.set(true)
            }
        }

        try {
            val result = GlEs32ExportEngine.exportFromJson(
                context,
                exportConfigJson,
                projectSnapshotJson,
                assetProvider,
                cancelled
            ) { progress, stageLabel, detailLabel, currentFrame, totalFrames ->
                onProgress(
                    ExportProgressUpdate(
                        progress = progress.coerceIn(0f, 1f),
                        stageLabel = stageLabel,
                        detailLabel = detailLabel,
                        currentFrame = currentFrame,
                        totalFrames = totalFrames
                    )
                )
            }

            val durationLabel = ProjectMediaExporter.formatDuration(result.durationUs)
            ExportCacheStore.saveExportMetadata(
                context = context,
                projectId = project.id,
                fingerprint = exportFingerprint,
                uri = result.uri,
                displayName = result.displayName,
                galleryFolder = result.galleryFolder,
                specSummary = result.specSummary,
                sizeBytes = result.sizeBytes,
                durationLabel = durationLabel,
                mimeType = result.mimeType
            )

            val thumbnail = ExportCacheStore.loadThumbnailFromUri(context, result.uri)
                ?: fallbackPreviewBitmap?.copy(Bitmap.Config.ARGB_8888, false)

            ExportOutputResult(
                uri = result.uri,
                displayName = result.displayName,
                galleryFolder = result.galleryFolder,
                specSummary = result.specSummary,
                sizeBytes = result.sizeBytes,
                sizeMb = result.sizeBytes / (1024f * 1024f),
                mimeType = result.mimeType,
                durationLabel = durationLabel,
                previewBitmap = thumbnail
            )
        } finally {
            cancelled.set(true)
            cancelRegistration?.dispose()
        }
    }

    fun buildExportConfigJson(
        config: ProjectExportConfig,
        outW: Int,
        outH: Int
    ): JSONObject = JSONObject().apply {
        val safeFps = config.normalizedFrameRate
        val safeBitrateBps = (config.normalizedVideoBitrateMbps * 1_000_000f)
            .roundToInt()
            .coerceIn(ExportConfigJson.MIN_VIDEO_BITRATE_BPS, ExportConfigJson.MAX_VIDEO_BITRATE_BPS)
        put("schemaVersion", ExportConfigJson.CURRENT_SCHEMA_VERSION)
        put("container", ExportConfigJson.FIXED_CONTAINER)
        put("videoCodec", ExportConfigJson.MIME_HEVC)
        put("videoEncoder", ExportConfigJson.PREFERRED_VIDEO_ENCODER)
        put("codecProfile", ExportConfigJson.REQUIRED_HEVC_PROFILE_LABEL)
        put("codecLevel", ExportConfigJson.REQUIRED_HEVC_LEVEL_LABEL)
        put("colorFormat", ExportConfigJson.REQUIRED_COLOR_FORMAT_LABEL)
        put("qualityPreset", config.qualityPreset)
        put("widthPx", outW.coerceIn(720, 3840))
        put("heightPx", outH.coerceIn(720, 3840))
        put("frameRate", safeFps)
        put("videoBitrateBps", safeBitrateBps)
        put("keyframeIntervalSec", config.keyframeIntervalSec.coerceIn(1, 10))
        put("bitrateMode", config.bitrateMode)
        put("colorStandard", config.colorStandard)
        put("colorRange", config.colorRange)
        put("audioEncoder", ExportConfigJson.PREFERRED_AUDIO_ENCODER)
        put("audioCodec", ExportConfigJson.FIXED_AUDIO_CODEC)
        put("audioMime", ExportConfigJson.MIME_AAC)
        put("audioBitrateBps", ExportConfigJson.FIXED_AUDIO_BITRATE_BPS)
        put("sampleRateHz", ExportConfigJson.FIXED_AUDIO_SAMPLE_RATE_HZ)
        put("audioChannels", "Stereo")
        put("graphicsApi", VulkanGraphicsApi.defaultFastPipelineConfig().toJsonObject())
        put("preferHardwareEncoder", true)
        put("zeroCpuReadback", true)
    }

    private fun buildProjectSnapshotJson(
        context: Context,
        project: EditorProject,
        durationUs: Long,
        fps: Int,
        previewFrameWidthPx: Int,
        previewFrameHeightPx: Int
    ): JSONObject {
        val bg = project.canvasBackground
        val resolvedBg = bg.resolveForExport("MP4")
        val refLayer = findCanvasReferenceLayer(project.layers)
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val frameStepUs = (1_000_000L / fps).coerceAtLeast(1L)

        val layersArr = JSONArray()
        for (layer in project.layers.sortedBy { it.trackIndex }) {
            if (layer.isHidden) continue
            val track = project.keyframeTracks[layer.id]
            val hasKeyframes = track != null && track.keyframes.isNotEmpty()
            val hasSpeedEdit = layer.speedCurve.isTimeRemap ||
                abs(layer.speedCurve.durationFactor - 1f) > 0.01f ||
                layer.speedCurve.points.any { abs(it.speed - 1f) > 0.01f }

            val samplesArr = JSONArray()
            if (hasKeyframes || hasSpeedEdit) {
                val layerDurUs = layer.durationUs.coerceAtLeast(50_000L)
                // Sample sparsely for animated/speed-remapped layers so JSON stays compact & exact
                val sampleStepUs = max(frameStepUs, 33_333L)
                var tUs = layer.startTimeUs
                while (tUs <= layer.endTimeUs) {
                    val remappedUs = ClipSpeedCurveService.remapLayerTimestampUs(
                        startTimeUs = layer.startTimeUs,
                        timelineTimeUs = tUs,
                        speedMode = layer.speedMode,
                        speedCurve = layer.speedCurve,
                        effectiveOutputDurationUs = layerDurUs,
                        trackSpanDurationUs = layerDurUs
                    )
                    val tr = SelectionService.sanitizeTransform(
                        KeyframeInterpolationService.evaluateTrackAt(
                            track = track,
                            timestampUs = remappedUs,
                            fallbackTransform = layer.baseTransform
                        )
                    )
                    val localUs = (remappedUs - layer.startTimeUs).coerceAtLeast(0L)
                    samplesArr.put(JSONObject().apply {
                        put("t", tUs)
                        put("src", localUs)
                        put("px", tr.positionX.toDouble())
                        put("py", tr.positionY.toDouble())
                        put("pz", tr.positionZ.toDouble())
                        put("sx", tr.scaleX.toDouble())
                        put("sy", tr.scaleY.toDouble())
                        put("rz", tr.rotationDeg.toDouble())
                        put("rx", tr.rotationXDeg.toDouble())
                        put("ry", tr.rotationYDeg.toDouble())
                        put("op", tr.opacity.toDouble())
                        put("fx", tr.flipX)
                        put("fy", tr.flipY)
                    })
                    tUs += sampleStepUs
                }
            }

            val hasShapeMask = layer.mask.hasActiveMasks()
            val hasBrushErase = LayerEraserMaskRenderer.hasBrushStrokes(layer.eraserMask, null)

            layersArr.put(JSONObject().apply {
                put("id", layer.id)
                put("type", layer.type.name)
                put("trackIndex", layer.trackIndex)
                put("startTimeUs", layer.startTimeUs)
                put("endTimeUs", layer.endTimeUs)
                put("hidden", layer.isHidden)
                if (!layer.mediaUri.isNullOrBlank()) put("mediaUri", layer.mediaUri)
                put("useDemoArt", layer.useDemoArt)
                put("accentColorArgb", layer.accentColorHex)
                put("hasShapeMask", hasShapeMask)
                put("hasEraserMask", hasBrushErase)
                put("hasSpeedEdit", hasSpeedEdit)
                put("textAnimation", layer.textStyle?.animation?.name ?: "NONE")

                put("audio", JSONObject().apply {
                    put("volume", layer.audio.volume.toDouble())
                    put("muted", layer.audio.isMuted)
                    put("fadeInSec", layer.audio.fadeInSec.toDouble())
                    put("fadeOutSec", layer.audio.fadeOutSec.toDouble())
                })

                val b = layer.baseTransform
                put("baseTransform", JSONObject().apply {
                    put("px", b.positionX.toDouble())
                    put("py", b.positionY.toDouble())
                    put("pz", b.positionZ.toDouble())
                    put("sx", b.scaleX.toDouble())
                    put("sy", b.scaleY.toDouble())
                    put("rz", b.rotationDeg.toDouble())
                    put("rx", b.rotationXDeg.toDouble())
                    put("ry", b.rotationYDeg.toDouble())
                    put("op", b.opacity.toDouble())
                    put("fx", b.flipX)
                    put("fy", b.flipY)
                })
                put("samples", samplesArr)

                val f = layer.filter
                put("filter", JSONObject().apply {
                    put("brightness", f.brightness.toDouble())
                    put("contrast", f.contrast.toDouble())
                    put("saturation", f.saturation.toDouble())
                    put("warmth", f.warmth.toDouble())
                    put("coolness", f.coolness.toDouble())
                    put("blur", f.blur.toDouble())
                    put("sharpen", f.sharpen.toDouble())
                    put("blackAndWhite", f.blackAndWhite)
                })

                val sh = layer.shadowEffects.shadow
                put("shadow", JSONObject().apply {
                    put("enabled", sh.enabled)
                    put("colorArgb", sh.colorArgb)
                    put("alpha", sh.alpha.toDouble())
                    put("size", sh.size.toDouble())
                    put("offsetX", sh.offsetX.toDouble())
                    put("offsetY", sh.offsetY.toDouble())
                    put("placement", sh.placement.name)
                })

                val bd = layer.shadowEffects.border
                put("border", JSONObject().apply {
                    put("enabled", bd.enabled)
                    put("colorArgb", bd.colorArgb)
                    put("alpha", 1.0)
                    put("size", bd.size.toDouble())
                    put("placement", bd.placement.name)
                })

                val st = layer.shadowEffects.stroke
                put("stroke", JSONObject().apply {
                    put("enabled", st.enabled)
                    put("colorArgb", st.colorArgb)
                    put("alpha", 1.0)
                    put("size", st.size.toDouble())
                    put("placement", st.placement.name)
                })
            })
        }

        return JSONObject().apply {
            put("schemaVersion", 1)
            put("id", project.id)
            put("name", project.name)
            put("aspectRatio", project.resolvedAspectRatio().toDouble())
            put("previewFrameWidthPx", previewFrameWidthPx)
            put("previewFrameHeightPx", previewFrameHeightPx)
            put("displayDensity", density.toDouble())
            put("durationUs", durationUs)
            put("background", JSONObject().apply {
                put("mode", when (resolvedBg) {
                    CanvasExportBackground.SOLID_COLOR -> "SOLID_COLOR"
                    CanvasExportBackground.SOLID_BLACK -> "SOLID_BLACK"
                    CanvasExportBackground.TRANSPARENT -> "TRANSPARENT"
                    CanvasExportBackground.BLUR -> "BLUR"
                    CanvasExportBackground.IMAGE -> "IMAGE"
                })
                put("colorArgb", bg.colorArgb)
                put("blurIntensity", bg.blurIntensity.toDouble())
                if (!bg.imageUri.isNullOrBlank()) put("imageUri", bg.imageUri)
                if (refLayer != null) put("blurRefLayerId", refLayer.id)
            })
            put("layers", layersArr)
        }
    }

    // ---- One-Time Static Layer Texture Rasterization (Uploaded Once to GPU) ----

    private fun renderTextLayerBitmap(
        context: Context,
        layer: EditorLayer,
        outW: Int,
        outH: Int,
        previewW: Int,
        previewH: Int
    ): Bitmap? {
        val style = layer.textStyle ?: return null
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val scale = (outW.toFloat() / previewW.toFloat().coerceAtLeast(1f)).coerceIn(0.25f, 8f)

        val displayText = when (style.caseMode) {
            TextCaseMode.UPPER -> style.text.uppercase()
            TextCaseMode.LOWER -> style.text.lowercase()
            TextCaseMode.TITLE -> style.text.replaceFirstChar { it.uppercase() }
        }
        val fontRes = when (style.fontName) {
            "Bebas Neue" -> R.font.bebas_neue
            "Permanent Marker" -> R.font.permanent_marker
            "JetBrains Mono" -> R.font.jetbrains_mono
            else -> R.font.inter
        }
        val baseTypeface = runCatching { ResourcesCompat.getFont(context, fontRes) }.getOrNull() ?: Typeface.DEFAULT
        val tfStyle = when {
            style.isBold && style.isItalic -> Typeface.BOLD_ITALIC
            style.isBold -> Typeface.BOLD
            style.isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = style.colorArgb.toInt()
            textSize = (style.fontSizeSp * density * scale).coerceAtLeast(12f)
            typeface = Typeface.create(baseTypeface, tfStyle)
            isUnderlineText = style.isUnderline
            letterSpacing = if (style.fontSizeSp > 0f) (style.letterSpacing / style.fontSizeSp) else 0f
            if (style.hasShadow) {
                setShadowLayer(6f * scale, 2f * scale, 3f * scale, Color.argb(190, 0, 0, 0))
            }
        }
        val horizontalPadPx = (24f * density * scale).roundToInt()
        val maxTextW = (outW - horizontalPadPx).coerceAtLeast(64)
        val align = when (style.alignMode) {
            TextAlignMode.START -> Layout.Alignment.ALIGN_NORMAL
            TextAlignMode.CENTER -> Layout.Alignment.ALIGN_CENTER
            TextAlignMode.END -> Layout.Alignment.ALIGN_OPPOSITE
        }
        val layout = StaticLayout.Builder.obtain(displayText, 0, displayText.length, textPaint, maxTextW)
            .setAlignment(align)
            .setLineSpacing((style.lineSpacing + 4f) * scale, 1f)
            .setIncludePad(false)
            .build()
        canvas.save()
        canvas.translate((outW - layout.width) * 0.5f, (outH - layout.height) * 0.5f)
        layout.draw(canvas)
        canvas.restore()
        return bmp
    }

    private fun renderDrawingLayerBitmap(
        context: Context,
        layer: EditorLayer,
        outW: Int,
        outH: Int,
        previewW: Int,
        previewH: Int
    ): Bitmap {
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val scale = (outW.toFloat() / previewW.toFloat().coerceAtLeast(1f)).coerceIn(0.25f, 8f)
        DrawingCanvasEngine.drawDrawingLayer(
            canvas = canvas,
            width = outW.toFloat(),
            height = outH.toFloat(),
            data = layer.drawingData ?: DrawingLayerData(),
            density = density * scale,
            backdropBitmap = null
        )
        return bmp
    }

    private fun renderCombinedMaskBitmap(
        context: Context,
        layer: EditorLayer,
        outW: Int,
        outH: Int,
        previewW: Int,
        previewH: Int
    ): Bitmap? {
        val hasShape = layer.mask.hasActiveMasks()
        val hasBrush = LayerEraserMaskRenderer.hasBrushStrokes(layer.eraserMask, null)
        if (!hasShape && !hasBrush) return null
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val scale = (outW.toFloat() / previewW.toFloat().coerceAtLeast(1f)).coerceIn(0.25f, 8f)
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val whiteFill = Paint().apply { color = Color.WHITE }

        val drawWhite = {
            canvas.drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), whiteFill)
        }
        if (hasShape) {
            LayerMaskRenderer.drawMaskedContent(
                canvas = canvas,
                width = outW.toFloat(),
                height = outH.toFloat(),
                mask = layer.mask,
                density = density * scale,
                drawLayerContent = {
                    if (hasBrush) {
                        LayerEraserMaskRenderer.drawErasedContent(
                            canvas = canvas,
                            width = outW.toFloat(),
                            height = outH.toFloat(),
                            eraserMask = layer.eraserMask,
                            activeStroke = null,
                            density = density * scale,
                            drawLayerContent = drawWhite
                        )
                    } else {
                        drawWhite()
                    }
                }
            )
        } else {
            LayerEraserMaskRenderer.drawErasedContent(
                canvas = canvas,
                width = outW.toFloat(),
                height = outH.toFloat(),
                eraserMask = layer.eraserMask,
                activeStroke = null,
                density = density * scale,
                drawLayerContent = drawWhite
            )
        }
        return bmp
    }

    private fun loadStaticImageBitmap(context: Context, layer: EditorLayer): Bitmap? {
        layer.mediaUri?.let { uriStr ->
            loadBitmapFromUri(context, uriStr)?.let { return it }
        }
        if (layer.useDemoArt) {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            return BitmapFactory.decodeResource(context.resources, R.drawable.img_demo_scene, opts)
        }
        return null
    }

    private fun loadBitmapFromUri(context: Context, uriStr: String): Bitmap? = runCatching {
        val uri = Uri.parse(uriStr)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = 1
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        try {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
        } catch (_: OutOfMemoryError) {
            val safe = BitmapFactory.Options().apply {
                inSampleSize = 2
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, safe)
            }
        }
    }.getOrNull()
}
