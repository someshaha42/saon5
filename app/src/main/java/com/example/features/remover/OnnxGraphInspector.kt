package com.example.features.remover

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale

/**
 * Pure-Kotlin streaming ONNX protobuf wire-format inspector.
 *
 * Reads ModelProto -> GraphProto tensor interfaces, opsets, metadata_props, and
 * node op_type summaries directly from disk while skipping heavy initializer/raw_data
 * payloads. Uses <2 MB RAM even on 1 GB+ ONNX models, and works regardless of file
 * extension (`.onnx`, `.bin`, or extensionless).
 */
object OnnxGraphInspector {

    data class TensorDim(val numericValue: Long?, val symbolicParam: String?) {
        fun format(): String = when {
            numericValue != null && numericValue > 0 -> numericValue.toString()
            !symbolicParam.isNullOrBlank() -> symbolicParam
            else -> "?"
        }
    }

    data class TensorInterface(
        val name: String,
        val elemType: Int,
        val dims: List<TensorDim>
    ) {
        val rank: Int get() = dims.size
        val spatialHint: Int?
            get() = if (dims.size >= 4) {
                val h = dims[dims.size - 2].numericValue
                val w = dims[dims.size - 1].numericValue
                when {
                    h != null && h > 0 && w != null && w > 0 -> maxOf(h, w).toInt()
                    h != null && h > 0 -> h.toInt()
                    w != null && w > 0 -> w.toInt()
                    else -> null
                }
            } else null

        val channels: Long?
            get() = if (dims.size == 4) dims[1].numericValue else null

        fun formatSummary(): String {
            val shapeStr = dims.joinToString("x") { it.format() }
            return "$name[$shapeStr]"
        }
    }

    data class OnnxGraphSummary(
        val irVersion: Long,
        val producerName: String,
        val producerVersion: String,
        val domain: String,
        val modelVersion: Long,
        val docString: String,
        val graphName: String,
        val inputs: List<TensorInterface>,
        val outputs: List<TensorInterface>,
        val nodeCount: Int,
        val opTypes: Map<String, Int>,
        val metadataProps: Map<String, String>,
        val initializerNames: Set<String>,
        val externalDataLocations: Set<String> = emptySet()
    ) {
        /** Inputs that are actual runtime inputs (excludes legacy initializers listed in graph.input). */
        val runtimeInputs: List<TensorInterface>
            get() = if (initializerNames.isEmpty()) inputs
            else inputs.filter { it.name !in initializerNames }

        fun shortSignature(): String {
            val ins = runtimeInputs.take(3).joinToString(", ") { it.formatSummary() }
            val outs = outputs.take(3).joinToString(", ") { it.formatSummary() }
            val extraIn = if (runtimeInputs.size > 3) " +${runtimeInputs.size - 3}" else ""
            val extraOut = if (outputs.size > 3) " +${outputs.size - 3}" else ""
            return "in($ins$extraIn) -> out($outs$extraOut)"
        }
    }

    sealed class OnnxRoleClassification {
        data class Recognized(val role: RemoverComponentRole, val reason: String) : OnnxRoleClassification()
        data class IgnoredOptional(val reason: String) : OnnxRoleClassification()
        data class Unknown(val reason: String) : OnnxRoleClassification()
    }

    private const val WIRE_VARINT = 0
    private const val WIRE_64BIT = 1
    private const val WIRE_LEN = 2
    private const val WIRE_START_GROUP = 3
    private const val WIRE_END_GROUP = 4
    private const val WIRE_32BIT = 5

    // Cap single string/metadata payload so malformed non-ONNX files bail out quickly
    private const val MAX_METADATA_BYTES = 1024 * 1024

    fun inspect(file: File): OnnxGraphSummary? {
        if (!file.exists() || file.length() < 16L) return null
        return runCatching {
            BufferedInputStream(FileInputStream(file), 256 * 1024).use { raw ->
                val reader = ProtoStreamReader(raw, file.length())
                parseModelProto(reader)
            }
        }.getOrNull()
    }

    /**
     * Classifies an inspected ONNX graph strictly by its internal graph structure,
     * tensor interfaces, shapes, metadata_props, and optional sidecar hints.
     * Never depends on filename, extension, or ZIP directory path.
     */
    fun classifyGraph(
        summary: OnnxGraphSummary,
        sidecarHints: SidecarRoleHints? = null
    ): OnnxRoleClassification {
        val runtimeInputs = summary.runtimeInputs
        val outputs = summary.outputs
        val inputNamesLower = runtimeInputs.map { it.name.lowercase(Locale.US) }
        val outputNamesLower = outputs.map { it.name.lowercase(Locale.US) }
        val graphNameLower = summary.graphName.lowercase(Locale.US)
        val docLower = summary.docString.lowercase(Locale.US)
        val metaBlob = summary.metadataProps.entries
            .joinToString(" ") { "${it.key}=${it.value}" }
            .lowercase(Locale.US)

        // Check sidecar-provided exact tensor signatures first (highest precision)
        if (sidecarHints != null) {
            if (matchesSidecar(summary, sidecarHints.backbone)) {
                return OnnxRoleClassification.Recognized(
                    RemoverComponentRole.BACKBONE,
                    "Matched sidecar backbone tensor interface"
                )
            }
            if (matchesSidecar(summary, sidecarHints.matting)) {
                return OnnxRoleClassification.Recognized(
                    RemoverComponentRole.MATTING,
                    "Matched sidecar matting tensor interface"
                )
            }
            if (matchesSidecar(summary, sidecarHints.birefnet)) {
                return OnnxRoleClassification.Recognized(
                    RemoverComponentRole.BIREFNET,
                    "Matched sidecar BiRefNet tensor interface"
                )
            }
        }

        // Ignore optional Smart Brush / stroke-edit graphs (explicitly excluded by requirements)
        val hasStrokeInputs = inputNamesLower.any {
            it.contains("stroke") || it.contains("brush") || it.contains("scribble") ||
                it.contains("click") || it.contains("keep_mask") || it.contains("remove_mask")
        }
        if (hasStrokeInputs || graphNameLower.contains("brush") || graphNameLower.contains("stroke") ||
            metaBlob.contains("smart_brush") || metaBlob.contains("smart brush") || docLower.contains("smart brush")
        ) {
            return OnnxRoleClassification.IgnoredOptional("Optional stroke/brush edit graph skipped")
        }

        // 1. Shared Backbone / Router:
        //    Produces router logits (e.g. route_logits [1, 6]) AND multi-scale features (f0..f3)
        val hasRouteLogitsOutput = outputs.any { out ->
            val n = out.name.lowercase(Locale.US)
            val isRouteName = n.contains("route") || n.contains("logit") || n.contains("router")
            val is1dOr2dClass = (out.rank == 2 && (out.dims[1].numericValue ?: 0L) in 2L..32L) ||
                (out.rank == 1 && (out.dims[0].numericValue ?: 0L) in 2L..32L)
            isRouteName || (outputs.size >= 4 && is1dOr2dClass)
        }
        val featureOutputsCount = outputs.count { out ->
            val n = out.name.lowercase(Locale.US)
            val isFeatureName = n.matches(Regex("^f[0-9]+$")) || n.contains("feat") || n.contains("stage")
            isFeatureName || (out.rank == 4 && (out.channels ?: 0L) >= 16L)
        }
        val hasSingleRgbInput = runtimeInputs.size == 1 &&
            runtimeInputs[0].rank == 4 &&
            (runtimeInputs[0].channels == 3L || runtimeInputs[0].channels == null)

        if (hasRouteLogitsOutput && featureOutputsCount >= 2 && hasSingleRgbInput) {
            return OnnxRoleClassification.Recognized(
                RemoverComponentRole.BACKBONE,
                "Backbone/Router graph (${outputs.size} outputs incl. route logits & features)"
            )
        }
        if (hasRouteLogitsOutput && outputs.size >= 3) {
            return OnnxRoleClassification.Recognized(
                RemoverComponentRole.BACKBONE,
                "Backbone/Router graph with route logits output"
            )
        }

        // 2. withoutBG Matting Model:
        //    Multi-input graph consuming RGB + backbone feature maps (f0..f3) or depth/features,
        //    producing 1-channel alpha matte output.
        val hasFeatureInputs = runtimeInputs.count { inp ->
            val n = inp.name.lowercase(Locale.US)
            n.matches(Regex("^f[0-9]+$")) || n.contains("feat") || n.contains("stage") ||
                n.contains("backbone") || (inp.rank == 4 && (inp.channels ?: 0L) >= 16L)
        } >= 2
        val hasAlphaOutput = outputs.any { out ->
            out.rank == 4 && (out.channels == 1L || out.channels == null)
        } || outputs.any { out ->
            val n = out.name.lowercase(Locale.US)
            n.contains("alpha") || n.contains("matte") || n.contains("mask") || n.contains("output")
        }

        if ((runtimeInputs.size >= 2 && hasFeatureInputs && hasAlphaOutput) ||
            (runtimeInputs.size >= 3 && hasAlphaOutput) ||
            graphNameLower.contains("withoutbg") && hasAlphaOutput && runtimeInputs.size >= 2
        ) {
            return OnnxRoleClassification.Recognized(
                RemoverComponentRole.MATTING,
                "Matting graph (${runtimeInputs.size} inputs consuming backbone features -> alpha)"
            )
        }

        // Also handle fused/standalone matting graph explicitly tagged in metadata or graph name
        if (runtimeInputs.size >= 2 && (inputNamesLower.any { it.contains("matting") || it.contains("depth") } ||
                outputNamesLower.any { it.contains("matte") || it.contains("alpha") })
        ) {
            return OnnxRoleClassification.Recognized(
                RemoverComponentRole.MATTING,
                "Matting graph with alpha/depth/matting tensor interface"
            )
        }

        // 3. BiRefNet General Model:
        //    Standalone single-image segmentation graph (typically [B, 3, 1024, 1024] -> [B, 1, H, W])
        //    without router logits or backbone feature inputs.
        if (hasSingleRgbInput && !hasRouteLogitsOutput && outputs.isNotEmpty() && hasAlphaOutput) {
            val inSize = runtimeInputs[0].spatialHint ?: 0
            val mentionsBiRefNet = graphNameLower.contains("birefnet") ||
                metaBlob.contains("birefnet") ||
                docLower.contains("birefnet") ||
                summary.producerName.lowercase(Locale.US).contains("birefnet")
            val hasDeformOrSwinSignature = summary.opTypes.keys.any {
                it.contains("DeformConv", ignoreCase = true) ||
                    it.contains("GridSample", ignoreCase = true)
            } || summary.nodeCount > 500
            if (mentionsBiRefNet || inSize >= 768 || (outputs.all { it.rank == 4 && (it.channels == 1L || it.channels == null) } && hasDeformOrSwinSignature)) {
                val resNote = if (inSize > 0) "${inSize}px" else "dynamic"
                return OnnxRoleClassification.Recognized(
                    RemoverComponentRole.BIREFNET,
                    "BiRefNet segmentation graph ($resNote, ${runtimeInputs[0].name} -> ${outputs[0].name})"
                )
            }
            // Fallback for single-input RGB -> 1-channel mask graph when distinct from backbone/matting
            if (outputs.size <= 8 && outputs.all { it.rank == 4 }) {
                return OnnxRoleClassification.Recognized(
                    RemoverComponentRole.BIREFNET,
                    "Standalone RGB-to-mask segmentation graph"
                )
            }
        }

        return OnnxRoleClassification.Unknown(
            "Unrecognized ONNX graph (${summary.shortSignature()}, ${summary.nodeCount} nodes)"
        )
    }

    private fun matchesSidecar(
        summary: OnnxGraphSummary,
        spec: SidecarComponentHint?
    ): Boolean {
        if (spec == null) return false
        val inNames = summary.runtimeInputs.map { it.name }.toSet()
        val outNames = summary.outputs.map { it.name }.toSet()
        val inputMatch = spec.inputNames.isNotEmpty() && spec.inputNames.all { it in inNames }
        val outputMatch = spec.outputNames.isNotEmpty() && spec.outputNames.all { it in outNames }
        return inputMatch && (outputMatch || spec.outputNames.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Streaming Protobuf Decoder for ONNX ModelProto
    // -------------------------------------------------------------------------

    private fun parseModelProto(r: ProtoStreamReader): OnnxGraphSummary? {
        var irVersion = 0L
        var producerName = ""
        var producerVersion = ""
        var domain = ""
        var modelVersion = 0L
        var docString = ""
        var hasGraph = false
        var graphName = ""
        var inputs = emptyList<TensorInterface>()
        var outputs = emptyList<TensorInterface>()
        var nodeCount = 0
        var opTypes = emptyMap<String, Int>()
        val metadataProps = linkedMapOf<String, String>()
        var initializerNames = emptySet<String>()
        var externalDataLocations = emptySet<String>()

        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNumber <= 0) return null

            when (fieldNumber) {
                1 -> { // int64 ir_version
                    if (wireType != WIRE_VARINT) return null
                    irVersion = r.readVarint()
                    if (irVersion !in 1L..25L) return null
                }
                2 -> { // string producer_name
                    if (wireType != WIRE_LEN) return null
                    producerName = r.readStringBounded()
                }
                3 -> { // string producer_version
                    if (wireType != WIRE_LEN) return null
                    producerVersion = r.readStringBounded()
                }
                4 -> { // string domain
                    if (wireType != WIRE_LEN) return null
                    domain = r.readStringBounded()
                }
                5 -> { // int64 model_version
                    if (wireType != WIRE_VARINT) return null
                    modelVersion = r.readVarint()
                }
                6 -> { // string doc_string
                    if (wireType != WIRE_LEN) return null
                    docString = r.readStringBounded()
                }
                7 -> { // GraphProto graph
                    if (wireType != WIRE_LEN) return null
                    hasGraph = true
                    val len = r.readVarint()
                    if (len < 0L) return null
                    val sub = r.subLimit(len)
                    val g = parseGraphProto(sub)
                    graphName = g.name
                    inputs = g.inputs
                    outputs = g.outputs
                    nodeCount = g.nodeCount
                    opTypes = g.opTypes
                    initializerNames = g.initializerNames
                    externalDataLocations = g.externalDataLocations
                    sub.skipRemaining()
                }
                14 -> { // repeated StringStringEntryProto metadata_props
                    if (wireType != WIRE_LEN) return null
                    val len = r.readVarint()
                    if (len < 0L || len > MAX_METADATA_BYTES) {
                        r.skipBytes(len.coerceAtLeast(0L))
                    } else {
                        val sub = r.subLimit(len)
                        val kv = parseStringStringEntry(sub)
                        if (kv != null) metadataProps[kv.first] = kv.second
                        sub.skipRemaining()
                    }
                }
                else -> {
                    if (!r.skipField(wireType)) return null
                }
            }
        }

        if (!hasGraph || irVersion <= 0L || (inputs.isEmpty() && outputs.isEmpty())) {
            return null
        }

        return OnnxGraphSummary(
            irVersion = irVersion,
            producerName = producerName,
            producerVersion = producerVersion,
            domain = domain,
            modelVersion = modelVersion,
            docString = docString,
            graphName = graphName,
            inputs = inputs,
            outputs = outputs,
            nodeCount = nodeCount,
            opTypes = opTypes,
            metadataProps = metadataProps,
                initializerNames = initializerNames,
                externalDataLocations = externalDataLocations
            )
        }

        private data class ParsedGraph(
            val name: String,
            val inputs: List<TensorInterface>,
            val outputs: List<TensorInterface>,
            val nodeCount: Int,
            val opTypes: Map<String, Int>,
            val initializerNames: Set<String>,
            val externalDataLocations: Set<String>
        )

        private fun parseGraphProto(r: ProtoStreamReader): ParsedGraph {
            var name = ""
            val inputs = mutableListOf<TensorInterface>()
            val outputs = mutableListOf<TensorInterface>()
            val opTypes = hashMapOf<String, Int>()
            val initializerNames = hashSetOf<String>()
            val externalDataLocations = hashSetOf<String>()
            var nodeCount = 0

        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNumber <= 0) break

            when (fieldNumber) {
                1 -> { // repeated NodeProto node (only extract op_type, skip attributes/weights)
                    if (wireType == WIRE_LEN) {
                        val len = r.readVarint()
                        if (len > 0L) {
                            nodeCount++
                            val sub = r.subLimit(len)
                            val opType = parseNodeOpType(sub)
                            if (!opType.isNullOrBlank()) {
                                opTypes[opType] = (opTypes[opType] ?: 0) + 1
                            }
                            sub.skipRemaining()
                        }
                    } else {
                        r.skipField(wireType)
                    }
                }
                2 -> { // string name
                    if (wireType == WIRE_LEN) name = r.readStringBounded()
                    else r.skipField(wireType)
                }
                5 -> { // repeated TensorProto initializer (only read tensor name & external_data location, skip raw_data/float_data!)
                    if (wireType == WIRE_LEN) {
                        val len = r.readVarint()
                        if (len > 0L) {
                            val sub = r.subLimit(len)
                            val (initName, extLoc) = parseInitializerMetaOnly(sub)
                            if (!initName.isNullOrBlank()) initializerNames.add(initName)
                            if (!extLoc.isNullOrBlank()) externalDataLocations.add(extLoc)
                            sub.skipRemaining()
                        }
                    } else {
                        r.skipField(wireType)
                    }
                }
                11 -> { // repeated ValueInfoProto input
                    if (wireType == WIRE_LEN) {
                        val len = r.readVarint()
                        if (len in 1L..MAX_METADATA_BYTES) {
                            val sub = r.subLimit(len)
                            parseValueInfo(sub)?.let { inputs.add(it) }
                            sub.skipRemaining()
                        } else {
                            r.skipBytes(len.coerceAtLeast(0L))
                        }
                    } else {
                        r.skipField(wireType)
                    }
                }
                12 -> { // repeated ValueInfoProto output
                    if (wireType == WIRE_LEN) {
                        val len = r.readVarint()
                        if (len in 1L..MAX_METADATA_BYTES) {
                            val sub = r.subLimit(len)
                            parseValueInfo(sub)?.let { outputs.add(it) }
                            sub.skipRemaining()
                        } else {
                            r.skipBytes(len.coerceAtLeast(0L))
                        }
                    } else {
                        r.skipField(wireType)
                    }
                }
                else -> r.skipField(wireType)
            }
        }

        return ParsedGraph(
            name = name,
            inputs = inputs,
            outputs = outputs,
            nodeCount = nodeCount,
            opTypes = opTypes,
            initializerNames = initializerNames,
            externalDataLocations = externalDataLocations
        )
    }

    private fun parseNodeOpType(r: ProtoStreamReader): String? {
        var opType: String? = null
        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNumber == 4 && wireType == WIRE_LEN) { // string op_type = 4
                opType = r.readStringBounded(256)
                break
            } else {
                if (!r.skipField(wireType)) break
            }
        }
        return opType
    }

    private fun parseInitializerMetaOnly(r: ProtoStreamReader): Pair<String?, String?> {
        var initName: String? = null
        var extLocation: String? = null
        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when {
                fieldNumber == 8 && wireType == WIRE_LEN -> { // string name = 8 in TensorProto
                    initName = r.readStringBounded(512)
                }
                fieldNumber == 13 && wireType == WIRE_LEN -> { // repeated StringStringEntryProto external_data = 13
                    val len = r.readVarint()
                    if (len in 1L..MAX_METADATA_BYTES) {
                        val sub = r.subLimit(len)
                        val kv = parseStringStringEntry(sub)
                        if (kv != null && kv.first == "location" && kv.second.isNotBlank()) {
                            extLocation = kv.second
                        }
                        sub.skipRemaining()
                    } else {
                        r.skipBytes(len.coerceAtLeast(0L))
                    }
                }
                else -> {
                    if (!r.skipField(wireType)) break
                }
            }
        }
        return initName to extLocation
    }

    private fun parseStringStringEntry(r: ProtoStreamReader): Pair<String, String>? {
        var key = ""
        var value = ""
        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when {
                fieldNumber == 1 && wireType == WIRE_LEN -> key = r.readStringBounded(2048)
                fieldNumber == 2 && wireType == WIRE_LEN -> value = r.readStringBounded(8192)
                else -> if (!r.skipField(wireType)) break
            }
        }
        return if (key.isNotEmpty()) key to value else null
    }

    private fun parseValueInfo(r: ProtoStreamReader): TensorInterface? {
        var name = ""
        var elemType = 0
        var dims = emptyList<TensorDim>()
        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when {
                fieldNumber == 1 && wireType == WIRE_LEN -> name = r.readStringBounded(1024)
                fieldNumber == 2 && wireType == WIRE_LEN -> { // TypeProto type
                    val len = r.readVarint()
                    val sub = r.subLimit(len.coerceAtLeast(0L))
                    val parsed = parseTypeProto(sub)
                    elemType = parsed.first
                    dims = parsed.second
                    sub.skipRemaining()
                }
                else -> if (!r.skipField(wireType)) break
            }
        }
        return if (name.isNotBlank()) TensorInterface(name, elemType, dims) else null
    }

    private fun parseTypeProto(r: ProtoStreamReader): Pair<Int, List<TensorDim>> {
        var elemType = 0
        var dims = emptyList<TensorDim>()
        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNumber == 1 && wireType == WIRE_LEN) { // Tensor tensor_type = 1
                val len = r.readVarint()
                val sub = r.subLimit(len.coerceAtLeast(0L))
                val parsed = parseTensorTypeProto(sub)
                elemType = parsed.first
                dims = parsed.second
                sub.skipRemaining()
            } else {
                if (!r.skipField(wireType)) break
            }
        }
        return elemType to dims
    }

    private fun parseTensorTypeProto(r: ProtoStreamReader): Pair<Int, List<TensorDim>> {
        var elemType = 0
        var dims = emptyList<TensorDim>()
        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when {
                fieldNumber == 1 && wireType == WIRE_VARINT -> elemType = r.readVarint().toInt()
                fieldNumber == 2 && wireType == WIRE_LEN -> { // TensorShapeProto shape
                    val len = r.readVarint()
                    val sub = r.subLimit(len.coerceAtLeast(0L))
                    dims = parseTensorShape(sub)
                    sub.skipRemaining()
                }
                else -> if (!r.skipField(wireType)) break
            }
        }
        return elemType to dims
    }

    private fun parseTensorShape(r: ProtoStreamReader): List<TensorDim> {
        val dims = mutableListOf<TensorDim>()
        while (!r.isAtEnd()) {
            val tag = r.readVarintOrNull() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNumber == 1 && wireType == WIRE_LEN) { // Dimension dim = 1
                val len = r.readVarint()
                val sub = r.subLimit(len.coerceAtLeast(0L))
                var numVal: Long? = null
                var param: String? = null
                while (!sub.isAtEnd()) {
                    val dTag = sub.readVarintOrNull() ?: break
                    val dField = (dTag ushr 3).toInt()
                    val dWire = (dTag and 0x7L).toInt()
                    when {
                        dField == 1 && dWire == WIRE_VARINT -> numVal = sub.readVarint()
                        dField == 2 && dWire == WIRE_LEN -> param = sub.readStringBounded(128)
                        else -> if (!sub.skipField(dWire)) break
                    }
                }
                sub.skipRemaining()
                dims.add(TensorDim(numVal, param))
            } else {
                if (!r.skipField(wireType)) break
            }
        }
        return dims
    }

    /**
     * Bounded streaming reader over an InputStream supporting nested message limits
     * and safe skipping of multi-hundred-MB initializer blobs without heap allocation.
     */
    private class ProtoStreamReader(
        private val input: InputStream,
        private val limit: Long,
        private val parent: ProtoStreamReader? = null
    ) {
        var bytesRead: Long = 0L
            private set

        private val skipBuffer = ByteArray(8192)

        fun isAtEnd(): Boolean = bytesRead >= limit

        fun subLimit(length: Long): ProtoStreamReader {
            val safe = length.coerceIn(0L, (limit - bytesRead).coerceAtLeast(0L))
            return ProtoStreamReader(input, safe, this)
        }

        private fun consume(count: Long) {
            bytesRead += count
            parent?.consume(count)
        }

        fun readByte(): Int {
            if (bytesRead >= limit) return -1
            val b = input.read()
            if (b >= 0) consume(1L)
            return b
        }

        fun readVarintOrNull(): Long? {
            if (isAtEnd()) return null
            var result = 0L
            var shift = 0
            while (shift < 64) {
                val b = readByte()
                if (b < 0) return if (shift == 0) null else result
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return null
        }

        fun readVarint(): Long = readVarintOrNull() ?: throw IllegalStateException("Truncated varint")

        fun readStringBounded(maxBytes: Int = 65_536): String {
            val len = readVarint()
            if (len <= 0L) return ""
            if (len > maxBytes) {
                val buf = ByteArray(maxBytes)
                readExact(buf, maxBytes)
                skipBytes(len - maxBytes)
                return String(buf, Charsets.UTF_8)
            }
            val buf = ByteArray(len.toInt())
            readExact(buf, len.toInt())
            return String(buf, Charsets.UTF_8)
        }

        private fun readExact(buf: ByteArray, length: Int) {
            var offset = 0
            while (offset < length) {
                val n = input.read(buf, offset, length - offset)
                if (n < 0) break
                offset += n
                consume(n.toLong())
            }
        }

        fun skipBytes(count: Long): Boolean {
            var remaining = count.coerceAtMost((limit - bytesRead).coerceAtLeast(0L))
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    consume(skipped)
                    remaining -= skipped
                } else {
                    val toRead = minOf(remaining, skipBuffer.size.toLong()).toInt()
                    val n = input.read(skipBuffer, 0, toRead)
                    if (n <= 0) return false
                    consume(n.toLong())
                    remaining -= n
                }
            }
            return true
        }

        fun skipRemaining() {
            if (bytesRead < limit) {
                skipBytes(limit - bytesRead)
            }
        }

        fun skipField(wireType: Int): Boolean {
            return when (wireType) {
                WIRE_VARINT -> readVarintOrNull() != null
                WIRE_64BIT -> skipBytes(8L)
                WIRE_32BIT -> skipBytes(4L)
                WIRE_LEN -> {
                    val len = readVarintOrNull() ?: return false
                    if (len < 0L) false else skipBytes(len)
                }
                WIRE_START_GROUP -> {
                    while (!isAtEnd()) {
                        val t = readVarintOrNull() ?: return false
                        val wt = (t and 0x7L).toInt()
                        if (wt == WIRE_END_GROUP) return true
                        if (!skipField(wt)) return false
                    }
                    false
                }
                WIRE_END_GROUP -> true
                else -> false
            }
        }
    }
}
