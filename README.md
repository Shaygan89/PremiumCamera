# PremiumCamera

An Android camera app project built with Kotlin, Jetpack Compose and CameraX.

## Current camera features

- Live rear/front camera preview
- Still photo capture to Pictures/PremiumCamera
- Video recording to Movies/PremiumCamera
- Tap-to-focus and pinch-to-zoom
- **Smooth logarithmic zoom ramps** for the 0.5x, 1x and 2x zoom controls
- Uses the logical multi-camera zoom path, allowing the device camera HAL to switch physical lenses when supported
- Reads the active physical camera ID from Camera2 capture results when the device advertises that metadata
- Still-photo flash and video torch when the active rear camera exposes a flash unit
- An INFO panel that reports logical/physical camera IDs, focal-length estimates, zoom range, and observed lens switches; the report can be copied

## Smooth lens transition design

Quick zoom changes animate the real CameraX zoom ratio over 560 ms. The interpolation is logarithmic so each part of the ramp changes magnification proportionally rather than adding a constant zoom amount. Pinch-to-zoom stays direct for responsive touch control.

The animation updates the camera control on the already-bound session. It does not rebind the camera between 0.5x and 1x, so photo capture and video recording remain on the same camera session during the ramp.

The physical-lens switch itself remains controlled by the phone's camera HAL. PremiumCamera observes the active physical ID when the device exposes it; it does not claim to force a Samsung-specific lens threshold or run two independent sensor streams.

## Build setup

The existing Gradle wrapper, Android Gradle Plugin, Kotlin, Compose BOM, and dependency catalog versions are retained apart from the AndroidX Core and Lifecycle pins needed for AGP 8.12 / compileSdk 36 compatibility. CameraX dependencies use the existing cameraX version entry in gradle/libs.versions.toml.

Open the repository root in Android Studio, sync Gradle, and run on a physical Android device for camera testing.

## Next validation

1. Open the camera and tap INFO.
2. Confirm whether the rear camera is reported as a logical multi-camera and whether physical camera IDs are listed.
3. Tap 0.5x, then 1x, and check whether the active physical ID changes.
4. Repeat while recording video to check whether the recorded file contains the same transition.
5. Copy the INFO report and include it with any visual glitches or build errors.

If the phone does not expose a logical camera containing both lenses, the next implementation step must use a device-supported Camera2 strategy rather than assuming that a 0.5x zoom ratio will activate the ultra-wide sensor.

## Testing status

The zoom-curve unit tests are included. This source update has not yet been built or exercised on the Galaxy A56 in this session.
