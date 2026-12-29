package com.example.core.export.gles32;

import android.opengl.GLES32;

/**
 * Pure GLSL ES 3.20 shader suite for zero-readback GPU compositing:
 * <ul>
 *     <li>External OES video shader ({@code samplerExternalOES}) with 3D MVP, center-crop UV, color grading, and alpha mask</li>
 *     <li>2D RGBA texture shader ({@code sampler2D}) with 3D MVP, center-crop UV, color grading, and alpha mask</li>
 *     <li>Solid/shadow/border/stroke SDF shader</li>
 *     <li>Separable 2-pass GPU Gaussian blur shader</li>
 * </ul>
 */
public final class GlEs32Shaders {

    public static final String VERT_QUAD_3D =
            "#version 320 es\n"
                    + "precision highp float;\n"
                    + "layout(location = 0) in vec4 aPosition;\n"
                    + "layout(location = 1) in vec2 aTexCoord;\n"
                    + "uniform mat4 uMvpMatrix;\n"
                    + "uniform mat4 uTexMatrix;\n"
                    + "uniform vec4 uUvCrop;\n" // xy = scale, zw = offset
                    + "out vec2 vTexCoord;\n"
                    + "out vec2 vMaskCoord;\n"
                    + "void main() {\n"
                    + "    gl_Position = uMvpMatrix * aPosition;\n"
                    + "    vec2 cropped = aTexCoord * uUvCrop.xy + uUvCrop.zw;\n"
                    + "    vTexCoord = (uTexMatrix * vec4(cropped, 0.0, 1.0)).xy;\n"
                    + "    vMaskCoord = aTexCoord;\n"
                    + "}\n";

    private static final String COLOR_GRADE_BLOCK =
            "    vec3 rgb = c.rgb;\n"
                    + "    if (uBlackAndWhite > 0.5) {\n"
                    + "        float lum = dot(rgb, vec3(0.2126, 0.7152, 0.0722));\n"
                    + "        rgb = vec3(lum);\n"
                    + "    } else if (abs(uSaturation - 1.0) > 0.004) {\n"
                    + "        float lum = dot(rgb, vec3(0.2126, 0.7152, 0.0722));\n"
                    + "        rgb = mix(vec3(lum), rgb, uSaturation);\n"
                    + "    }\n"
                    + "    rgb = (rgb - 0.5) * uContrast + 0.5 + uBrightness;\n"
                    + "    rgb.r += uWarmShift;\n"
                    + "    rgb.b += uCoolShift;\n"
                    + "    rgb = clamp(rgb, 0.0, 1.0);\n";

    private static String blurSharpenSampleBlock(String samplerName) {
        return "    vec4 c = texture(" + samplerName + ", vTexCoord);\n"
                + "    if (uBlur > 0.01) {\n"
                + "        vec2 r = uTexelSize * (1.0 + uBlur * 6.0);\n"
                + "        vec4 acc = c * 0.22;\n"
                + "        acc += texture(" + samplerName + ", vTexCoord + vec2( r.x,  0.0)) * 0.12;\n"
                + "        acc += texture(" + samplerName + ", vTexCoord + vec2(-r.x,  0.0)) * 0.12;\n"
                + "        acc += texture(" + samplerName + ", vTexCoord + vec2( 0.0,  r.y)) * 0.12;\n"
                + "        acc += texture(" + samplerName + ", vTexCoord + vec2( 0.0, -r.y)) * 0.12;\n"
                + "        acc += texture(" + samplerName + ", vTexCoord + vec2( r.x,  r.y) * 0.75) * 0.075;\n"
                + "        acc += texture(" + samplerName + ", vTexCoord + vec2(-r.x,  r.y) * 0.75) * 0.075;\n"
                + "        acc += texture(" + samplerName + ", vTexCoord + vec2( r.x, -r.y) * 0.75) * 0.075;\n"
                + "        acc += texture(" + samplerName + ", vTexCoord + vec2(-r.x, -r.y) * 0.75) * 0.075;\n"
                + "        c = acc;\n"
                + "    } else if (uSharpen > 0.01) {\n"
                + "        vec2 r = uTexelSize * 1.15;\n"
                + "        vec3 n = texture(" + samplerName + ", vTexCoord + vec2( 0.0,  r.y)).rgb;\n"
                + "        vec3 s = texture(" + samplerName + ", vTexCoord + vec2( 0.0, -r.y)).rgb;\n"
                + "        vec3 e = texture(" + samplerName + ", vTexCoord + vec2( r.x,  0.0)).rgb;\n"
                + "        vec3 w = texture(" + samplerName + ", vTexCoord + vec2(-r.x,  0.0)).rgb;\n"
                + "        vec3 edge = c.rgb * 4.0 - (n + s + e + w);\n"
                + "        c.rgb = clamp(c.rgb + edge * (uSharpen * 0.55), 0.0, 1.0);\n"
                + "    }\n";
    }

    public static final String FRAG_TEX_2D =
            "#version 320 es\n"
                    + "precision highp float;\n"
                    + "in vec2 vTexCoord;\n"
                    + "in vec2 vMaskCoord;\n"
                    + "uniform sampler2D uTexture;\n"
                    + "uniform sampler2D uMaskTexture;\n"
                    + "uniform float uHasMask;\n"
                    + "uniform float uFlipMaskY;\n"
                    + "uniform float uOpacity;\n"
                    + "uniform float uBrightness;\n"
                    + "uniform float uContrast;\n"
                    + "uniform float uSaturation;\n"
                    + "uniform float uWarmShift;\n"
                    + "uniform float uCoolShift;\n"
                    + "uniform float uBlackAndWhite;\n"
                    + "uniform float uBlur;\n"
                    + "uniform float uSharpen;\n"
                    + "uniform vec2 uTexelSize;\n"
                    + "out vec4 fragColor;\n"
                    + "void main() {\n"
                    + blurSharpenSampleBlock("uTexture")
                    + COLOR_GRADE_BLOCK
                    + "    vec2 mUv = vec2(vMaskCoord.x, uFlipMaskY > 0.5 ? (1.0 - vMaskCoord.y) : vMaskCoord.y);\n"
                    + "    float maskA = (uHasMask > 0.5) ? texture(uMaskTexture, mUv).a : 1.0;\n"
                    + "    float a = c.a * uOpacity * maskA;\n"
                    + "    fragColor = vec4(rgb, a);\n"
                    + "}\n";

    public static final String FRAG_TEX_OES =
            "#version 320 es\n"
                    + "#extension GL_OES_EGL_image_external_essl3 : require\n"
                    + "precision highp float;\n"
                    + "in vec2 vTexCoord;\n"
                    + "in vec2 vMaskCoord;\n"
                    + "uniform samplerExternalOES uOesTexture;\n"
                    + "uniform sampler2D uMaskTexture;\n"
                    + "uniform float uHasMask;\n"
                    + "uniform float uFlipMaskY;\n"
                    + "uniform float uOpacity;\n"
                    + "uniform float uBrightness;\n"
                    + "uniform float uContrast;\n"
                    + "uniform float uSaturation;\n"
                    + "uniform float uWarmShift;\n"
                    + "uniform float uCoolShift;\n"
                    + "uniform float uBlackAndWhite;\n"
                    + "uniform float uBlur;\n"
                    + "uniform float uSharpen;\n"
                    + "uniform vec2 uTexelSize;\n"
                    + "out vec4 fragColor;\n"
                    + "void main() {\n"
                    + blurSharpenSampleBlock("uOesTexture")
                    + COLOR_GRADE_BLOCK
                    + "    vec2 mUv = vec2(vMaskCoord.x, uFlipMaskY > 0.5 ? (1.0 - vMaskCoord.y) : vMaskCoord.y);\n"
                    + "    float maskA = (uHasMask > 0.5) ? texture(uMaskTexture, mUv).a : 1.0;\n"
                    + "    float a = c.a * uOpacity * maskA;\n"
                    + "    fragColor = vec4(rgb, a);\n"
                    + "}\n";

    public static final String FRAG_SOLID_RECT =
            "#version 320 es\n"
                    + "precision highp float;\n"
                    + "in vec2 vMaskCoord;\n"
                    + "uniform vec4 uColor;\n"
                    + "uniform float uOpacity;\n"
                    + "uniform float uFeather;\n"
                    + "uniform float uMode;\n" // 0 = filled/soft shadow, 1 = stroke/border ring
                    + "uniform float uBorderThickness;\n" // normalized half-size space
                    + "out vec4 fragColor;\n"
                    + "void main() {\n"
                    + "    vec2 d = abs(vMaskCoord - vec2(0.5)) * 2.0;\n"
                    + "    float edge = max(d.x, d.y);\n"
                    + "    float a;\n"
                    + "    if (uMode > 0.5) {\n"
                    + "        float inner = clamp(1.0 - uBorderThickness, 0.0, 1.0);\n"
                    + "        float soft = max(0.002, uFeather);\n"
                    + "        a = smoothstep(inner - soft, inner, edge) * (1.0 - smoothstep(1.0, 1.0 + soft, edge));\n"
                    + "    } else if (uFeather > 0.001) {\n"
                    + "        a = 1.0 - smoothstep(1.0 - uFeather, 1.0, edge);\n"
                    + "    } else {\n"
                    + "        a = 1.0;\n"
                    + "    }\n"
                    + "    fragColor = vec4(uColor.rgb, uColor.a * uOpacity * a);\n"
                    + "}\n";

    public static final String FRAG_GAUSSIAN_BLUR =
            "#version 320 es\n"
                    + "precision highp float;\n"
                    + "in vec2 vTexCoord;\n"
                    + "uniform sampler2D uTexture;\n"
                    + "uniform vec2 uDirection;\n" // (1/w, 0) or (0, 1/h)
                    + "uniform float uRadius;\n"
                    + "out vec4 fragColor;\n"
                    + "void main() {\n"
                    + "    vec4 acc = texture(uTexture, vTexCoord) * 0.227027;\n"
                    + "    vec2 step1 = uDirection * (1.384615 * uRadius);\n"
                    + "    vec2 step2 = uDirection * (3.230769 * uRadius);\n"
                    + "    acc += texture(uTexture, vTexCoord + step1) * 0.316216;\n"
                    + "    acc += texture(uTexture, vTexCoord - step1) * 0.316216;\n"
                    + "    acc += texture(uTexture, vTexCoord + step2) * 0.070270;\n"
                    + "    acc += texture(uTexture, vTexCoord - step2) * 0.070270;\n"
                    + "    fragColor = acc;\n"
                    + "}\n";

    public static int compileProgram(String vertexSrc, String fragmentSrc) {
        int vs = compileShader(GLES32.GL_VERTEX_SHADER, vertexSrc);
        int fs = compileShader(GLES32.GL_FRAGMENT_SHADER, fragmentSrc);
        int program = GLES32.glCreateProgram();
        GLES32.glAttachShader(program, vs);
        GLES32.glAttachShader(program, fs);
        GLES32.glLinkProgram(program);
        int[] linked = new int[1];
        GLES32.glGetProgramiv(program, GLES32.GL_LINK_STATUS, linked, 0);
        GLES32.glDeleteShader(vs);
        GLES32.glDeleteShader(fs);
        if (linked[0] == 0) {
            String log = GLES32.glGetProgramInfoLog(program);
            GLES32.glDeleteProgram(program);
            throw new IllegalStateException("GLSL ES 3.20 program link failed: " + log);
        }
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES32.glCreateShader(type);
        GLES32.glShaderSource(shader, source);
        GLES32.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES32.glGetShaderiv(shader, GLES32.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String log = GLES32.glGetShaderInfoLog(shader);
            GLES32.glDeleteShader(shader);
            throw new IllegalStateException("GLSL ES 3.20 shader compile failed ("
                    + (type == GLES32.GL_VERTEX_SHADER ? "VERT" : "FRAG") + "): " + log);
        }
        return shader;
    }

    private GlEs32Shaders() {
    }
}
