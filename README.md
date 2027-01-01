# PremiumCamera

Android camera app built with Kotlin, Jetpack Compose and CameraX.

## Current features

- Live front/rear camera preview
- Still photos and video recording
- Tap-to-focus and pinch-to-zoom
- Smooth logarithmic digital zoom ramps on a single camera
- Direct selection of independently addressable rear camera IDs
- Automatic discovery of rear camera IDs using Camera2 lens-facing and focal-length metadata
- 0.6x ultra-wide and 1.0x main-lens controls when both cameras are exposed to CameraX
- Camera2 diagnostics listing all system camera IDs, focal lengths, approximate 35mm-equivalent focal lengths, and concurrent-camera combinations
- Still-photo flash and video torch

## Lens selection on the Galaxy A56

The device's GCam camera list reports a separate rear camera for 0.6x (system ID 2) and another for 1.0x (system ID 0). The default rear CameraX selector previously chose only the main camera, so a 0.5x button could not work by changing zoom ratio: the main camera's reported minimum zoom was 1.0x.

PremiumCamera now enumerates system camera IDs and selects a specific rear camera using a CameraX camera filter. The ultra-wide control is labelled 0.6x to reflect the reported GCam field of view, rather than pretending the separate camera is a 0.5x digital zoom value. The main 1.0x control selects the default rear CameraX camera ID.

## Transition behavior and next step

Selecting 0.6x or 1.0x currently switches the bound camera session. This is necessary because the two lenses are independently addressable camera devices rather than physical members of one exposed logical multi-camera.

A true live crossfade requires both camera streams to run concurrently. The INFO report now includes CameraManager's concurrent-camera ID combinations. If IDs 0 and 2 appear together in one supported combination, the next implementation can investigate a two-stream preview and crossfade. If not, the app must use a single-camera handoff with a short visual transition; it must not assume simultaneous access is supported.

## Build setup

Existing Gradle and version-catalog versions are preserved. AndroidX Core and Lifecycle are pinned for the project's AGP 8.12 / compileSdk 36 configuration.

Open the repository in Android Studio, sync Gradle, and run on the target phone. The latest source changes have not yet been built or tested on-device.
