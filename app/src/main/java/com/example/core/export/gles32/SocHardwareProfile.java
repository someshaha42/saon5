package com.example.core.export.gles32;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;

import java.util.Locale;

/**
 * Detects ARM64 Snapdragon (Qualcomm/Adreno) and MediaTek (Dimensity/Helio/Mali/Immortalis)
 * hardware profiles on Android 16 (API 36) and ranks hardware {@link MediaCodec} encoders.
 *
 * Non-Snapdragon / non-MediaTek processors receive a non-blocking warning while still
 * allowing export via standard OpenGL ES 3.2 and system hardware/software codecs.
 */
public final class SocHardwareProfile {

    public enum Tier {
        SNAPDRAGON("Snapdragon"),
        MEDIATEK("MediaTek"),
        OTHER("Other SoC");

        public final String displayName;

        Tier(String displayName) {
            this.displayName = displayName;
        }
    }

    public final Tier tier;
    public final String socManufacturer;
    public final String socModel;
    public final String hardware;
    public final String glRenderer;
    public final String abi;
    public final boolean isArm64;
    public final boolean isAndroid16OrNewer;
    public final boolean isOptimized;
    public final String warningMessage;

    private SocHardwareProfile(
            Tier tier,
            String socManufacturer,
            String socModel,
            String hardware,
            String glRenderer,
            String abi,
            boolean isArm64,
            boolean isAndroid16OrNewer,
            boolean isOptimized,
            String warningMessage
    ) {
        this.tier = tier;
        this.socManufacturer = socManufacturer;
        this.socModel = socModel;
        this.hardware = hardware;
        this.glRenderer = glRenderer;
        this.abi = abi;
        this.isArm64 = isArm64;
        this.isAndroid16OrNewer = isAndroid16OrNewer;
        this.isOptimized = isOptimized;
        this.warningMessage = warningMessage;
    }

    public static SocHardwareProfile detect() {
        return detect(null);
    }

    public static SocHardwareProfile detect(String glRendererOverride) {
        String manufacturer = safe(Build.SOC_MANUFACTURER);
        String model = safe(Build.SOC_MODEL);
        String hw = safe(Build.HARDWARE);
        String board = safe(Build.BOARD);
        String glRenderer = safe(glRendererOverride);

        String[] abis = Build.SUPPORTED_64_BIT_ABIS;
        boolean arm64 = false;
        String primaryAbi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                ? Build.SUPPORTED_ABIS[0]
                : "unknown";
        if (abis != null) {
            for (String candidate : abis) {
                if ("arm64-v8a".equalsIgnoreCase(candidate)) {
                    arm64 = true;
                    primaryAbi = "arm64-v8a";
                    break;
                }
            }
        }

        String combined = (manufacturer + " " + model + " " + hw + " " + board + " " + glRenderer)
                .toLowerCase(Locale.US);

        Tier tier;
        if (combined.contains("qualcomm")
                || combined.contains("snapdragon")
                || combined.contains("qcom")
                || combined.contains("adreno")
                || combined.contains("sm8")
                || combined.contains("sm7")
                || combined.contains("sm6")
                || combined.contains("lahaina")
                || combined.contains("taro")
                || combined.contains("kalama")
                || combined.contains("pineapple")
                || combined.contains("sun")) {
            tier = Tier.SNAPDRAGON;
        } else if (combined.contains("mediatek")
                || combined.contains("mtk")
                || combined.contains("dimensity")
                || combined.contains("helio")
                || combined.contains("immortalis")
                || combined.matches(".*\\bmt6\\d{3}.*")
                || combined.matches(".*\\bmt8\\d{3}.*")) {
            tier = Tier.MEDIATEK;
        } else {
            tier = Tier.OTHER;
        }

        boolean android16 = Build.VERSION.SDK_INT >= 36;
        boolean optimized = (tier == Tier.SNAPDRAGON || tier == Tier.MEDIATEK) && arm64 && android16;

        String label = !model.isEmpty() ? model : (!hw.isEmpty() ? hw : manufacturer);
        if (label.isEmpty()) label = "Unknown chipset";

        String warning = null;
        if (tier == Tier.OTHER) {
            warning = "Detected " + label + " (" + primaryAbi
                    + "). Snapdragon/MediaTek hardware tuning is inactive; export will use standard OpenGL ES 3.2.";
        } else if (!arm64) {
            warning = "Detected non-ARM64 ABI (" + primaryAbi
                    + "). Engine is tuned for ARMv8 (arm64-v8a) processors.";
        } else if (!android16) {
            warning = "Running Android API " + Build.VERSION.SDK_INT
                    + ". Engine targets Android 16 (API 36).";
        }

        return new SocHardwareProfile(
                tier,
                manufacturer,
                model,
                hw,
                glRenderer,
                primaryAbi,
                arm64,
                android16,
                optimized,
                warning
        );
    }

    /**
     * Scores a {@link MediaCodecInfo} encoder candidate for the active SoC tier.
     * Higher scores are tried first. Software codecs get negative preference so hardware
     * EGL-surface pipelines always win when available.
     */
    public int scoreEncoder(MediaCodecInfo info, String mimeType) {
        String name = info.getName().toLowerCase(Locale.US);
        boolean isHw = info.isHardwareAccelerated();
        boolean isSw = info.isSoftwareOnly();
        boolean isAlias = info.isAlias();

        int score = 0;
        if (isHw) score += 200;
        if (isSw) score -= 180;
        if (isAlias) score -= 10;

        // Strictly prioritize MediaTek c2.mtk.hevc.encoder
        if (ExportConfigJson.PREFERRED_VIDEO_ENCODER.equalsIgnoreCase(name)) {
            score += 500;
        }

        // Prefer Codec2 (c2.*) over legacy OMX on Android 16
        if (name.startsWith("c2.")) score += 40;

        if (tier == Tier.SNAPDRAGON) {
            if (name.contains("qti") || name.contains("qcom")) score += 120;
            else if (name.contains("mtk")) score += 20;
        } else if (tier == Tier.MEDIATEK) {
            if (name.contains("mtk") || name.contains("mediatek")) score += 150;
            else if (name.contains("qti") || name.contains("qcom")) score += 20;
        } else {
            if (name.contains("qti") || name.contains("mtk") || name.contains("exynos")
                    || name.contains("google") || name.contains("c2.android")) {
                score += 15;
            }
        }

        // Strongly prefer H.264 / HEVC hardware surface-capable encoders
        try {
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mimeType);
            boolean hasSurface = false;
            for (int colorFormat : caps.colorFormats) {
                if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                    hasSurface = true;
                    break;
                }
            }
            if (hasSurface) score += 150;
            else score -= 500;
        } catch (Throwable ignored) {
            score -= 500;
        }

        return score;
    }

    /**
     * Checks whether at least one encoder supporting {@code COLOR_FormatSurface} exists for
     * the given MIME type (e.g., {@code "video/avc"} or {@code "video/hevc"}).
     */
    public static boolean supportsSurfaceEncoder(String mimeType) {
        try {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (MediaCodecInfo info : infos) {
                if (!info.isEncoder()) continue;
                String[] types = info.getSupportedTypes();
                for (String t : types) {
                    if (mimeType.equalsIgnoreCase(t)) {
                        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(t);
                        for (int fmt : caps.colorFormats) {
                            if (fmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public String getShortSummary() {
        String chip = !socModel.isEmpty() ? socModel : (!hardware.isEmpty() ? hardware : tier.displayName);
        if (tier == Tier.MEDIATEK) {
            return "MediaTek (" + chip + ") · ARM Mali · " + VulkanGraphicsApi.GRAPHICS_API_LABEL;
        }
        if (tier == Tier.SNAPDRAGON) {
            return "Snapdragon (" + chip + ") · " + VulkanGraphicsApi.GRAPHICS_API_LABEL;
        }
        return chip + " · " + VulkanGraphicsApi.GRAPHICS_API_LABEL;
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
