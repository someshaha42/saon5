package com.example.core.export.gles32;

import android.media.MediaFormat;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Versioned JSON export configuration contract ({@code schemaVersion: 1}) for the
 * OpenGL ES 3.2 export engine.
 *
 * Defaults to H.264/AVC ({@code video/avc}) with optional HEVC/H.265 ({@code video/hevc})
 * controlled purely via JSON.
 */
public final class ExportConfigJson {

    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final String MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    public static final String MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;
    public static final String MIME_AAC = MediaFormat.MIMETYPE_AUDIO_AAC;

    public final int schemaVersion;
    public final String videoCodecMime;
    public final String codecProfile;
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
    public final String audioCodec;
    public final int audioBitrateBps;
    public final int audioSampleRateHz;
    public final int audioChannels;
    public final boolean preferHardwareEncoder;
    public final boolean zeroCpuReadback;

    private ExportConfigJson(
            int schemaVersion,
            String videoCodecMime,
            String codecProfile,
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
            String container,
            String audioCodec,
            int audioBitrateBps,
            int audioSampleRateHz,
            int audioChannels,
            boolean preferHardwareEncoder,
            boolean zeroCpuReadback
    ) {
        this.schemaVersion = schemaVersion;
        this.videoCodecMime = videoCodecMime;
        this.codecProfile = codecProfile;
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
        this.container = container;
        this.audioCodec = audioCodec;
        this.audioBitrateBps = audioBitrateBps;
        this.audioSampleRateHz = audioSampleRateHz;
        this.audioChannels = audioChannels;
        this.preferHardwareEncoder = preferHardwareEncoder;
        this.zeroCpuReadback = zeroCpuReadback;
    }

    public boolean isHevc() {
        return MIME_HEVC.equalsIgnoreCase(videoCodecMime);
    }

    public String getCodecShortLabel() {
        return isHevc() ? "HEVC" : "H.264";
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
        int schema = Math.max(1, obj.optInt("schemaVersion", CURRENT_SCHEMA_VERSION));

        String rawCodec = obj.optString("videoCodec", MIME_AVC).trim().toLowerCase(Locale.US);
        String mime;
        if (rawCodec.contains("hevc") || rawCodec.contains("265")) {
            mime = MIME_HEVC;
        } else {
            mime = MIME_AVC;
        }

        String profile = obj.optString("codecProfile", "auto").trim().toLowerCase(Locale.US);
        String preset = obj.optString("qualityPreset", "high").trim().toLowerCase(Locale.US);

        int rawW = obj.optInt("widthPx", 1280);
        int rawH = obj.optInt("heightPx", 720);
        int w = evenClamp(rawW, 64, 3840);
        int h = evenClamp(rawH, 64, 3840);

        int fps = clamp(obj.optInt("frameRate", 30), 12, 120);

        int bitrateBps;
        if (obj.has("videoBitrateBps")) {
            bitrateBps = clamp(obj.optInt("videoBitrateBps", 7_500_000), 500_000, 100_000_000);
        } else {
            double mbps = obj.optDouble("videoBitrateMbps", 7.5);
            bitrateBps = clamp((int) Math.round(mbps * 1_000_000.0), 500_000, 100_000_000);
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
        String container = obj.optString("container", "MP4").trim().toUpperCase(Locale.US);
        String audioCodec = obj.optString("audioCodec", "AAC-LC").trim();

        int audioBitrateBps;
        if (obj.has("audioBitrateBps")) {
            audioBitrateBps = clamp(obj.optInt("audioBitrateBps", 128_000), 48_000, 320_000);
        } else {
            audioBitrateBps = clamp(obj.optInt("audioBitrateKbps", 128) * 1000, 48_000, 320_000);
        }

        int sampleRateHz;
        if (obj.has("sampleRateHz")) {
            sampleRateHz = clamp(obj.optInt("sampleRateHz", 48_000), 22_050, 96_000);
        } else {
            int khz = obj.optInt("sampleRateKhz", 48);
            sampleRateHz = (khz == 44) ? 44_100 : (khz == 32 ? 32_000 : 48_000);
        }

        String chRaw = obj.optString("audioChannels", "Stereo").toLowerCase(Locale.US);
        int channels = chRaw.contains("mono") ? 1 : 2;

        boolean preferHw = obj.optBoolean("preferHardwareEncoder", true);
        boolean zeroReadback = obj.optBoolean("zeroCpuReadback", true);

        return new ExportConfigJson(
                schema,
                mime,
                profile,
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
                container,
                audioCodec,
                audioBitrateBps,
                sampleRateHz,
                channels,
                preferHw,
                zeroReadback
        );
    }

    public JSONObject toJsonObject() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("schemaVersion", schemaVersion);
        obj.put("videoCodec", videoCodecMime);
        obj.put("codecProfile", codecProfile);
        obj.put("qualityPreset", qualityPreset);
        obj.put("widthPx", widthPx);
        obj.put("heightPx", heightPx);
        obj.put("frameRate", frameRate);
        obj.put("videoBitrateBps", videoBitrateBps);
        obj.put("keyframeIntervalSec", keyframeIntervalSec);
        obj.put("bitrateMode", bitrateMode);
        obj.put("container", container);
        obj.put("audioCodec", audioCodec);
        obj.put("audioBitrateBps", audioBitrateBps);
        obj.put("sampleRateHz", audioSampleRateHz);
        obj.put("audioChannels", audioChannels == 1 ? "Mono" : "Stereo");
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
