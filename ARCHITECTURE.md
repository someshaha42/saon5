# S5 Editor — Architecture & Single-Point Control Map

This document is the fast-lookup blueprint for **S5 Editor**. Any developer or build platform can read this file first to immediately locate any component, understand its links, and make isolated updates safely.

## Quick Single-File Update Guide

| What you want to change | Single file to edit | Impact |
| --- | --- | --- |
| **New Android OS version** (`compileSdk`, `targetSdk`, `minSdk`) | `gradle/libs.versions.toml` (`[versions]`) | Automatic across `app/build.gradle.kts` |
| **Android OS behavior / API guards** (`SDK_INT` checks, MediaStore, AGSL, codecs) | `app/src/main/java/com/example/core/platform/AndroidPlatformCompat.kt` | Isolated; zero edits in feature/export files |
| **App Release / Build version** (`versionCode`, `versionName`) | `gradle/libs.versions.toml` (`[versions]`) | Automatic APK metadata update |
| **Security / Library updates** (Compose, Media3, Coil, Coroutines, etc.) | `gradle/libs.versions.toml` (`[versions]`) | Single-file bump; cached incremental rebuild |
| **Build speed / Cache settings** | `gradle.properties` | Parallel, build cache, VFS watch, Kotlin incremental |
| **ANY icon in the app** (Home, Editor, Timeline, Text, Drawing, Effects, Audio, Export) | `app/src/main/java/com/example/ui/icons/AppIcons.kt` | Instant global swap from source code (0 scattered `Icons.*` in UI) |
| **Theme colors / Typography** | `app/src/main/java/com/example/ui/theme/Theme.kt` | Centralized M3 design tokens |
| **Component index & links in code** | `app/src/main/java/com/example/core/registry/AppComponentRegistry.kt` | Typed registry mapping IDs → paths → links → icon groups |

---

## Fast Build & APK Output

- **Build command**: `./gradlew :app:assembleDebug`
- **APK output**: `app/build/outputs/apk/debug/app-debug.apk`
- **Enabled optimizations** (`gradle.properties`):
  - `org.gradle.parallel=true`
  - `org.gradle.caching=true`
  - `org.gradle.vfs.watch=true`
  - `kotlin.incremental=true`
  - `kotlin.incremental.useClasspathSnapshot=true`
  - `kotlin.parallel.tasks.in.project=true`
- **Note**: Cold first-time builds download dependencies and compile everything once; subsequent component edits recompile incrementally in seconds because tools, panels, engines, icons, and platform compatibility are isolated.

---

## Component Isolation Map

### 1. Platform & Entry
- `MainActivity.kt` — Edge-to-edge host switching between `HOME`, `EDITOR`, and `SETTINGS`.
- `S5EditorApplication.kt` — Registers Coil `VideoFrameDecoder`.
- `core/platform/AndroidPlatformCompat.kt` — **ALL** Android API-level guards (API 26–36+).
- `core/registry/AppComponentRegistry.kt` — Machine-readable index of components & links.

### 2. UI System
- `ui/icons/AppIcons.kt` — **ALL** 74 app icons grouped by component (`Common`, `Home`, `Editor`, `Media`, `Text`, `DrawingAndMask`, `EffectsAndDepth`, `AudioAndSpeed`).
- `ui/theme/Theme.kt` — Colors, typography, and light/dark theme tokens.
- `ui/components/` — Reusable controls (`AspectRatioControls.kt`, `NeumorphicComponents.kt`, `PuffyComponents.kt`).

### 3. Feature Modules (isolated — editing one does not disturb others)
| Feature | Path | Linked To | Icon Group |
| --- | --- | --- | --- |
| Home Screen | `features/home/HomeScreen.kt` + `features/home/tools/` | `ProjectRepository`, `ProjectSettingsExportPanel` | `AppIcons.Home` |
| Editor Screen | `features/editor/EditorScreen.kt` | `EditorViewModel`, `CanvasPreviewSection`, `TimelineBarSection`, `OptionPanelContent` | `AppIcons.Editor` |
| Editor State | `features/editor/EditorViewModel.kt` | `core/model`, `core/service`, `core/storage`, `core/export` | — |
| Canvas & Masks | `features/editor/CanvasPreviewSection.kt`, `LayerMaskRenderer.kt`, `LayerEraserMaskRenderer.kt` | `AndroidPlatformCompat` (AGSL shader guard) | `AppIcons.Media` |
| Timeline & Tools | `features/editor/TimelineBarSection.kt` + `features/editor/tools/` | `EditorScreen` | `AppIcons.Editor`, `AppIcons.AudioAndSpeed` |
| Option Panels | `features/panels/OptionPanelContent.kt` + `features/panels/tools/` | Each tool panel is a standalone file (Media, Transform, Text, Mask, Drawing, Shadow, Effect, Filter, Speed, Curve, Volume) | `AppIcons.*` |
| Export & Project Panel | `features/panels/ProjectSettingsExportPanel.kt` | `AppExportManager`, `AspectRatioControls` | `AppIcons.Media` |
| Curve & Speed Graphs | `features/graphs/CurveAndSpeedGraphScreens.kt` | `core/service/ClipSpeedCurveService.kt`, `KeyframeGraphService.kt` | `AppIcons.AudioAndSpeed` |
| Audio FX & Eraser | `features/audiofx/AudioFxAndEraserScreens.kt` | `LayerEraserMaskRenderer.kt`, `EditorViewModel` | `AppIcons.Common`, `AppIcons.EffectsAndDepth` |
| Settings | `features/settings/SettingsScreen.kt` | `EditorViewModel`, `Theme.kt` | `AppIcons.Common` |
| Drawing Engine | `features/drawing/` | `DrawingPanelTool.kt` | `AppIcons.DrawingAndMask` |

### 4. Core Engines & Data
| Engine / Module | Path | Linked To |
| --- | --- | --- |
| Models | `core/model/EditorModels.kt` | All features & services |
| Depth / Shadow Adapter | `core/depth/` | Lightweight Android `Canvas`/`ColorMatrix` (custom CPU pixel engines removed) |
| Emboss Adapter | `core/emboss/` | Lightweight Android `Canvas`/`ColorMatrix` (custom CPU height-map engines removed) |
| Unified Effects Adapter | `core/effects/` | Lightweight Android `Canvas`/`ColorMatrix` (custom CPU pixel renderers removed) |
| Math & Keyframe Services | `core/service/` | Pure Kotlin; isolated & unit-tested |
| Storage & Media Resolver | `core/storage/` | `AndroidPlatformCompat` (MediaStore trash/URI guard) |
| Export Pipeline | `core/export/` | Pure Jetpack Media3 `Transformer` + standard Android `MediaCodec`/`MediaMetadataRetriever`/`MediaMuxer`/`MediaStore` (custom GL/SoC/audio/YUV engines removed) |

---

## Stability Checklist for Future Updates
1. Edit **only** the single target file (or `libs.versions.toml` / `AndroidPlatformCompat.kt` / `AppIcons.kt`).
2. Keep `signingConfigs`, `buildTypes`, `namespace`, and `applicationId` in `app/build.gradle.kts` unchanged.
3. Run `./gradlew :app:testDebugUnitTest` and `./gradlew :app:assembleDebug` to verify zero regressions.
