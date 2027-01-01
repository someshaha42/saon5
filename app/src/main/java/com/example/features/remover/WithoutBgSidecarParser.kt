package com.example.features.remover

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.util.Locale

data class SidecarComponentHint(
    val inputNames: List<String> = emptyList(),
    val outputNames: List<String> = emptyList(),
    val inputWidth: Int? = null,
    val inputHeight: Int? = null,
    val resizeMode: String? = null,
    val interpolation: String? = null,
    val mean: FloatArray? = null,
    val std: FloatArray? = null,
    val scale: Float? = null,
    val applySigmoid: Boolean? = null
)

data class SidecarRoleHints(
    val backbone: SidecarComponentHint? = null,
    val matting: SidecarComponentHint? = null,
    val birefnet: SidecarComponentHint? = null
)

data class RouterCategoryRule(
    val index: Int,
    val name: String,
    val branch: RemoverRouteBranch
)

data class ParsedSidecarConfig(
    val version: String,
    val rawSummary: String,
    val backbone: SidecarComponentHint,
    val matting: SidecarComponentHint,
    val birefnet: SidecarComponentHint,
    val routerCategories: List<RouterCategoryRule>,
    val routeThreshold: Float?,
    val maxOutputDimension: Int
) {
    fun toRoleHints(): SidecarRoleHints = SidecarRoleHints(
        backbone = backbone.takeIf { it.inputNames.isNotEmpty() || it.outputNames.isNotEmpty() },
        matting = matting.takeIf { it.inputNames.isNotEmpty() || it.outputNames.isNotEmpty() },
        birefnet = birefnet.takeIf { it.inputNames.isNotEmpty() || it.outputNames.isNotEmpty() }
    )

    fun resolveBranchForIndex(index: Int): Pair<RemoverRouteBranch, String> {
        val rule = routerCategories.firstOrNull { it.index == index }
        if (rule != null) return rule.branch to rule.name
        // Default official 6-class routing fallback if sidecar didn't list explicit index
        return when (index) {
            0 -> RemoverRouteBranch.MATTING to "fine_hair_portrait"
            1 -> RemoverRouteBranch.MATTING to "fur_soft_edges"
            2 -> RemoverRouteBranch.MATTING to "transparent_glass_smoke"
            3 -> RemoverRouteBranch.BIREFNET to "hard_opaque_object"
            4 -> RemoverRouteBranch.BIREFNET to "flat_scene_product"
            5 -> RemoverRouteBranch.BIREFNET to "vehicle_architecture"
            else -> RemoverRouteBranch.MATTING to "class_$index"
        }
    }
}

data class ParsedVersionConfig(
    val version: String,
    val summary: String
)

/**
 * Parses official withoutBG Open Weights v4 sidecar JSON (`withoutbg-open-weights.onnx.json`),
 * version config (`config.json`), and classifies text files strictly by content.
 */
object WithoutBgSidecarParser {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun tryParseJsonObject(text: String): JsonObject? {
        val trimmed = text.trimStart('\uFEFF').trim()
        if (!trimmed.startsWith("{")) return null
        return runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }

    /**
     * Returns true if the JSON object is the official pipeline sidecar metadata
     * (containing tensor specs, router categories, preprocessing, or component definitions).
     */
    fun isSidecarMetadataJson(obj: JsonObject): Boolean {
        val keys = obj.keys.map { it.lowercase(Locale.US) }.toSet()
        val strongSignals = setOf(
            "router_categories", "router", "routing", "routes",
            "backbone", "matting", "birefnet", "preprocessing",
            "input_size", "resize_mode", "normalization", "components",
            "models", "outputs", "inputs", "tensor_names", "graph",
            "pipeline", "files", "sha256", "branches"
        )
        val hits = keys.count { it in strongSignals }
        if (hits >= 2) return true
        val rawLower = obj.toString().lowercase(Locale.US)
        return (rawLower.contains("router") && (rawLower.contains("birefnet") || rawLower.contains("matting"))) ||
            (rawLower.contains("route_logits") || rawLower.contains("rgb_matting")) ||
            (rawLower.contains("birefnet") && rawLower.contains("input_size"))
    }

    /**
     * Returns true if the JSON object is the official version configuration (`config.json`).
     */
    fun isVersionConfigJson(obj: JsonObject): Boolean {
        if (isSidecarMetadataJson(obj)) return false
        val keys = obj.keys.map { it.lowercase(Locale.US) }.toSet()
        val configSignals = setOf(
            "version", "model_version", "bundle_version", "open_weights_version",
            "model_type", "architectures", "task", "pipeline_tag", "library_name",
            "withoutbg_version", "format_version", "schema_version", "name",
            "release", "tag", "repository", "model_id", "framework"
        )
        if (keys.any { it in configSignals }) return true
        val rawLower = obj.toString().lowercase(Locale.US)
        return rawLower.contains("10.12.4") || rawLower.contains("withoutbg") || rawLower.contains("onnx")
    }

    /**
     * Returns true if the UTF-8 text is the Third-party Notices document.
     */
    fun isThirdPartyNoticesText(text: String): Boolean {
        val sample = text.trimStart('\uFEFF').take(32_768).lowercase(Locale.US)
        if (sample.length < 40) return false
        if (sample.startsWith("{") && tryParseJsonObject(text) != null) return false
        val hits = listOf(
            "third-party", "third party", "notice", "license",
            "apache license", "mit license", "copyright", "permission is hereby granted",
            "birefnet", "depth anything", "dinov3", "convnext", "onnx"
        ).count { sample.contains(it) }
        return hits >= 2
    }

    fun parseVersionConfig(file: File): ParsedVersionConfig? {
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val obj = tryParseJsonObject(text) ?: return null
        return parseVersionConfig(obj)
    }

    fun parseVersionConfig(obj: JsonObject): ParsedVersionConfig {
        val version = findFirstString(
            obj,
            listOf("version", "model_version", "bundle_version", "open_weights_version", "withoutbg_version", "tag", "release")
        ) ?: if (obj.toString().contains("10.12.4")) RemoverSpec.EXPECTED_VERSION else "Unknown"
        val modelType = findFirstString(obj, listOf("model_type", "name", "model_id", "task", "pipeline_tag"))
        val summary = buildString {
            append("v$version")
            if (!modelType.isNullOrBlank()) append(" • $modelType")
        }
        return ParsedVersionConfig(version = version, summary = summary)
    }

    fun parseSidecarFile(sidecarFile: File?, configFile: File?): ParsedSidecarConfig {
        val sidecarObj = sidecarFile?.takeIf { it.exists() }
            ?.let { runCatching { tryParseJsonObject(it.readText(Charsets.UTF_8)) }.getOrNull() }
        val configVersion = configFile?.takeIf { it.exists() }
            ?.let { parseVersionConfig(it)?.version }

        if (sidecarObj == null) {
            return defaultSidecarConfig(configVersion ?: RemoverSpec.EXPECTED_VERSION)
        }
        return parseSidecarObject(sidecarObj, configVersion)
    }

    fun parseSidecarObject(obj: JsonObject, configVersion: String? = null): ParsedSidecarConfig {
        val version = findFirstString(
            obj,
            listOf("version", "model_version", "bundle_version", "schema_version", "format_version")
        ) ?: configVersion ?: RemoverSpec.EXPECTED_VERSION

        val modelsNode = obj["models"] as? JsonObject
            ?: obj["components"] as? JsonObject
            ?: obj["branches"] as? JsonObject
            ?: obj["graphs"] as? JsonObject
            ?: obj["files"] as? JsonObject

        val sharedPreproc = obj["preprocessing"] as? JsonObject

        val backboneObj = findSubObject(obj, modelsNode, listOf("backbone", "router", "shared_backbone", "encoder"))
        val mattingObj = findSubObject(obj, modelsNode, listOf("matting", "withoutbg", "alpha_matting", "primary", "main"))
        val birefnetObj = findSubObject(obj, modelsNode, listOf("birefnet", "birefnet_general", "segmentation", "opaque"))

        val defaultBackbone = SidecarComponentHint(
            inputNames = listOf("rgb_matting"),
            outputNames = listOf("route_logits", "f0", "f1", "f2", "f3"),
            inputWidth = 448,
            inputHeight = 448,
            resizeMode = "stretch",
            interpolation = "bilinear",
            mean = null,
            std = null,
            scale = 1f / 255f,
            applySigmoid = false
        )
        val defaultMatting = SidecarComponentHint(
            inputNames = emptyList(),
            outputNames = emptyList(),
            inputWidth = 448,
            inputHeight = 448,
            resizeMode = "stretch",
            interpolation = "bilinear",
            mean = null,
            std = null,
            scale = 1f / 255f,
            applySigmoid = null
        )
        val defaultBiRefNet = SidecarComponentHint(
            inputNames = emptyList(),
            outputNames = emptyList(),
            inputWidth = 1024,
            inputHeight = 1024,
            resizeMode = "stretch",
            interpolation = "bilinear",
            mean = floatArrayOf(0.485f, 0.456f, 0.406f),
            std = floatArrayOf(0.229f, 0.224f, 0.225f),
            scale = 1f / 255f,
            applySigmoid = null
        )

        val backboneHint = mergeHint(parseComponentHint(backboneObj, sharedPreproc, obj), defaultBackbone)
        val mattingHint = mergeHint(parseComponentHint(mattingObj, sharedPreproc, obj), defaultMatting)
        val birefnetHint = mergeHint(parseComponentHint(birefnetObj, sharedPreproc, null), defaultBiRefNet)

        val routerCategories = parseRouterCategories(obj)
        val routeThreshold = findFirstFloat(
            findSubObject(obj, null, listOf("router", "routing")) ?: obj,
            listOf("threshold", "route_threshold", "confidence_threshold", "birefnet_threshold")
        )
        val maxOutputDim = findFirstInt(obj, listOf("max_output_size", "max_resolution", "max_size", "max_dim")) ?: 4096

        val rawSummary = buildString {
            append("v$version")
            if (routerCategories.isNotEmpty()) append(" • ${routerCategories.size} router categories")
            backboneHint.inputWidth?.let { append(" • backbone ${it}px") }
            birefnetHint.inputWidth?.let { append(" • birefnet ${it}px") }
        }

        return ParsedSidecarConfig(
            version = version,
            rawSummary = rawSummary,
            backbone = backboneHint,
            matting = mattingHint,
            birefnet = birefnetHint,
            routerCategories = routerCategories,
            routeThreshold = routeThreshold,
            maxOutputDimension = maxOutputDim.coerceIn(1024, 8192)
        )
    }

    private fun defaultSidecarConfig(version: String): ParsedSidecarConfig = ParsedSidecarConfig(
        version = version,
        rawSummary = "v$version • default spec",
        backbone = SidecarComponentHint(
            inputNames = listOf("rgb_matting"),
            outputNames = listOf("route_logits", "f0", "f1", "f2", "f3"),
            inputWidth = 448,
            inputHeight = 448,
            resizeMode = "stretch",
            interpolation = "bilinear",
            scale = 1f / 255f
        ),
        matting = SidecarComponentHint(
            inputWidth = 448,
            inputHeight = 448,
            resizeMode = "stretch",
            interpolation = "bilinear",
            scale = 1f / 255f
        ),
        birefnet = SidecarComponentHint(
            inputWidth = 1024,
            inputHeight = 1024,
            resizeMode = "stretch",
            interpolation = "bilinear",
            mean = floatArrayOf(0.485f, 0.456f, 0.406f),
            std = floatArrayOf(0.229f, 0.224f, 0.225f),
            scale = 1f / 255f
        ),
        routerCategories = emptyList(),
        routeThreshold = null,
        maxOutputDimension = 4096
    )

    private fun findSubObject(
        root: JsonObject,
        nested: JsonObject?,
        candidateKeys: List<String>
    ): JsonObject? {
        for (source in listOfNotNull(nested, root)) {
            for (candidate in candidateKeys) {
                source.entries.firstOrNull { (k, v) ->
                    v is JsonObject && (k.equals(candidate, ignoreCase = true) || k.lowercase(Locale.US).contains(candidate))
                }?.value?.let { return it as JsonObject }
            }
        }
        return null
    }

    private fun parseComponentHint(
        node: JsonObject?,
        sharedPreproc: JsonObject?,
        root: JsonObject?
    ): SidecarComponentHint {
        if (node == null && sharedPreproc == null) return SidecarComponentHint()
        val preproc = (node?.get("preprocessing") as? JsonObject) ?: sharedPreproc
        val norm = (preproc?.get("normalization") as? JsonObject)
            ?: (node?.get("normalization") as? JsonObject)

        val inputNames = extractStringList(node, listOf("inputs", "input_names", "input_name", "input"))
        val outputNames = extractStringList(node, listOf("outputs", "output_names", "output_name", "output"))

        val (sizeW, sizeH) = extractSizePair(node ?: preproc ?: root)
        val resizeMode = findFirstString(node, listOf("resize_mode", "resize", "fit"))
            ?: findFirstString(preproc, listOf("resize_mode", "resize", "fit"))
        val interp = findFirstString(node, listOf("interpolation", "resample"))
            ?: findFirstString(preproc, listOf("interpolation", "resample"))

        val mean = extractFloatArray(norm ?: preproc ?: node, listOf("mean", "normalize_mean", "rgb_mean"))
        val std = extractFloatArray(norm ?: preproc ?: node, listOf("std", "normalize_std", "rgb_std"))
        val scale = findFirstFloat(norm ?: preproc ?: node, listOf("scale", "pixel_scale"))
        val applySigmoid = findFirstBoolean(node, listOf("apply_sigmoid", "sigmoid", "needs_sigmoid"))

        return SidecarComponentHint(
            inputNames = inputNames,
            outputNames = outputNames,
            inputWidth = sizeW,
            inputHeight = sizeH,
            resizeMode = resizeMode,
            interpolation = interp,
            mean = mean,
            std = std,
            scale = scale,
            applySigmoid = applySigmoid
        )
    }

    private fun mergeHint(parsed: SidecarComponentHint, fallback: SidecarComponentHint): SidecarComponentHint {
        return SidecarComponentHint(
            inputNames = parsed.inputNames.ifEmpty { fallback.inputNames },
            outputNames = parsed.outputNames.ifEmpty { fallback.outputNames },
            inputWidth = parsed.inputWidth ?: fallback.inputWidth,
            inputHeight = parsed.inputHeight ?: fallback.inputHeight,
            resizeMode = parsed.resizeMode ?: fallback.resizeMode,
            interpolation = parsed.interpolation ?: fallback.interpolation,
            mean = parsed.mean ?: fallback.mean,
            std = parsed.std ?: fallback.std,
            scale = parsed.scale ?: fallback.scale,
            applySigmoid = parsed.applySigmoid ?: fallback.applySigmoid
        )
    }

    private fun parseRouterCategories(root: JsonObject): List<RouterCategoryRule> {
        val routerObj = findSubObject(root, null, listOf("router", "routing"))
        val candidates = listOfNotNull(
            root["router_categories"],
            root["categories"],
            root["routes"],
            routerObj?.get("categories"),
            routerObj?.get("routes"),
            routerObj?.get("classes"),
            routerObj?.get("labels")
        )
        val rawElem = candidates.firstOrNull() ?: return emptyList()
        val rules = mutableListOf<RouterCategoryRule>()

        when (rawElem) {
            is JsonArray -> {
                rawElem.forEachIndexed { idx, el ->
                    when (el) {
                        is JsonPrimitive -> {
                            val name = el.contentOrNull ?: return@forEachIndexed
                            rules.add(RouterCategoryRule(idx, name, inferBranchFromCategory(name)))
                        }
                        is JsonObject -> {
                            val index = findFirstInt(el, listOf("index", "id", "class_id")) ?: idx
                            val name = findFirstString(el, listOf("name", "label", "category")) ?: "class_$index"
                            val explicitBranch = findFirstString(el, listOf("branch", "model", "route", "target"))
                            val branch = if (!explicitBranch.isNullOrBlank()) {
                                inferBranchFromTarget(explicitBranch, name)
                            } else {
                                inferBranchFromCategory(name)
                            }
                            rules.add(RouterCategoryRule(index, name, branch))
                        }
                        else -> Unit
                    }
                }
            }
            is JsonObject -> {
                var autoIdx = 0
                for ((k, v) in rawElem.entries) {
                    val parsedIdx = k.toIntOrNull()
                    if (parsedIdx != null && v is JsonPrimitive) {
                        val name = v.contentOrNull ?: k
                        rules.add(RouterCategoryRule(parsedIdx, name, inferBranchFromCategory(name)))
                    } else if (v is JsonPrimitive) {
                        val target = v.contentOrNull ?: ""
                        rules.add(RouterCategoryRule(autoIdx++, k, inferBranchFromTarget(target, k)))
                    } else if (v is JsonObject) {
                        val idx = findFirstInt(v, listOf("index", "id", "class_id")) ?: autoIdx
                        val name = findFirstString(v, listOf("name", "label", "category")) ?: k
                        val target = findFirstString(v, listOf("branch", "model", "route", "target")) ?: ""
                        rules.add(
                            RouterCategoryRule(
                                index = idx,
                                name = name,
                                branch = if (target.isNotBlank()) inferBranchFromTarget(target, name)
                                else inferBranchFromCategory(name)
                            )
                        )
                        autoIdx++
                    }
                }
            }
            else -> Unit
        }

        // Also check explicit "birefnet_categories" / "matting_categories" arrays if present
        val birefnetCats = extractStringList(routerObj ?: root, listOf("birefnet_categories", "birefnet_classes"))
            .map { it.lowercase(Locale.US) }.toSet()
        val mattingCats = extractStringList(routerObj ?: root, listOf("matting_categories", "matting_classes"))
            .map { it.lowercase(Locale.US) }.toSet()

        return if (birefnetCats.isNotEmpty() || mattingCats.isNotEmpty()) {
            rules.map { r ->
                val lower = r.name.lowercase(Locale.US)
                when {
                    lower in birefnetCats -> r.copy(branch = RemoverRouteBranch.BIREFNET)
                    lower in mattingCats -> r.copy(branch = RemoverRouteBranch.MATTING)
                    else -> r
                }
            }
        } else rules
    }

    private fun inferBranchFromTarget(target: String, fallbackName: String): RemoverRouteBranch {
        val t = target.lowercase(Locale.US)
        return when {
            t.contains("birefnet") || t.contains("seg") || t.contains("opaque") -> RemoverRouteBranch.BIREFNET
            t.contains("matting") || t.contains("withoutbg") || t.contains("alpha") -> RemoverRouteBranch.MATTING
            else -> inferBranchFromCategory(fallbackName)
        }
    }

    private fun inferBranchFromCategory(categoryName: String): RemoverRouteBranch {
        val c = categoryName.lowercase(Locale.US)
        val birefnetKeywords = listOf(
            "opaque", "hard", "flat", "vehicle", "car", "truck", "bike", "motorcycle",
            "product", "graphic", "logo", "icon", "box", "building", "furniture",
            "electronics", "rigid", "solid", "birefnet", "scene", "object"
        )
        val mattingKeywords = listOf(
            "hair", "fur", "soft", "fine", "strand", "feather", "glass", "transparent",
            "translucent", "smoke", "veil", "net", "mesh", "tree", "foliage", "portrait",
            "person", "human", "animal", "pet", "cat", "dog", "matting", "alpha"
        )
        return when {
            mattingKeywords.any { c.contains(it) } -> RemoverRouteBranch.MATTING
            birefnetKeywords.any { c.contains(it) } -> RemoverRouteBranch.BIREFNET
            else -> RemoverRouteBranch.MATTING
        }
    }

    private fun extractSizePair(obj: JsonObject?): Pair<Int?, Int?> {
        if (obj == null) return null to null
        val keys = listOf("input_size", "size", "resolution", "image_size", "spatial_size")
        for (k in keys) {
            val el = obj[k] ?: continue
            when (el) {
                is JsonPrimitive -> {
                    val v = el.intOrNull
                    if (v != null && v in 64..4096) return v to v
                }
                is JsonArray -> {
                    if (el.size >= 2) {
                        val a = (el[0] as? JsonPrimitive)?.intOrNull
                        val b = (el[1] as? JsonPrimitive)?.intOrNull
                        if (a != null && b != null && a in 64..4096 && b in 64..4096) {
                            return a to b
                        }
                    } else if (el.size == 1) {
                        val a = (el[0] as? JsonPrimitive)?.intOrNull
                        if (a != null && a in 64..4096) return a to a
                    }
                }
                is JsonObject -> {
                    val w = findFirstInt(el, listOf("width", "w"))
                    val h = findFirstInt(el, listOf("height", "h"))
                    if (w != null && h != null) return w to h
                }
                else -> Unit
            }
        }
        val w = findFirstInt(obj, listOf("input_width", "width"))
        val h = findFirstInt(obj, listOf("input_height", "height"))
        return w to h
    }

    private fun extractStringList(obj: JsonObject?, keys: List<String>): List<String> {
        if (obj == null) return emptyList()
        for (k in keys) {
            val el = obj[k] ?: continue
            when (el) {
                is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }?.let { return listOf(it) }
                is JsonArray -> {
                    val items = el.mapNotNull { item ->
                        when (item) {
                            is JsonPrimitive -> item.contentOrNull?.takeIf { it.isNotBlank() }
                            is JsonObject -> findFirstString(item, listOf("name", "tensor"))
                            else -> null
                        }
                    }
                    if (items.isNotEmpty()) return items
                }
                is JsonObject -> {
                    val names = el.keys.filter { it.isNotBlank() }
                    if (names.isNotEmpty()) return names
                }
                else -> Unit
            }
        }
        return emptyList()
    }

    private fun extractFloatArray(obj: JsonObject?, keys: List<String>): FloatArray? {
        if (obj == null) return null
        for (k in keys) {
            val arr = obj[k] as? JsonArray ?: continue
            val values = arr.mapNotNull { (it as? JsonPrimitive)?.floatOrNull }
            if (values.size == 3) return values.toFloatArray()
        }
        return null
    }

    private fun findFirstString(obj: JsonObject?, keys: List<String>): String? {
        if (obj == null) return null
        for (k in keys) {
            val el = obj.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }?.value
            if (el is JsonPrimitive) {
                val c = el.contentOrNull
                if (!c.isNullOrBlank()) return c
            }
        }
        return null
    }

    private fun findFirstInt(obj: JsonObject?, keys: List<String>): Int? {
        if (obj == null) return null
        for (k in keys) {
            val el = obj.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }?.value
            if (el is JsonPrimitive) el.intOrNull?.let { return it }
        }
        return null
    }

    private fun findFirstFloat(obj: JsonObject?, keys: List<String>): Float? {
        if (obj == null) return null
        for (k in keys) {
            val el = obj.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }?.value
            if (el is JsonPrimitive) el.floatOrNull?.let { return it }
        }
        return null
    }

    private fun findFirstBoolean(obj: JsonObject?, keys: List<String>): Boolean? {
        if (obj == null) return null
        for (k in keys) {
            val el = obj.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }?.value
            if (el is JsonPrimitive) el.booleanOrNull?.let { return it }
        }
        return null
    }
}
