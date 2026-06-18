# Portal Camera Sample App

A specialized Android application for Meta Portal touch and TV devices, demonstrating advanced camera features using CameraX and OpenGL ES 2.0. This sample features real-time color filters and split-mirror effects applied to both the live preview and video recordings.

## Features

- **Real-time OpenGL Filters:** High-performance color matrix transformations including Grayscale, Sepia, Cool, Warm, Vivid, and Negative.
- **Split-Mirror Effects:** Creative vertical and horizontal split-screen mirror modes.
- **CameraX Integration:** Seamless handling of camera lifecycle, preview, and high-quality image/video capture.
- **Filtered Video Recording:** Custom processing pipeline that applies the selected GL effects to saved video files.
- **Portal Optimized UI:** Material 3 interface designed for Portal's landscape-first tabletop and TV displays, including timer controls and focus-friendly touch targets.

## Quick Start with AI Tooling

The easiest way to develop for Portal is with the **portal** skill from [hzdb](https://github.com/meta-quest/agentic-tools). It provides your AI coding tool with deep knowledge of Portal-specific hardware constraints and design requirements:

```bash
npx -y @meta-quest/hzdb --version     # Install hzdb (requires Node.js 20+)
hzdb mcp install <your-tool>           # Connect to your AI coding tool
```

## Project Structure

- `app/src/main/java/com/meta/portal/sampleapp/`
  - `MainActivity.kt` - Main entry point using Jetpack Compose.
  - `CameraSection.kt` - Primary UI component managing camera state, timer, and filter selection.
  - `CameraGLSurfaceView.kt` - Custom GLSurfaceView renderer that applies filters and mirror effects in a single GLSL pass.
  - `VideoFilterProcessor.kt` - Handles applying the OpenGL effects to video recordings.
  - `Effect.kt` - Definitions for available visual effects.
- `app/src/main/res/` - Android resources, including strings and launcher icons optimized for Portal (512x512px).

## Getting Started

1. **Hardware Setup:** Enable ADB on your Portal device and connect via USB-C.
2. **Build:**
   ```bash
   ./gradlew assembleDebug
   ```
3. **Deploy:**
   ```bash
   adb install app/build/outputs/apk/debug/app-debug.apk
   ```

## Portal Platform Constraints

- **No GMS:** Use non-Google alternatives for services like maps or push notifications.
- **Landscape First:** All Portal devices are landscape-oriented.
- **Top Overlay:** Reserve the top 64dp for the system overlay (use `Scaffold` or appropriate padding).
- **TV Support:** Portal TV requires `LEANBACK_LAUNCHER` and robust D-pad navigation support.

## References

- [Portal Development Documentation](https://developers.meta.com/horizon/documentation/android-apps/portal-development/)
- [Design Requirements](https://developers.meta.com/horizon/documentation/android-apps/portal-design-requirements)
- [CameraX Documentation](https://developer.android.com/training/camerax)

## License

This project is licensed under the MIT License - see the [LICENSE](LICENSE) file for details.
