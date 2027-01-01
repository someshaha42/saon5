package com.example.features.remover

import ai.onnxruntime.NodeInfo
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Debug
import android.provider.MediaStore
import com.example.core.platform.AndroidPlatformCompat
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.exp
import kotlin.math.floor

/**
 * Executes the official withoutBG Open Weights v4 (10.12.4) routed ONNX pipeline
 * strictly sequentially with minimal RAM footprint:
 *
 * 1. Load ONLY the Shared Backbone / Router -> compute `route_logits` (+ features if Matting).
 * 2. Close & release Backbone `OrtSession` immediately.
 * 3. Load & execute ONLY the routed specialist branch (`withoutBG Matting` OR `BiRefNet General`).
 * 4. Close & release branch `OrtSession` immediately.
 * 5. Bilinearly upsample alpha matte row-by-row to the exact original image dimensions
 *    and save a lossless transparent RGBA PNG.
 *
 * Measures actual peak process PSS, native heap, and JVM heap throughout execution.
 */
class WithoutBgOnnxEngine(private val context: Context) {

    data class InferenceOutcome(
        val outputPngFile: File,
        val width: Int,
        val height: Int,
        val fileSizeBytes: Long,
        val branch: RemoverRouteBranch,
        val routedCategory: String,
        val routeConfidence: Float,
        val elapsedMs: Long,
        val memoryStats: RemoverMemoryStats
    )

    private class FeatureTensorSnapshot(
        val name: String,
        val shape: LongArray,
        val data: FloatArray
    )

    private class MemoryTracker(context: Context) {
        private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        private val deviceTotalRamMb: Long = run {
            val info = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(info)
            info.totalMem / (1024L * 1024L)
        }
        val baselinePssMb: Float = samplePssMb()
        var peakPssMb: Float = baselinePssMb
            private set
        var peakNativeMb: Float = sampleNativeMb()
            private set
        var peakJavaMb: Float = sampleJavaMb()
            private set

        fun sample(): Float {
            val pss = samplePssMb()
            val nat = sampleNativeMb()
            val jvm = sampleJavaMb()
            if (pss > peakPssMb) peakPssMb = pss
            if (nat > peakNativeMb) peakNativeMb = nat
            if (jvm > peakJavaMb) peakJavaMb = jvm
            return pss
        }

        fun snapshot(): RemoverMemoryStats {
            sample()
            return RemoverMemoryStats(
                baselinePssMb = baselinePssMb,
                peakPssMb = peakPssMb,
                peakNativeHeapMb = peakNativeMb,
                peakJavaHeapMb = peakJavaMb,
                deviceTotalRamMb = deviceTotalRamMb
            )
        }

        private fun samplePssMb(): Float {
            return runCatching {
                val info = Debug.MemoryInfo()
                Debug.getMemoryInfo(info)
                info.totalPss / 1024f
            }.getOrDefault(0f)
        }

        private fun sampleNativeMb(): Float {
            return Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
        }

        private fun sampleJavaMb(): Float {
            val rt = Runtime.getRuntime()
            return (rt.totalMemory() - rt.freeMemory()) / (1024f * 1024f)
        }
    }

    fun runPipeline(
        sourceBitmap: Bitmap,
        outputPngFile: File,
        backboneFile: File,
        mattingFile: File,
        birefnetFile: File,
        sidecarFile: File?,
        configFile: File?,
        onProgress: (percent: Int, stage: String, branch: RemoverRouteBranch?, category: String?, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): InferenceOutcome {
        val startMs = System.currentTimeMillis()
        val mem = MemoryTracker(context)
        val origWidth = sourceBitmap.width
        val origHeight = sourceBitmap.height

        fun report(pct: Int, stage: String, branch: RemoverRouteBranch? = null, category: String? = null) {
            val cur = mem.sample()
            onProgress(pct, stage, branch, category, cur, mem.peakPssMb)
        }

        val sidecar = WithoutBgSidecarParser.parseSidecarFile(sidecarFile, configFile)
        val env = OrtEnvironment.getEnvironment()
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

        var selectedBranch: RemoverRouteBranch = RemoverRouteBranch.MATTING
        var routedCategory = "auto"
        var routeConfidence = 0f
        var savedFeatures = emptyMap<String, FeatureTensorSnapshot>()

        // -----------------------------------------------------------------
        // STAGE 1: Shared Backbone / Router (loaded alone, closed immediately)
        // -----------------------------------------------------------------
        report(10, "Loading Shared Backbone / Router…")
        createLowMemorySessionOptions(threads).use { opts ->
            env.createSession(backboneFile.absolutePath, opts).use { backboneSession ->
                report(18, "Analyzing image for routing…")
                val backboneInputInfo = resolvePrimaryImageInput(backboneSession, sidecar.backbone.inputNames)
                val (bbW, bbH) = resolveInputSpatialSize(backboneInputInfo, sidecar.backbone, 448, 448)
                val bbFloatData = bitmapToNchwFloatArray(
                    bitmap = sourceBitmap,
                    targetW = bbW,
                    targetH = bbH,
                    hint = sidecar.backbone
                )
                val bbShape = longArrayOf(1L, 3L, bbH.toLong(), bbW.toLong())

                OnnxTensor.createTensor(env, FloatBuffer.wrap(bbFloatData), bbShape).use { inputTensor ->
                    val inputs = mapOf(backboneInputInfo.name to inputTensor)
                    backboneSession.run(inputs).use { outputs ->
                        report(32, "Computing router logits…")
                        val (logits, outputNames) = extractRouteLogits(outputs)
                        if (logits != null && logits.isNotEmpty()) {
                            val probs = softmax(logits)
                            var bestIdx = 0
                            var bestProb = probs[0]
                            for (i in 1 until probs.size) {
                                if (probs[i] > bestProb) {
                                    bestProb = probs[i]
                                    bestIdx = i
                                }
                            }
                            val decision = sidecar.resolveBranchForIndex(bestIdx)
                            selectedBranch = decision.first
                            routedCategory = decision.second
                            routeConfidence = bestProb
                        } else {
                            // Safety fallback if a variant graph emits a single category score
                            selectedBranch = RemoverRouteBranch.MATTING
                            routedCategory = "matting_default"
                            routeConfidence = 1f
                        }

                        // Only keep backbone feature tensors if routing to Matting!
                        if (selectedBranch == RemoverRouteBranch.MATTING) {
                            val featureMap = linkedMapOf<String, FeatureTensorSnapshot>()
                            for (outName in outputNames) {
                                if (isRouteLogitsName(outName)) continue
                                val optVal = outputs.get(outName)
                                if (optVal.isPresent) {
                                    val tensor = optVal.get() as? OnnxTensor ?: continue
                                    val info = tensor.info
                                    if (info.shape.size >= 3) {
                                        val flat = copyTensorToFloatArray(tensor)
                                        if (flat != null) {
                                            featureMap[outName] = FeatureTensorSnapshot(
                                                name = outName,
                                                shape = info.shape.clone(),
                                                data = flat
                                            )
                                        }
                                    }
                                }
                            }
                            savedFeatures = featureMap
                        }
                        mem.sample()
                    }
                }
            } // Backbone session CLOSED & native memory released BEFORE loading specialist branch!
        }

        // Encourage native arena / heap reclaim between graphs
        System.gc()
        report(
            42,
            "Routed to ${selectedBranch.label} ($routedCategory)",
            selectedBranch,
            routedCategory
        )

        // -----------------------------------------------------------------
        // STAGE 2: Execute ONLY the selected specialist branch
        // -----------------------------------------------------------------
        val alphaResult: AlphaMatteResult = when (selectedBranch) {
            RemoverRouteBranch.MATTING -> {
                runMattingBranch(
                    env = env,
                    threads = threads,
                    mattingFile = mattingFile,
                    sourceBitmap = sourceBitmap,
                    features = savedFeatures,
                    hint = sidecar.matting,
                    onStage = { pct, msg -> report(pct, msg, selectedBranch, routedCategory) }
                )
            }
            RemoverRouteBranch.BIREFNET -> {
                runBiRefNetBranch(
                    env = env,
                    threads = threads,
                    birefnetFile = birefnetFile,
                    sourceBitmap = sourceBitmap,
                    hint = sidecar.birefnet,
                    onStage = { pct, msg -> report(pct, msg, selectedBranch, routedCategory) }
                )
            }
            RemoverRouteBranch.U2NETP -> {
                throw IllegalStateException("U²-NetP executes via runU2NetP(), not the 3-graph router.")
            }
        }
        // Drop intermediate feature references immediately after branch completes
        savedFeatures = emptyMap()
        System.gc()

        // -----------------------------------------------------------------
        // STAGE 3: Native-resolution alpha compositing & lossless PNG export
        // -----------------------------------------------------------------
        report(86, "Applying full-resolution alpha matte…", selectedBranch, routedCategory)
        writeTransparentPngFullResolution(
            sourceBitmap = sourceBitmap,
            alphaMap = alphaResult.data,
            alphaW = alphaResult.width,
            alphaH = alphaResult.height,
            outputPngFile = outputPngFile
        )

        val memStats = mem.snapshot()
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        report(100, "Done • ${origWidth}×${origHeight} PNG", selectedBranch, routedCategory)

        return InferenceOutcome(
            outputPngFile = outputPngFile,
            width = origWidth,
            height = origHeight,
            fileSizeBytes = outputPngFile.length(),
            branch = selectedBranch,
            routedCategory = routedCategory,
            routeConfidence = routeConfidence,
            elapsedMs = elapsedMs,
            memoryStats = memStats
        )
    }

    /**
     * Executes the bundled offline U²-NetP salient object segmentation model
     * (`input.1` [1, 3, 320, 320] ImageNet-normalized RGB -> primary sigmoid map `1959` [1, 1, 320, 320])
     * and composites the upsampled alpha matte onto the original full-resolution bitmap.
     */
    fun runU2NetP(
        sourceBitmap: Bitmap,
        outputPngFile: File,
        u2netpFile: File,
        onProgress: (percent: Int, stage: String, branch: RemoverRouteBranch?, category: String?, currentPssMb: Float, peakPssMb: Float) -> Unit
    ): InferenceOutcome {
        val startMs = System.currentTimeMillis()
        val mem = MemoryTracker(context)
        val origWidth = sourceBitmap.width
        val origHeight = sourceBitmap.height
        val branch = RemoverRouteBranch.U2NETP
        val category = "salient_foreground"

        fun report(pct: Int, stage: String) {
            val cur = mem.sample()
            onProgress(pct, stage, branch, category, cur, mem.peakPssMb)
        }

        val env = OrtEnvironment.getEnvironment()
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val u2Hint = SidecarComponentHint(
            inputNames = listOf("input.1"),
            inputWidth = 320,
            inputHeight = 320,
            scale = 1f / 255f,
            mean = floatArrayOf(0.485f, 0.456f, 0.406f),
            std = floatArrayOf(0.229f, 0.224f, 0.225f),
            applySigmoid = false
        )

        report(12, "Loading built-in U²-NetP model…")
        val alphaResult: AlphaMatteResult = createLowMemorySessionOptions(threads).use { opts ->
            env.createSession(u2netpFile.absolutePath, opts).use { session ->
                val inputNode = resolvePrimaryImageInput(session, u2Hint.inputNames)
                val (inW, inH) = resolveInputSpatialSize(inputNode, u2Hint, 320, 320)

                report(28, "Preparing ${inW}×${inH} input tensor…")
                val rgbData = bitmapToNchwFloatArray(
                    bitmap = sourceBitmap,
                    targetW = inW,
                    targetH = inH,
                    hint = u2Hint
                )
                val shape = longArrayOf(1L, 3L, inH.toLong(), inW.toLong())

                OnnxTensor.createTensor(env, FloatBuffer.wrap(rgbData), shape).use { inputTensor ->
                    report(48, "Running U²-NetP segmentation…")
                    session.run(mapOf(inputNode.name to inputTensor)).use { outputs ->
                        report(74, "Refining foreground alpha matte…")
                        extractU2NetPAlphaMatte(outputs)
                    }
                }
            }
        }

        System.gc()
        report(86, "Applying full-resolution alpha matte…")
        writeTransparentPngFullResolution(
            sourceBitmap = sourceBitmap,
            alphaMap = alphaResult.data,
            alphaW = alphaResult.width,
            alphaH = alphaResult.height,
            outputPngFile = outputPngFile
        )

        val memStats = mem.snapshot()
        val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        report(100, "Done • ${origWidth}×${origHeight} PNG")

        return InferenceOutcome(
            outputPngFile = outputPngFile,
            width = origWidth,
            height = origHeight,
            fileSizeBytes = outputPngFile.length(),
            branch = branch,
            routedCategory = category,
            routeConfidence = 1f,
            elapsedMs = elapsedMs,
            memoryStats = memStats
        )
    }

    private fun extractU2NetPAlphaMatte(outputs: OrtSession.Result): AlphaMatteResult {
        // Primary fused U²-NetP side output is `1959` (first output d0, already sigmoid-activated).
        val preferred = outputs.get("1959")
        val target: OnnxTensor = if (preferred.isPresent && preferred.get() is OnnxTensor) {
            preferred.get() as OnnxTensor
        } else {
            outputs.firstNotNullOfOrNull { entry ->
                val t = entry.value as? OnnxTensor ?: return@firstNotNullOfOrNull null
                val s = t.info.shape
                if (s.size == 4 && s[1] == 1L) t else null
            } ?: throw IllegalStateException("U²-NetP model did not emit a valid alpha map.")
        }

        val shape = target.info.shape
        val h = shape[shape.size - 2].toInt().coerceAtLeast(1)
        val w = shape[shape.size - 1].toInt().coerceAtLeast(1)
        val raw = copyTensorToFloatArray(target)
            ?: throw IllegalStateException("Unsupported U²-NetP output tensor type.")

        val pixelCount = w * h
        val alpha = if (raw.size == pixelCount) raw else raw.copyOfRange(0, minOf(raw.size, pixelCount))

        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        for (v in alpha) {
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }

        // Standard U²-Net min-max normalization when meaningful foreground contrast exists;
        // avoids amplifying noise when the frame has no clear foreground object.
        val range = maxV - minV
        if (range.isFinite() && range > 0.25f) {
            val inv = 1f / range
            for (i in alpha.indices) {
                alpha[i] = ((alpha[i] - minV) * inv).coerceIn(0f, 1f)
            }
        } else {
            for (i in alpha.indices) {
                alpha[i] = alpha[i].coerceIn(0f, 1f)
            }
        }
        return AlphaMatteResult(alpha, w, h)
    }

    private data class AlphaMatteResult(
        val data: FloatArray,
        val width: Int,
        val height: Int
    )

    private fun runMattingBranch(
        env: OrtEnvironment,
        threads: Int,
        mattingFile: File,
        sourceBitmap: Bitmap,
        features: Map<String, FeatureTensorSnapshot>,
        hint: SidecarComponentHint,
        onStage: (Int, String) -> Unit
    ): AlphaMatteResult {
        onStage(48, "Loading withoutBG Matting model…")
        val createdTensors = mutableListOf<OnnxTensor>()
        val cachedRgbBySize = hashMapOf<String, FloatArray>()

        try {
            createLowMemorySessionOptions(threads).use { opts ->
                env.createSession(mattingFile.absolutePath, opts).use { session ->
                    onStage(58, "Running fine-detail alpha matting…")
                    val inputFeeds = linkedMapOf<String, OnnxTensor>()
                    val usedFeatures = hashSetOf<String>()

                    for ((inputName, nodeInfo) in session.inputInfo) {
                        val tensorInfo = nodeInfo.info as? TensorInfo ?: continue
                        val shape = tensorInfo.shape

                        // 1. Exact feature match by tensor name
                        val exactFeature = features[inputName]
                        if (exactFeature != null) {
                            val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(exactFeature.data), exactFeature.shape)
                            createdTensors.add(t)
                            inputFeeds[inputName] = t
                            usedFeatures.add(inputName)
                            continue
                        }

                        // 2. RGB image input (4D tensor with 3 channels)
                        val isRgbInput = shape.size == 4 && (shape[1] == 3L ||
                            inputName.lowercase(Locale.US).contains("rgb") ||
                            inputName.lowercase(Locale.US).contains("image") ||
                            inputName.lowercase(Locale.US).contains("depth"))
                        if (isRgbInput) {
                            val h = shape[2].toInt().takeIf { it in 64..2048 } ?: (hint.inputHeight ?: 448)
                            val w = shape[3].toInt().takeIf { it in 64..2048 } ?: (hint.inputWidth ?: 448)
                            val cacheKey = "${w}x${h}"
                            val rgbData = cachedRgbBySize.getOrPut(cacheKey) {
                                // Use ImageNet norm only if input explicitly expects depth/dinov2/imagenet
                                val useImageNet = hint.mean != null && hint.std != null &&
                                    !inputName.equals("rgb_matting", ignoreCase = true)
                                bitmapToNchwFloatArray(
                                    bitmap = sourceBitmap,
                                    targetW = w,
                                    targetH = h,
                                    hint = if (useImageNet) hint else hint.copy(mean = null, std = null)
                                )
                            }
                            val rgbTensor = OnnxTensor.createTensor(
                                env,
                                FloatBuffer.wrap(rgbData),
                                longArrayOf(1L, 3L, h.toLong(), w.toLong())
                            )
                            createdTensors.add(rgbTensor)
                            inputFeeds[inputName] = rgbTensor
                            continue
                        }

                        // 3. Fallback feature match by compatible shape
                        val shapeMatch = features.values.firstOrNull { cand ->
                            cand.name !in usedFeatures &&
                                cand.shape.size == shape.size &&
                                (cand.shape.size < 2 || shape[1] <= 0L || cand.shape[1] == shape[1])
                        }
                        if (shapeMatch != null) {
                            val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(shapeMatch.data), shapeMatch.shape)
                            createdTensors.add(t)
                            inputFeeds[inputName] = t
                            usedFeatures.add(shapeMatch.name)
                            continue
                        }

                        throw IllegalStateException("Missing required matting input tensor: $inputName")
                    }

                    cachedRgbBySize.clear()
                    session.run(inputFeeds).use { outputs ->
                        onStage(76, "Extracting alpha matte…")
                        return extractAlphaMatte(outputs, hint.applySigmoid)
                    }
                }
            }
        } finally {
            createdTensors.forEach { runCatching { it.close() } }
            createdTensors.clear()
        }
    }

    private fun runBiRefNetBranch(
        env: OrtEnvironment,
        threads: Int,
        birefnetFile: File,
        sourceBitmap: Bitmap,
        hint: SidecarComponentHint,
        onStage: (Int, String) -> Unit
    ): AlphaMatteResult {
        onStage(48, "Loading BiRefNet General model…")
        createLowMemorySessionOptions(threads).use { opts ->
            env.createSession(birefnetFile.absolutePath, opts).use { session ->
                onStage(58, "Running BiRefNet segmentation…")
                val inputNode = resolvePrimaryImageInput(session, hint.inputNames)
                val (inW, inH) = resolveInputSpatialSize(inputNode, hint, 1024, 1024)
                val rgbData = bitmapToNchwFloatArray(
                    bitmap = sourceBitmap,
                    targetW = inW,
                    targetH = inH,
                    hint = hint
                )
                val shape = longArrayOf(1L, 3L, inH.toLong(), inW.toLong())
                OnnxTensor.createTensor(env, FloatBuffer.wrap(rgbData), shape).use { inputTensor ->
                    session.run(mapOf(inputNode.name to inputTensor)).use { outputs ->
                        onStage(78, "Extracting segmentation matte…")
                        return extractAlphaMatte(outputs, hint.applySigmoid)
                    }
                }
            }
        }
    }

    private fun createLowMemorySessionOptions(threads: Int): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }
    }

    private fun resolvePrimaryImageInput(
        session: OrtSession,
        preferredNames: List<String>
    ): NodeInfo {
        val entries = session.inputInfo
        for (pref in preferredNames) {
            entries[pref]?.let { return it }
        }
        return entries.values.firstOrNull { node ->
            val info = node.info as? TensorInfo
            info != null && info.shape.size == 4 && (info.shape[1] == 3L || info.shape[1] <= 0L)
        } ?: entries.values.first()
    }

    private fun resolveInputSpatialSize(
        nodeInfo: NodeInfo,
        hint: SidecarComponentHint,
        fallbackW: Int,
        fallbackH: Int
    ): Pair<Int, Int> {
        val shape = (nodeInfo.info as? TensorInfo)?.shape
        val modelH = shape?.getOrNull(2)?.toInt()?.takeIf { it in 64..2048 }
        val modelW = shape?.getOrNull(3)?.toInt()?.takeIf { it in 64..2048 }
        val w = modelW ?: hint.inputWidth ?: fallbackW
        val h = modelH ?: hint.inputHeight ?: fallbackH
        return w to h
    }

    private fun extractRouteLogits(outputs: OrtSession.Result): Pair<FloatArray?, List<String>> {
        val names = mutableListOf<String>()
        var logits: FloatArray? = null

        for (entry in outputs) {
            val name = entry.key
            names.add(name)
            val tensor = entry.value as? OnnxTensor ?: continue
            val shape = tensor.info.shape
            val isRoute = isRouteLogitsName(name) ||
                (logits == null && shape.size == 2 && shape[1] in 2L..32L) ||
                (logits == null && shape.size == 1 && shape[0] in 2L..32L)
            if (isRoute && logits == null) {
                logits = copyTensorToFloatArray(tensor)
            }
        }
        return logits to names
    }

    private fun isRouteLogitsName(name: String): Boolean {
        val n = name.lowercase(Locale.US)
        return n.contains("route") || n.contains("logit") || n.contains("router")
    }

    private fun extractAlphaMatte(
        outputs: OrtSession.Result,
        explicitSigmoid: Boolean?
    ): AlphaMatteResult {
        var bestName = ""
        var bestTensor: OnnxTensor? = null
        var bestScore = -1

        for (entry in outputs) {
            val name = entry.key
            val tensor = entry.value as? OnnxTensor ?: continue
            val shape = tensor.info.shape
            if (shape.size < 2) continue
            val lower = name.lowercase(Locale.US)
            val score = when {
                lower.contains("alpha") -> 100
                lower.contains("matte") -> 95
                lower.contains("mask") -> 90
                lower.contains("output") -> 80
                else -> 50
            } + (if (shape.size == 4 && shape[1] == 1L) 20 else 0)
            // Prefer the last/highest-resolution output when tied (common in BiRefNet side-outputs)
            if (score >= bestScore) {
                bestScore = score
                bestName = name
                bestTensor = tensor
            }
        }

        val target = bestTensor ?: throw IllegalStateException("Model did not emit an alpha matte tensor.")
        val shape = target.info.shape
        val h = shape[shape.size - 2].toInt().coerceAtLeast(1)
        val w = shape[shape.size - 1].toInt().coerceAtLeast(1)
        val raw = copyTensorToFloatArray(target)
            ?: throw IllegalStateException("Unsupported alpha tensor element type for '$bestName'.")

        val pixelCount = w * h
        val alpha = if (raw.size == pixelCount) raw else raw.copyOfRange(0, minOf(raw.size, pixelCount))

        // Determine if sigmoid is needed (honor sidecar flag; otherwise check numeric bounds)
        val needsSigmoid = explicitSigmoid ?: run {
            var minV = Float.POSITIVE_INFINITY
            var maxV = Float.NEGATIVE_INFINITY
            val step = (alpha.size / 4096).coerceAtLeast(1)
            var i = 0
            while (i < alpha.size) {
                val v = alpha[i]
                if (v < minV) minV = v
                if (v > maxV) maxV = v
                i += step
            }
            minV < -0.05f || maxV > 1.05f
        }

        if (needsSigmoid) {
            for (i in alpha.indices) {
                val x = alpha[i].coerceIn(-20f, 20f)
                alpha[i] = 1f / (1f + exp(-x))
            }
        } else {
            for (i in alpha.indices) {
                alpha[i] = alpha[i].coerceIn(0f, 1f)
            }
        }
        return AlphaMatteResult(alpha, w, h)
    }

    private fun copyTensorToFloatArray(tensor: OnnxTensor): FloatArray? {
        return runCatching {
            val fb = tensor.floatBuffer
            if (fb != null) {
                val dup = fb.duplicate()
                dup.rewind()
                val arr = FloatArray(dup.remaining())
                dup.get(arr)
                arr
            } else null
        }.getOrNull()
    }

    private fun bitmapToNchwFloatArray(
        bitmap: Bitmap,
        targetW: Int,
        targetH: Int,
        hint: SidecarComponentHint
    ): FloatArray {
        val letterbox = hint.resizeMode?.lowercase(Locale.US)?.contains("letterbox") == true
        val resized = if (bitmap.width == targetW && bitmap.height == targetH) {
            bitmap
        } else if (letterbox) {
            val canvasBmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val scale = minOf(targetW.toFloat() / bitmap.width, targetH.toFloat() / bitmap.height)
            val drawW = bitmap.width * scale
            val drawH = bitmap.height * scale
            val left = (targetW - drawW) * 0.5f
            val top = (targetH - drawH) * 0.5f
            val c = Canvas(canvasBmp)
            c.drawBitmap(
                bitmap,
                null,
                android.graphics.RectF(left, top, left + drawW, top + drawH),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
            canvasBmp
        } else {
            // Official square-stretch bilinear resizing (matching withoutBG Open Weights spec)
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        }

        val pixels = IntArray(targetW * targetH)
        resized.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
        if (resized !== bitmap) resized.recycle()

        val plane = targetW * targetH
        val out = FloatArray(3 * plane)
        val scale = hint.scale ?: (1f / 255f)
        val mean = hint.mean
        val std = hint.std

        if (mean != null && std != null) {
            val mr = mean[0]; val mg = mean[1]; val mb = mean[2]
            val sr = 1f / std[0]; val sg = 1f / std[1]; val sb = 1f / std[2]
            for (i in 0 until plane) {
                val p = pixels[i]
                val r = ((p shr 16) and 0xFF) * scale
                val g = ((p shr 8) and 0xFF) * scale
                val b = (p and 0xFF) * scale
                out[i] = (r - mr) * sr
                out[plane + i] = (g - mg) * sg
                out[2 * plane + i] = (b - mb) * sb
            }
        } else {
            for (i in 0 until plane) {
                val p = pixels[i]
                out[i] = ((p shr 16) and 0xFF) * scale
                out[plane + i] = ((p shr 8) and 0xFF) * scale
                out[2 * plane + i] = (p and 0xFF) * scale
            }
        }
        return out
    }

    /**
     * Bilinearly upsamples the alpha map row-by-row onto the original full-resolution bitmap
     * and writes a lossless transparent RGBA PNG (zero arbitrary downscaling).
     */
    private fun writeTransparentPngFullResolution(
        sourceBitmap: Bitmap,
        alphaMap: FloatArray,
        alphaW: Int,
        alphaH: Int,
        outputPngFile: File
    ) {
        val outW = sourceBitmap.width
        val outH = sourceBitmap.height
        val resultBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        resultBmp.setHasAlpha(true)

        val rowPixels = IntArray(outW)
        val scaleX = if (outW > 1) (alphaW - 1).toFloat() / (outW - 1) else 0f
        val scaleY = if (outH > 1) (alphaH - 1).toFloat() / (outH - 1) else 0f

        for (y in 0 until outH) {
            sourceBitmap.getPixels(rowPixels, 0, outW, 0, y, outW, 1)
            val srcY = y * scaleY
            val y0 = floor(srcY).toInt().coerceIn(0, alphaH - 1)
            val y1 = (y0 + 1).coerceAtMost(alphaH - 1)
            val fy = srcY - y0
            val row0Offset = y0 * alphaW
            val row1Offset = y1 * alphaW

            for (x in 0 until outW) {
                val srcX = x * scaleX
                val x0 = floor(srcX).toInt().coerceIn(0, alphaW - 1)
                val x1 = (x0 + 1).coerceAtMost(alphaW - 1)
                val fx = srcX - x0

                val v00 = alphaMap[row0Offset + x0]
                val v10 = alphaMap[row0Offset + x1]
                val v01 = alphaMap[row1Offset + x0]
                val v11 = alphaMap[row1Offset + x1]

                val top = v00 + (v10 - v00) * fx
                val bot = v01 + (v11 - v01) * fx
                val aFloat = (top + (bot - top) * fy).coerceIn(0f, 1f)
                val aInt = (aFloat * 255f + 0.5f).toInt().coerceIn(0, 255)

                rowPixels[x] = (aInt shl 24) or (rowPixels[x] and 0x00FFFFFF)
            }
            resultBmp.setPixels(rowPixels, 0, outW, 0, y, outW, 1)
        }

        val tmpFile = File(outputPngFile.parentFile, "${outputPngFile.name}.tmp")
        try {
            FileOutputStream(tmpFile).use { out ->
                resultBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (outputPngFile.exists()) outputPngFile.delete()
            if (!tmpFile.renameTo(outputPngFile)) {
                tmpFile.copyTo(outputPngFile, overwrite = true)
                tmpFile.delete()
            }
        } finally {
            resultBmp.recycle()
        }
    }

    private fun softmax(logits: FloatArray): FloatArray {
        var maxV = Float.NEGATIVE_INFINITY
        for (v in logits) if (v > maxV) maxV = v
        val exps = FloatArray(logits.size)
        var sum = 0.0
        for (i in logits.indices) {
            val e = exp((logits[i] - maxV).toDouble())
            exps[i] = e.toFloat()
            sum += e
        }
        val inv = if (sum > 0.0) (1.0 / sum).toFloat() else 0f
        for (i in exps.indices) exps[i] *= inv
        return exps
    }

    companion object {
        /**
         * Decodes a user-selected photo at native resolution with EXIF orientation applied,
         * guaranteed CPU-readable ARGB_8888.
         */
        fun decodePhotoFullResolution(context: Context, uri: Uri): Bitmap? {
            val raw = context.contentResolver.openInputStream(uri)?.use { stream ->
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                BitmapFactory.decodeStream(stream, null, opts)
            } ?: return null

            val orientation = runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                }
            }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                else -> return AndroidPlatformCompat.ensureSoftwareBitmap(raw)
            }

            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (rotated !== raw) raw.recycle()
            return AndroidPlatformCompat.ensureSoftwareBitmap(rotated)
        }

        /**
         * Extracts ONLY the single requested frame at [timestampMs] at native video resolution.
         */
        fun extractVideoFrameAt(context: Context, uri: Uri, timestampMs: Long): Bitmap? {
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(context, uri)
                val timeUs = (timestampMs.coerceAtLeast(0L)) * 1000L
                val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                frame?.let { AndroidPlatformCompat.ensureSoftwareBitmap(it) }
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }

        /**
         * Saves a transparent PNG file directly to the Android Gallery (`Pictures/S5 Editor/Remover`).
         */
        fun savePngToGallery(context: Context, sourcePng: File, displayName: String): Uri? {
            val safeName = if (displayName.endsWith(".png", ignoreCase = true)) displayName
            else "$displayName.png"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (AndroidPlatformCompat.supportsScopedMediaStore) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, RemoverSpec.GALLERY_RELATIVE_PATH)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    sourcePng.inputStream().use { input -> input.copyTo(out) }
                }
                if (AndroidPlatformCompat.supportsScopedMediaStore) {
                    val done = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, done, null, null)
                }
                uri
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                null
            }
        }
    }
}
