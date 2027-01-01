# PremiumCamera

An Android camera app project built with Kotlin, Jetpack Compose and CameraX.

## Current baseline

- Live rear/front camera preview
- Still photo capture to Pictures/PremiumCamera
- Video recording to Movies/PremiumCamera (microphone permission is requested only when video recording starts)
- Tap-to-focus and pinch-to-zoom
- Animated 0.5x / 1x / 2x quick zoom controls when those ratios are supported
- Still-photo flash and video torch when the active rear camera exposes a flash unit
- CameraX-managed logical camera zoom; custom physical-lens transitions are not implemented yet

## Build setup

The existing Gradle wrapper, Android Gradle Plugin, Kotlin, Compose BOM, and catalog versions are retained. CameraX dependencies are added through the existing cameraX version entry in gradle/libs.versions.toml.

Open the repository root in Android Studio and sync Gradle. Run on a physical Android device for meaningful camera testing.

## Next engineering step

Inspect Camera2 camera characteristics on the Galaxy A56 and record the logical/physical camera topology before designing the custom 0.5x-to-1x transition. See docs/CAMERA_ZOOM_RESEARCH.md.

## Known testing limitation

The repository changes are source-level implementation work. The app has not yet been built or exercised on a connected Galaxy A56 in this session.
