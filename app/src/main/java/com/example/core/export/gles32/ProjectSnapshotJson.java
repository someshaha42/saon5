package com.example.core.export.gles32;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure Java parser for S5 Editor's versioned project snapshot JSON ({@code schemaVersion: 1}).
 *
 * Carries canvas dimensions, aspect ratio, background mode, ordered visual layers,
 * filters, shadows/borders/strokes, audio tracks, and per-frame evaluated transforms &
 * remapped source timestamps so the GLSL ES 3.20 compositor achieves exact parity with
 * the editor's 32 easing tabs, Bezier curves, and speed graphs.
 */
public final class ProjectSnapshotJson {

    public static final class TransformSample {
        public final long timeUs;
        public final long sourceLocalUs;
        public final float positionX;
        public final float positionY;
        public final float positionZ;
        public final float scaleX;
        public final float scaleY;
        public final float rotationDeg;
        public final float rotationXDeg;
        public final float rotationYDeg;
        public final float opacity;
        public final boolean flipX;
        public final boolean flipY;

        public TransformSample(
                long timeUs,
                long sourceLocalUs,
                float positionX,
                float positionY,
                float positionZ,
                float scaleX,
                float scaleY,
                float rotationDeg,
                float rotationXDeg,
                float rotationYDeg,
                float opacity,
                boolean flipX,
                boolean flipY
        ) {
            this.timeUs = timeUs;
            this.sourceLocalUs = sourceLocalUs;
            this.positionX = positionX;
            this.positionY = positionY;
            this.positionZ = positionZ;
            this.scaleX = scaleX;
            this.scaleY = scaleY;
            this.rotationDeg = rotationDeg;
            this.rotationXDeg = rotationXDeg;
            this.rotationYDeg = rotationYDeg;
            this.opacity = opacity;
            this.flipX = flipX;
            this.flipY = flipY;
        }
    }

    public static final class FilterSpec {
        public final float brightness;
        public final float contrast;
        public final float saturation;
        public final float warmth;
        public final float coolness;
        public final float blur;
        public final float sharpen;
        public final boolean blackAndWhite;

        public FilterSpec(
                float brightness,
                float contrast,
                float saturation,
                float warmth,
                float coolness,
                float blur,
                float sharpen,
                boolean blackAndWhite
        ) {
            this.brightness = brightness;
            this.contrast = contrast;
            this.saturation = saturation;
            this.warmth = warmth;
            this.coolness = coolness;
            this.blur = blur;
            this.sharpen = sharpen;
            this.blackAndWhite = blackAndWhite;
        }

        public FilterSpec(
                float brightness,
                float contrast,
                float saturation,
                float warmth,
                float coolness,
                boolean blackAndWhite
        ) {
            this(brightness, contrast, saturation, warmth, coolness, 0f, 0f, blackAndWhite);
        }

        public boolean isIdentity() {
            return Math.abs(brightness) < 0.005f
                    && Math.abs(contrast - 1f) < 0.005f
                    && Math.abs(saturation - 1f) < 0.005f
                    && Math.abs(warmth) < 0.005f
                    && Math.abs(coolness) < 0.005f
                    && blur < 0.005f
                    && sharpen < 0.005f
                    && !blackAndWhite;
        }
    }

    public static final class EffectRectSpec {
        public final boolean enabled;
        public final int colorArgb;
        public final float alpha;
        public final float size;
        public final float offsetX;
        public final float offsetY;
        public final String placement; // INSIDE, CENTER, OUTSIDE

        public EffectRectSpec(
                boolean enabled,
                int colorArgb,
                float alpha,
                float size,
                float offsetX,
                float offsetY,
                String placement
        ) {
            this.enabled = enabled;
            this.colorArgb = colorArgb;
            this.alpha = alpha;
            this.size = size;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.placement = placement;
        }
    }

    public static final class LayerSpec {
        public final String id;
        public final String type; // VIDEO, PHOTO, PNG, VECTOR, TEXT, DRAWING, AUDIO
        public final int trackIndex;
        public final long startTimeUs;
        public final long endTimeUs;
        public final String mediaUri;
        public final boolean useDemoArt;
        public final int accentColorArgb;
        public final boolean hasShapeMask;
        public final boolean hasEraserMask;
        public final float audioVolume;
        public final boolean audioMuted;
        public final float audioFadeInSec;
        public final float audioFadeOutSec;
        public final TransformSample baseTransform;
        public final List<TransformSample> samples;
        public final FilterSpec filter;
        public final EffectRectSpec shadow;
        public final EffectRectSpec border;
        public final EffectRectSpec stroke;
        public final String textAnimation; // NONE, FADE_IN, SLIDE, POP
        public final boolean hasSpeedEdit;

        public LayerSpec(
                String id,
                String type,
                int trackIndex,
                long startTimeUs,
                long endTimeUs,
                String mediaUri,
                boolean useDemoArt,
                int accentColorArgb,
                boolean hasShapeMask,
                boolean hasEraserMask,
                float audioVolume,
                boolean audioMuted,
                float audioFadeInSec,
                float audioFadeOutSec,
                TransformSample baseTransform,
                List<TransformSample> samples,
                FilterSpec filter,
                EffectRectSpec shadow,
                EffectRectSpec border,
                EffectRectSpec stroke,
                String textAnimation,
                boolean hasSpeedEdit
        ) {
            this.id = id;
            this.type = type;
            this.trackIndex = trackIndex;
            this.startTimeUs = startTimeUs;
            this.endTimeUs = endTimeUs;
            this.mediaUri = mediaUri;
            this.useDemoArt = useDemoArt;
            this.accentColorArgb = accentColorArgb;
            this.hasShapeMask = hasShapeMask;
            this.hasEraserMask = hasEraserMask;
            this.audioVolume = audioVolume;
            this.audioMuted = audioMuted;
            this.audioFadeInSec = audioFadeInSec;
            this.audioFadeOutSec = audioFadeOutSec;
            this.baseTransform = baseTransform;
            this.samples = samples;
            this.filter = filter;
            this.shadow = shadow;
            this.border = border;
            this.stroke = stroke;
            this.textAnimation = textAnimation != null ? textAnimation : "NONE";
            this.hasSpeedEdit = hasSpeedEdit;
        }

        public boolean hasMaskTexture() {
            return hasShapeMask || hasEraserMask;
        }

        public boolean isIdentityTransform() {
            if (!samples.isEmpty()) return false;
            return Math.abs(baseTransform.positionX) < 0.5f
                    && Math.abs(baseTransform.positionY) < 0.5f
                    && Math.abs(baseTransform.positionZ) < 0.5f
                    && Math.abs(baseTransform.scaleX - 1f) < 0.005f
                    && Math.abs(baseTransform.scaleY - 1f) < 0.005f
                    && Math.abs(baseTransform.rotationDeg) < 0.1f
                    && Math.abs(baseTransform.rotationXDeg) < 0.1f
                    && Math.abs(baseTransform.rotationYDeg) < 0.1f
                    && Math.abs(baseTransform.opacity - 1f) < 0.005f
                    && !baseTransform.flipX
                    && !baseTransform.flipY;
        }

        public TransformSample sampleAt(long timelineUs) {
            if (samples.isEmpty()) {
                long localUs = Math.max(0L, timelineUs - startTimeUs);
                return new TransformSample(
                        timelineUs, localUs,
                        baseTransform.positionX, baseTransform.positionY, baseTransform.positionZ,
                        baseTransform.scaleX, baseTransform.scaleY,
                        baseTransform.rotationDeg, baseTransform.rotationXDeg, baseTransform.rotationYDeg,
                        baseTransform.opacity, baseTransform.flipX, baseTransform.flipY
                );
            }
            if (timelineUs <= samples.get(0).timeUs) return samples.get(0);
            int last = samples.size() - 1;
            if (timelineUs >= samples.get(last).timeUs) return samples.get(last);

            // Binary search bracketing samples
            int lo = 0;
            int hi = last;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                long mt = samples.get(mid).timeUs;
                if (mt == timelineUs) return samples.get(mid);
                if (mt < timelineUs) lo = mid + 1;
                else hi = mid - 1;
            }
            TransformSample a = samples.get(Math.max(0, hi));
            TransformSample b = samples.get(Math.min(last, lo));
            long span = Math.max(1L, b.timeUs - a.timeUs);
            float t = Math.max(0f, Math.min(1f, (timelineUs - a.timeUs) / (float) span));
            long localUs = a.sourceLocalUs + Math.round((b.sourceLocalUs - a.sourceLocalUs) * (double) t);
            return new TransformSample(
                    timelineUs,
                    Math.max(0L, localUs),
                    lerp(a.positionX, b.positionX, t),
                    lerp(a.positionY, b.positionY, t),
                    lerp(a.positionZ, b.positionZ, t),
                    lerp(a.scaleX, b.scaleX, t),
                    lerp(a.scaleY, b.scaleY, t),
                    lerpAngle(a.rotationDeg, b.rotationDeg, t),
                    lerpAngle(a.rotationXDeg, b.rotationXDeg, t),
                    lerpAngle(a.rotationYDeg, b.rotationYDeg, t),
                    lerp(a.opacity, b.opacity, t),
                    t < 0.5f ? a.flipX : b.flipX,
                    t < 0.5f ? a.flipY : b.flipY
            );
        }

        private static float lerp(float a, float b, float t) {
            return a + (b - a) * t;
        }

        private static float lerpAngle(float a, float b, float t) {
            float delta = (b - a) % 360f;
            if (delta > 180f) delta -= 360f;
            if (delta < -180f) delta += 360f;
            return a + delta * t;
        }
    }

    public static final class BackgroundSpec {
        public final String mode; // SOLID_COLOR, SOLID_BLACK, TRANSPARENT, BLUR, IMAGE
        public final int colorArgb;
        public final float blurIntensity;
        public final String imageUri;
        public final String blurRefLayerId;

        public BackgroundSpec(
                String mode,
                int colorArgb,
                float blurIntensity,
                String imageUri,
                String blurRefLayerId
        ) {
            this.mode = mode;
            this.colorArgb = colorArgb;
            this.blurIntensity = blurIntensity;
            this.imageUri = imageUri;
            this.blurRefLayerId = blurRefLayerId;
        }
    }

    public final int schemaVersion;
    public final String projectId;
    public final String projectName;
    public final float aspectRatio;
    public final int previewFrameWidthPx;
    public final int previewFrameHeightPx;
    public final float displayDensity;
    public final long durationUs;
    public final BackgroundSpec background;
    public final List<LayerSpec> visualLayers;
    public final List<LayerSpec> audioLayers;

    private ProjectSnapshotJson(
            int schemaVersion,
            String projectId,
            String projectName,
            float aspectRatio,
            int previewFrameWidthPx,
            int previewFrameHeightPx,
            float displayDensity,
            long durationUs,
            BackgroundSpec background,
            List<LayerSpec> visualLayers,
            List<LayerSpec> audioLayers
    ) {
        this.schemaVersion = schemaVersion;
        this.projectId = projectId;
        this.projectName = projectName;
        this.aspectRatio = aspectRatio;
        this.previewFrameWidthPx = previewFrameWidthPx;
        this.previewFrameHeightPx = previewFrameHeightPx;
        this.displayDensity = displayDensity;
        this.durationUs = durationUs;
        this.background = background;
        this.visualLayers = visualLayers;
        this.audioLayers = audioLayers;
    }

    /**
     * Checks whether this project consists strictly of a single unedited video clip
     * with no effects, filters, masks, overlays, transforms, speed ramps, or separate audio tracks.
     * Eligible projects can use Direct Remux / Pass-through (PDF Page 16) for instant lossless export.
     */
    public boolean isDirectRemuxEligible() {
        if (visualLayers.size() != 1) return false;
        LayerSpec v = visualLayers.get(0);
        if (!"VIDEO".equalsIgnoreCase(v.type) || v.mediaUri == null) return false;
        if (v.startTimeUs > 50_000L) return false;
        if (v.hasMaskTexture() || v.hasSpeedEdit) return false;
        if (!v.filter.isIdentity() || !v.isIdentityTransform()) return false;
        if (v.shadow.enabled || v.border.enabled || v.stroke.enabled) return false;
        if (audioLayers.size() > 1) return false;
        if (audioLayers.size() == 1) {
            LayerSpec a = audioLayers.get(0);
            if (!a.id.equals(v.id)) return false;
            if (Math.abs(a.audioVolume - 1f) > 0.02f || a.audioFadeInSec > 0.01f || a.audioFadeOutSec > 0.01f) {
                return false;
            }
        }
        return true;
    }

    public static ProjectSnapshotJson fromJson(String jsonString) throws JSONException {
        JSONObject root = new JSONObject(jsonString);
        JSONObject obj = root.has("project") ? root.getJSONObject("project") : root;

        int schema = Math.max(1, obj.optInt("schemaVersion", 1));
        String id = obj.optString("id", "project");
        String name = obj.optString("name", "S5Project");
        float aspect = (float) Math.max(0.3, Math.min(3.0, obj.optDouble("aspectRatio", 9.0 / 16.0)));
        int previewW = Math.max(1, obj.optInt("previewFrameWidthPx", 1080));
        int previewH = Math.max(1, obj.optInt("previewFrameHeightPx", 1920));
        float density = (float) Math.max(1.0, obj.optDouble("displayDensity", 2.75));
        long durationUs = Math.max(1_000_000L, Math.min(5L * 60L * 1_000_000L, obj.optLong("durationUs", 5_000_000L)));

        JSONObject bgObj = obj.optJSONObject("background");
        BackgroundSpec bg = bgObj != null
                ? new BackgroundSpec(
                bgObj.optString("mode", "SOLID_BLACK"),
                (int) bgObj.optLong("colorArgb", 0xFF000000L),
                (float) Math.max(0.0, Math.min(1.0, bgObj.optDouble("blurIntensity", 0.6))),
                nullableString(bgObj, "imageUri"),
                nullableString(bgObj, "blurRefLayerId")
        )
                : new BackgroundSpec("SOLID_BLACK", 0xFF000000, 0f, null, null);

        List<LayerSpec> visuals = new ArrayList<>();
        List<LayerSpec> audios = new ArrayList<>();

        JSONArray layersArr = obj.optJSONArray("layers");
        if (layersArr != null) {
            for (int i = 0; i < layersArr.length(); i++) {
                JSONObject lo = layersArr.getJSONObject(i);
                if (lo.optBoolean("hidden", false)) continue;
                LayerSpec spec = parseLayer(lo);
                if ("AUDIO".equalsIgnoreCase(spec.type)) {
                    audios.add(spec);
                } else {
                    visuals.add(spec);
                    if ("VIDEO".equalsIgnoreCase(spec.type)
                            && spec.mediaUri != null
                            && !spec.audioMuted
                            && spec.audioVolume > 0.01f) {
                        audios.add(spec);
                    }
                }
            }
        }

        Collections.sort(visuals, Comparator.comparingInt(l -> l.trackIndex));
        Collections.sort(audios, (a, b) -> {
            int ap = "AUDIO".equalsIgnoreCase(a.type) ? 0 : 1;
            int bp = "AUDIO".equalsIgnoreCase(b.type) ? 0 : 1;
            if (ap != bp) return Integer.compare(ap, bp);
            return Integer.compare(a.trackIndex, b.trackIndex);
        });

        return new ProjectSnapshotJson(
                schema, id, name, aspect, previewW, previewH, density, durationUs, bg, visuals, audios
        );
    }

    private static LayerSpec parseLayer(JSONObject lo) throws JSONException {
        String id = lo.optString("id", "layer");
        String type = lo.optString("type", "PHOTO").toUpperCase();
        int trackIndex = lo.optInt("trackIndex", 0);
        long startUs = Math.max(0L, lo.optLong("startTimeUs", 0L));
        long endUs = Math.max(startUs + 50_000L, lo.optLong("endTimeUs", startUs + 5_000_000L));
        String mediaUri = nullableString(lo, "mediaUri");
        boolean useDemoArt = lo.optBoolean("useDemoArt", false);
        int accentArgb = (int) lo.optLong("accentColorArgb", 0xFF334155L);
        boolean hasShapeMask = lo.optBoolean("hasShapeMask", false);
        boolean hasEraserMask = lo.optBoolean("hasEraserMask", false);

        JSONObject aud = lo.optJSONObject("audio");
        float audioVol = aud != null ? (float) Math.max(0.0, Math.min(2.0, aud.optDouble("volume", 1.0))) : 1f;
        boolean audioMuted = aud != null && aud.optBoolean("muted", false);
        float fadeIn = aud != null ? (float) Math.max(0.0, aud.optDouble("fadeInSec", 0.0)) : 0f;
        float fadeOut = aud != null ? (float) Math.max(0.0, Math.min(30.0, aud.optDouble("fadeOutSec", 0.0))) : 0f;

        TransformSample baseT = parseTransform(lo.optJSONObject("baseTransform"), startUs, 0L);

        List<TransformSample> samples = new ArrayList<>();
        JSONArray sArr = lo.optJSONArray("samples");
        if (sArr != null) {
            for (int i = 0; i < sArr.length(); i++) {
                JSONObject so = sArr.getJSONObject(i);
                long tUs = so.optLong("t", startUs);
                long srcUs = so.optLong("src", Math.max(0L, tUs - startUs));
                samples.add(parseTransform(so, tUs, srcUs));
            }
        }

        JSONObject fo = lo.optJSONObject("filter");
        FilterSpec filter = fo != null
                ? new FilterSpec(
                (float) fo.optDouble("brightness", 0.0),
                (float) fo.optDouble("contrast", 1.0),
                (float) fo.optDouble("saturation", 1.0),
                (float) fo.optDouble("warmth", 0.0),
                (float) fo.optDouble("coolness", 0.0),
                (float) Math.max(0.0, Math.min(1.0, fo.optDouble("blur", 0.0))),
                (float) Math.max(0.0, Math.min(1.0, fo.optDouble("sharpen", 0.0))),
                fo.optBoolean("blackAndWhite", false)
        )
                : new FilterSpec(0f, 1f, 1f, 0f, 0f, 0f, 0f, false);

        EffectRectSpec shadow = parseEffect(lo.optJSONObject("shadow"));
        EffectRectSpec border = parseEffect(lo.optJSONObject("border"));
        EffectRectSpec stroke = parseEffect(lo.optJSONObject("stroke"));
        String textAnim = lo.optString("textAnimation", "NONE").toUpperCase();
        boolean hasSpeedEdit = lo.optBoolean("hasSpeedEdit", false);

        return new LayerSpec(
                id, type, trackIndex, startUs, endUs, mediaUri, useDemoArt, accentArgb,
                hasShapeMask, hasEraserMask, audioVol, audioMuted, fadeIn, fadeOut,
                baseT, samples, filter, shadow, border, stroke, textAnim, hasSpeedEdit
        );
    }

    private static TransformSample parseTransform(JSONObject o, long tUs, long srcUs) {
        if (o == null) {
            return new TransformSample(tUs, srcUs, 0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 1f, false, false);
        }
        return new TransformSample(
                tUs,
                srcUs,
                (float) o.optDouble("px", o.optDouble("positionX", 0.0)),
                (float) o.optDouble("py", o.optDouble("positionY", 0.0)),
                (float) o.optDouble("pz", o.optDouble("positionZ", 0.0)),
                (float) o.optDouble("sx", o.optDouble("scaleX", 1.0)),
                (float) o.optDouble("sy", o.optDouble("scaleY", 1.0)),
                (float) o.optDouble("rz", o.optDouble("rotationDeg", 0.0)),
                (float) o.optDouble("rx", o.optDouble("rotationXDeg", 0.0)),
                (float) o.optDouble("ry", o.optDouble("rotationYDeg", 0.0)),
                (float) Math.max(0.0, Math.min(1.0, o.optDouble("op", o.optDouble("opacity", 1.0)))),
                o.optBoolean("fx", o.optBoolean("flipX", false)),
                o.optBoolean("fy", o.optBoolean("flipY", false))
        );
    }

    private static EffectRectSpec parseEffect(JSONObject o) {
        if (o == null) return new EffectRectSpec(false, 0xFF000000, 0f, 0f, 0f, 0f, "OUTSIDE");
        return new EffectRectSpec(
                o.optBoolean("enabled", false),
                (int) o.optLong("colorArgb", 0xFF000000L),
                (float) Math.max(0.0, Math.min(1.0, o.optDouble("alpha", 1.0))),
                (float) Math.max(0.0, o.optDouble("size", 0.0)),
                (float) o.optDouble("offsetX", 0.0),
                (float) o.optDouble("offsetY", 0.0),
                o.optString("placement", "OUTSIDE").toUpperCase()
        );
    }

    private static String nullableString(JSONObject obj, String key) {
        if (!obj.has(key) || obj.isNull(key)) return null;
        String v = obj.optString(key, "");
        return v.isEmpty() ? null : v;
    }
}
