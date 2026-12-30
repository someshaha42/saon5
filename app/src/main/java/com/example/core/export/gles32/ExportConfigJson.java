package com.example.core.export.gles32;

import android.media.MediaFormat;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Versioned JSON export configuration contract ({@code schemaVersion: 2}) strictly locked to:
 * <ul>
 *     <li><b>Media Muxer:</b> Container {@code .MP4} (MP4 + HEVC + AAC separate tracks)</li>
 *     <li><b>Video Encoder:</b> MediaTek {@code c2.mtk.hevc.encoder} (Hardware, HEVC/H.265,
 *     Main Profile, High Tier Level 5, {@code COLOR_FormatSurface}, 720p/1080p/4K, 30/60 FPS,
 *     7.5–50 Mbps)</li>
 *     <li><b>Audio Encoder:</b> {@code c2.android.aac.encoder} (Software, {@code audio/mp4a-latm},
 *     AAC, 48 kHz, Stereo, 192 kbps)</li>
 *     <li><b>Graphics API:</b> Graphics: Vulkan ({@code Vulkan 1.3.247}, ARM Mali-G615 MC2,
 *     Driver 44.1.0, ARM64, Android 16)</li>
 * </ul>
 */
public final class ExportConfigJson {

    public static final int CURRENT_SCHEMA_VERSION = 2;
    public static final String MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;
    public static final String MIME_AAC = "audio/mp4a-latm";
    public static final String PREFERRED_VIDEO_ENCODER = "c2.mtk.hevc.encoder";
    public static final String PREFERRED_AUDIO_ENCODER = "c2.android.aac.encoder";
    public static final String REQUIRED_COLOR_FORMAT_LABEL = "COLOR_FormatSurface";
    public static final String REQUIRED_HEVC_PROFILE_LABEL = "HEVC Main";
    public static final String REQUIRED_HEVC_LEVEL_LABEL = "HEVC High Tier Level 5";
    public static final int MIN_VIDEO_BITRATE_BPS = 7_500_000;
    public static final int MAX_VIDEO_BITRATE_BPS = 50_000_000;
    public static final int FIXED_AUDIO_BITRATE_BPS = 192_000;
    public static final int FIXED_AUDIO_SAMPLE_RATE_HZ = 48_000;
    public static final int FIXED_AUDIO_CHANNELS = 2;
    public static final String FIXED_CONTAINER = "MP4";
    public static final String FIXED_AUDIO_CODEC = "AAC";

    public final int schemaVersion;
    public final String videoCodecMime;
    public final String videoEncoderName;
    public final String codecProfile;
    public final String codecLevel;
    public final String qualityPreset;
    public final int widthPx;
    public final int heightPx;
    public final int frameRate;
    public final int videoBitrateBps;
    public final int keyframeIntervalSec;
    public final String bitrateMode;
    public final int colorStandard;
    public final int colorRange;
    public final int colorTransfer;
    public final String container;
    public final String audioEncoderName;
    public final String audioCodec;
    public final String audioMime;
    public final int audioBitrateBps;
    public final int audioSampleRateHz;
    public final int audioChannels;
    public final String graphicsApi;
    public final VulkanGraphicsApi.PipelineConfig vulkanPipeline;
    public final boolean preferHardwareEncoder;
    public final boolean zeroCpuReadback;

    private ExportConfigJson(
            int schemaVersion,
            String qualityPreset,
            int widthPx,
            int heightPx,
            int frameRate,
            int videoBitrateBps,
            int keyframeIntervalSec,
            String bitrateMode,
            int colorStandard,
            int colorRange,
            int colorTransfer,
            boolean preferHardwareEncoder,
            boolean zeroCpuReadback
    ) {
        this.schemaVersion = schemaVersion;
        this.videoCodecMime = MIME_HEVC;
        this.videoEncoderName = PREFERRED_VIDEO_ENCODER;
        this.codecProfile = REQUIRED_HEVC_PROFILE_LABEL;
        this.codecLevel = REQUIRED_HEVC_LEVEL_LABEL;
        this.qualityPreset = qualityPreset;
        this.widthPx = widthPx;
        this.heightPx = heightPx;
        this.frameRate = frameRate;
        this.videoBitrateBps = videoBitrateBps;
        this.keyframeIntervalSec = keyframeIntervalSec;
        this.bitrateMode = bitrateMode;
        this.colorStandard = colorStandard;
        this.colorRange = colorRange;
        this.colorTransfer = colorTransfer;
        this.container = FIXED_CONTAINER;
        this.audioEncoderName = PREFERRED_AUDIO_ENCODER;
        this.audioCodec = FIXED_AUDIO_CODEC;
        this.audioMime = MIME_AAC;
        this.audioBitrateBps = FIXED_AUDIO_BITRATE_BPS;
        this.audioSampleRateHz = FIXED_AUDIO_SAMPLE_RATE_HZ;
        this.audioChannels = FIXED_AUDIO_CHANNELS;
        this.graphicsApi = VulkanGraphicsApi.GRAPHICS_API_LABEL;
        this.vulkanPipeline = VulkanGraphicsApi.defaultFastPipelineConfig();
        this.preferHardwareEncoder = preferHardwareEncoder;
        this.zeroCpuReadback = zeroCpuReadback;
    }

    public boolean isHevc() {
        return true;
    }

    public String getCodecShortLabel() {
        return "HEVC";
    }

    public String getBitrateMbpsLabel() {
        float mbps = videoBitrateBps / 1_000_000f;
        if (Math.abs(mbps - Math.round(mbps)) < 0.05f) {
            return Math.round(mbps) + " Mbps";
        }
        return String.format(Locale.US, "%.1f Mbps", mbps);
    }

    public static ExportConfigJson fromJson(String jsonString) throws JSONException {
        JSONObject root = new JSONObject(jsonString);
        JSONObject obj = root.has("exportConfig") ? root.getJSONObject("exportConfig") : root;
        return fromJsonObject(obj);
    }

    public static ExportConfigJson fromJsonObject(JSONObject obj) {
        int schema = Math.max(CURRENT_SCHEMA_VERSION, obj.optInt("schemaVersion", CURRENT_SCHEMA_VERSION));
        String preset = obj.optString("qualityPreset", "high").trim().toLowerCase(Locale.US);

        // Enforce 720p / 1080p / 4K bounds (max 3840x2160)
        int rawW = obj.optInt("widthPx", 1920);
        int rawH = obj.optInt("heightPx", 1080);
        int w = evenClamp(rawW, 720, 3840);
        int h = evenClamp(rawH, 720, 3840);

        // Strictly 30 or 60 FPS
        int rawFps = obj.optInt("frameRate", 30);
        int fps = rawFps >= 45 ? 60 : 30;

        // Strictly 7.5 Mbps to 50 Mbps
        int bitrateBps;
        if (obj.has("videoBitrateBps")) {
            bitrateBps = clamp(obj.optInt("videoBitrateBps", 16_000_000), MIN_VIDEO_BITRATE_BPS, MAX_VIDEO_BITRATE_BPS);
        } else {
            double mbps = obj.optDouble("videoBitrateMbps", 16.0);
            bitrateBps = clamp((int) Math.round(mbps * 1_000_000.0), MIN_VIDEO_BITRATE_BPS, MAX_VIDEO_BITRATE_BPS);
        }

        int gop = clamp(obj.optInt("keyframeIntervalSec", 2), 1, 10);
        String bitrateMode = obj.optString("bitrateMode", "VBR").trim().toUpperCase(Locale.US);

        String csRaw = obj.optString("colorStandard", "BT.709 (SDR)").toLowerCase(Locale.US);
        int colorStandard = csRaw.contains("601")
                ? MediaFormat.COLOR_STANDARD_BT601_NTSC
                : csRaw.contains("2020")
                ? MediaFormat.COLOR_STANDARD_BT2020
                : MediaFormat.COLOR_STANDARD_BT709;

        String crRaw = obj.optString("colorRange", "Limited 16-235").toLowerCase(Locale.US);
        int colorRange = crRaw.contains("full")
                ? MediaFormat.COLOR_RANGE_FULL
                : MediaFormat.COLOR_RANGE_LIMITED;

        int colorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO;
        boolean preferHw = true;
        boolean zeroReadback = obj.optBoolean("zeroCpuReadback", true);

        return new ExportConfigJson(
                schema,
                preset,
                w,
                h,
                fps,
                bitrateBps,
                gop,
                bitrateMode,
                colorStandard,
                colorRange,
                colorTransfer,
                preferHw,
                zeroReadback
        );
    }

    public JSONObject toJsonObject() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("schemaVersion", schemaVersion);
        obj.put("container", container);
        obj.put("videoCodec", videoCodecMime);
        obj.put("videoEncoder", videoEncoderName);
        obj.put("codecProfile", codecProfile);
        obj.put("codecLevel", codecLevel);
        obj.put("colorFormat", REQUIRED_COLOR_FORMAT_LABEL);
        obj.put("qualityPreset", qualityPreset);
        obj.put("widthPx", widthPx);
        obj.put("heightPx", heightPx);
        obj.put("frameRate", frameRate);
        obj.put("videoBitrateBps", videoBitrateBps);
        obj.put("keyframeIntervalSec", keyframeIntervalSec);
        obj.put("bitrateMode", bitrateMode);
        obj.put("audioEncoder", audioEncoderName);
        obj.put("audioCodec", audioCodec);
        obj.put("audioMime", audioMime);
        obj.put("audioBitrateBps", audioBitrateBps);
        obj.put("sampleRateHz", audioSampleRateHz);
        obj.put("audioChannels", "Stereo");
        obj.put("graphicsApi", vulkanPipeline.toJsonObject());
        obj.put("preferHardwareEncoder", preferHardwareEncoder);
        obj.put("zeroCpuReadback", zeroCpuReadback);
        return obj;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int evenClamp(int value, int min, int max) {
        int clamped = clamp(value, min, max);
        return (clamped + 1) & ~1;
    }
}
