package com.example.core.registry

/**
 * Metadata record describing a single isolated module/component in S5 Editor.
 *
 * Used as a single-source-of-truth index so any developer or tooling can locate
 * a component, understand its role, and check its exact links before editing.
 */
data class ComponentDescriptor(
    val id: String,
    val name: String,
    val category: ComponentCategory,
    val sourcePath: String,
    val purpose: String,
    val linkedTo: List<String> = emptyList(),
    val iconGroup: String? = null
)

enum class ComponentCategory {
    PLATFORM_CONFIG,
    UI_ICON_SYSTEM,
    APP_SCREEN,
    EDITOR_TOOL,
    PANEL,
    GRAPH_AND_AUDIO,
    CORE_ENGINE,
    STORAGE
}

/**
 * Centralized Component Registry for S5 Editor.
 * Every major component, its exact file path, responsibility, links, and icon group
 * are indexed here for one-shot lookup and isolated maintenance.
 */
object AppComponentRegistry {

    val entries: List<ComponentDescriptor> = listOf(
        // --- Platform, Build & Release Control ---
        ComponentDescriptor(
            id = "version_control",
            name = "Single Version & Dependency Control",
            category = ComponentCategory.PLATFORM_CONFIG,
            sourcePath = "gradle/libs.versions.toml",
            purpose = "Central control for compileSdk, targetSdk, minSdk, versionCode, versionName, AGP, Kotlin, and all library/security versions.",
            linkedTo = listOf("app/build.gradle.kts")
        ),
        ComponentDescriptor(
            id = "gradle_perf",
            name = "Build Speed & Cache Config",
            category = ComponentCategory.PLATFORM_CONFIG,
            sourcePath = "gradle.properties",
            purpose = "Enables Gradle build cache, parallel execution, VFS watch, and Kotlin incremental classpath snapshots.",
            linkedTo = listOf("app/build.gradle.kts")
        ),
        ComponentDescriptor(
            id = "android_compat",
            name = "Android OS Compatibility Bridge",
            category = ComponentCategory.PLATFORM_CONFIG,
            sourcePath = "app/src/main/java/com/example/core/platform/AndroidPlatformCompat.kt",
            purpose = "Isolates ALL Build.VERSION.SDK_INT checks (hardware bitmaps, MediaStore scoped storage/trash, MediaCodec flags, scaled frames, AGSL shaders).",
            linkedTo = listOf("source_media_resolver", "emboss_engine", "depth_engine", "eraser_renderer")
        ),

        // --- Icon System ---
        ComponentDescriptor(
            id = "icon_registry",
            name = "Central Icon Registry",
            category = ComponentCategory.UI_ICON_SYSTEM,
            sourcePath = "app/src/main/java/com/example/ui/icons/AppIcons.kt",
            purpose = "Single source-code registry for ALL 74 app icons grouped by component; edit one line here to swap any icon globally.",
            linkedTo = listOf("home_screen", "editor_screen", "settings_screen", "option_panels", "graphs_screen", "audio_fx_screen")
        ),

        // --- Screens ---
        ComponentDescriptor(
            id = "main_activity",
            name = "App Entry & Navigation Host",
            category = ComponentCategory.APP_SCREEN,
            sourcePath = "app/src/main/java/com/example/MainActivity.kt",
            purpose = "Edge-to-edge host routing between Home, Editor, and Settings using EditorViewModel state.",
            linkedTo = listOf("home_screen", "editor_screen", "settings_screen", "theme_system"),
            iconGroup = "AppIcons.Common"
        ),
        ComponentDescriptor(
            id = "home_screen",
            name = "Home / Projects Screen",
            category = ComponentCategory.APP_SCREEN,
            sourcePath = "app/src/main/java/com/example/features/home/HomeScreen.kt",
            purpose = "Project list, creation, sorting, renaming, and multi-select delete.",
            linkedTo = listOf("features/home/tools/*", "project_repository", "project_settings_panel"),
            iconGroup = "AppIcons.Home"
        ),
        ComponentDescriptor(
            id = "editor_screen",
            name = "Main Editor Workspace",
            category = ComponentCategory.APP_SCREEN,
            sourcePath = "app/src/main/java/com/example/features/editor/EditorScreen.kt",
            purpose = "Coordinates live preview canvas, timeline bar, toolbar tools, and floating option panels.",
            linkedTo = listOf("editor_viewmodel", "canvas_preview", "timeline_bar", "option_panels", "editor_tools"),
            iconGroup = "AppIcons.Editor"
        ),
        ComponentDescriptor(
            id = "editor_viewmodel",
            name = "Editor State & Actions ViewModel",
            category = ComponentCategory.APP_SCREEN,
            sourcePath = "app/src/main/java/com/example/features/editor/EditorViewModel.kt",
            purpose = "Single reactive state holder for projects, layers, undo/redo, keyframes, curves, speed, and audio FX.",
            linkedTo = listOf("project_repository", "source_media_resolver", "keyframe_services")
        ),
        ComponentDescriptor(
            id = "settings_screen",
            name = "Settings Screen",
            category = ComponentCategory.APP_SCREEN,
            sourcePath = "app/src/main/java/com/example/features/settings/SettingsScreen.kt",
            purpose = "Theme mode, object duration, timeline speed/sensitivity, and reset preferences.",
            linkedTo = listOf("editor_viewmodel", "theme_system"),
            iconGroup = "AppIcons.Common"
        ),

        // --- Editor Sub-Components ---
        ComponentDescriptor(
            id = "canvas_preview",
            name = "Canvas Preview & Gestures",
            category = ComponentCategory.EDITOR_TOOL,
            sourcePath = "app/src/main/java/com/example/features/editor/CanvasPreviewSection.kt",
            purpose = "Renders multi-layer preview, video surface, selection handles, masks, and drawing overlays.",
            linkedTo = listOf("CanvasGestureController.kt", "VideoLayerSurface.kt", "SelectionOverlay.kt", "MaskCanvasOverlay.kt"),
            iconGroup = "AppIcons.Media"
        ),
        ComponentDescriptor(
            id = "timeline_bar",
            name = "Timeline & Track Controls",
            category = ComponentCategory.EDITOR_TOOL,
            sourcePath = "app/src/main/java/com/example/features/editor/TimelineBarSection.kt",
            purpose = "Layer tracks, clip scrubbing, mute/visibility/lock toggles, and keyframe markers.",
            linkedTo = listOf("TimelineClipViews.kt", "features/editor/tools/*"),
            iconGroup = "AppIcons.AudioAndSpeed"
        ),
        ComponentDescriptor(
            id = "editor_tools",
            name = "Isolated Editor Toolbar Tools",
            category = ComponentCategory.EDITOR_TOOL,
            sourcePath = "app/src/main/java/com/example/features/editor/tools/",
            purpose = "Self-contained micro-tools (PlayPause, Undo, Redo, Split, Delete, Keyframe glyph, Curve glyph, Fullscreen).",
            linkedTo = listOf("editor_screen", "icon_registry"),
            iconGroup = "AppIcons.Editor"
        ),
        ComponentDescriptor(
            id = "eraser_renderer",
            name = "Layer Eraser & Color-Key Renderer",
            category = ComponentCategory.EDITOR_TOOL,
            sourcePath = "app/src/main/java/com/example/features/editor/LayerEraserMaskRenderer.kt",
            purpose = "Stroke eraser and AGSL color-key RenderEffect shader (API 33+ guarded via AndroidPlatformCompat).",
            linkedTo = listOf("android_compat", "audio_fx_screen")
        ),

        // --- Panels ---
        ComponentDescriptor(
            id = "option_panels",
            name = "Editor Option Panels Host",
            category = ComponentCategory.PANEL,
            sourcePath = "app/src/main/java/com/example/features/panels/OptionPanelContent.kt",
            purpose = "Routes active editing mode to its isolated panel tool under features/panels/tools/.",
            linkedTo = listOf("features/panels/tools/*", "project_settings_panel"),
            iconGroup = "AppIcons"
        ),
        ComponentDescriptor(
            id = "project_settings_panel",
            name = "Project Settings Panel",
            category = ComponentCategory.PANEL,
            sourcePath = "app/src/main/java/com/example/features/panels/ProjectSettingsPanel.kt",
            purpose = "Create-project configuration, aspect ratio, and canvas background settings UI.",
            linkedTo = listOf("editor_viewmodel"),
            iconGroup = "AppIcons.Common"
        ),

        // --- Audio FX ---
        ComponentDescriptor(
            id = "audio_fx_screen",
            name = "Eraser Mask Screen",
            category = ComponentCategory.GRAPH_AND_AUDIO,
            sourcePath = "app/src/main/java/com/example/features/audiofx/AudioFxAndEraserScreens.kt",
            purpose = "Interactive eraser mask workspace (dead Audio FX/EQ overlays removed).",
            linkedTo = listOf("eraser_renderer", "editor_viewmodel"),
            iconGroup = "AppIcons.Common"
        ),

        // --- Core Engines & Services ---
        ComponentDescriptor(
            id = "keyframe_services",
            name = "Keyframe, Curve & Transform Services",
            category = ComponentCategory.CORE_ENGINE,
            sourcePath = "app/src/main/java/com/example/core/service/",
            purpose = "Pure Kotlin math/history services for keyframes, Bezier curves, speed curves, masks, and dials.",
            linkedTo = listOf("core/model/EditorModels.kt", "editor_viewmodel")
        ),
        ComponentDescriptor(
            id = "theme_system",
            name = "Theme & Design Tokens",
            category = ComponentCategory.UI_ICON_SYSTEM,
            sourcePath = "app/src/main/java/com/example/ui/theme/Theme.kt",
            purpose = "Central Material 3 palette, typography, colors, and light/dark theme tokens.",
            linkedTo = listOf("main_activity", "ui/components/*")
        ),

        // --- Storage ---
        ComponentDescriptor(
            id = "project_repository",
            name = "Project Repository",
            category = ComponentCategory.STORAGE,
            sourcePath = "app/src/main/java/com/example/core/storage/ProjectRepository.kt",
            purpose = "Local persistence for editor projects and user preferences.",
            linkedTo = listOf("core/model/EditorModels.kt", "editor_viewmodel")
        ),
        ComponentDescriptor(
            id = "source_media_resolver",
            name = "Source Media Resolver",
            category = ComponentCategory.STORAGE,
            sourcePath = "app/src/main/java/com/example/core/storage/SourceMediaResolver.kt",
            purpose = "Resolves content URIs, files, and trashed/hidden MediaStore media using AndroidPlatformCompat.",
            linkedTo = listOf("android_compat", "editor_viewmodel", "export_engine")
        ),
        ComponentDescriptor(
            id = "export_engine",
            name = "MP4 Export Engine (HEVC + AAC)",
            category = ComponentCategory.CORE_ENGINE,
            sourcePath = "app/src/main/java/com/example/core/export/",
            purpose = "Dual-track MP4 muxer with MediaTek c2.mtk.hevc.encoder (HEVC Main / High Tier L5, COLOR_FormatSurface) and c2.android.aac.encoder (AAC 48kHz Stereo 192kbps).",
            linkedTo = listOf("android_compat", "source_media_resolver", "export_panel", "editor_viewmodel")
        ),
        ComponentDescriptor(
            id = "export_panel",
            name = "Export MP4 Panel",
            category = ComponentCategory.PANEL,
            sourcePath = "app/src/main/java/com/example/features/panels/ExportPanel.kt",
            purpose = "Locked MP4 HEVC + AAC specification cards, 720p/1080p, 30/60 FPS, 7.5–25 Mbps controls, progress ring, and Gallery save/share actions.",
            linkedTo = listOf("export_engine", "editor_viewmodel"),
            iconGroup = "AppIcons.Media"
        )
    )

    fun findById(id: String): ComponentDescriptor? = entries.firstOrNull { it.id == id }
}
