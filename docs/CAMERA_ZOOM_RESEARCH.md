# Camera and smooth-zoom research

Research snapshot: 1 January 2027.

## Findings

### Google Jetpack Camera App

Repository: https://github.com/google/jetpack-camera-app  
License: Apache-2.0.

This is the strongest reference for the first version of PremiumCamera. It is built with CameraX, Kotlin and Jetpack Compose and documents the standard camera path: viewfinder, image capture, tap-to-focus, front/rear switching, zoom, flash and video capture.

The project also separates zoom interaction from the camera implementation. Its ZoomStateManager uses a Compose Animatable with a 500 ms tween and submits zoom-ratio updates as the animation advances. This is a useful architectural pattern for a real zoom ramp: animate the requested camera ratio, not just the text or slider.

Relevant source files:
- ui/components/capture/.../ZoomStateManager.kt
- ui/controller/impl/.../ZoomControllerImpl.kt
- core/camera/.../CameraXCameraSystem.kt

We should adapt the idea, not copy the implementation wholesale.

### CameraX CameraControl

API reference: https://developer.android.com/reference/androidx/camera/core/CameraControl

CameraControl.setZoomRatio(ratio) requests a zoom ratio and completes when a repeating camera request reports the requested value. setLinearZoom(value) is designed for a slider and makes field-of-view progression linear. CameraX describes setZoomRatio as suitable for pinch gestures.

Important: this API requests camera zoom. It does not promise that a particular physical lens will be selected at an exact ratio, nor that every manufacturer's lens handoff will look identical.

### MultiCameraSample

Repository: https://github.com/tomoima525/MultiCameraSample

This is a useful Camera2 experiment because it demonstrates two camera streams and a zoom transition. However, its README explicitly limits the sample to Pixel 3. Its transition logic is an ad-hoc offset plus a delayed visibility switch. It is not a robust general-purpose implementation and should not be copied into PremiumCamera.

### Origin Camera

Repository: https://github.com/rKyzen/Origin-Camera

This is a CameraX / Compose reference that adds a logarithmic zoom slider, dynamic lens labels and other practical camera controls. These are useful UI ideas for a later version.

### OpenMotionFX CinemaCamera

Repository: https://github.com/OpenMotionFX/OpenCamera  
License: MIT.

This Camera2-based project contains a more advanced camera pipeline, RAW processing and programmed zoom ramps. It is valuable for understanding the potential of a manual Camera2 pipeline, but its NDK/GLES architecture and RAW_SENSOR assumptions are far beyond what is needed for the standard camera baseline.

## PremiumCamera implementation decision

1. Start with CameraX for preview, still capture, video recording, focus metering, front/rear selection and zoom.
2. Use the device's default rear camera selector first. On devices exposing a logical multi-camera, let the camera HAL manage its physical-lens handoff while zoom ratio changes.
3. Keep zoom animation code separate from camera binding and capture. The first version uses a 450 ms interpolated zoom request for quick zoom buttons; pinch zoom remains direct.
4. Before implementing a custom 0.5x-to-1x physical lens transition, inspect the Galaxy A56's actual Camera2 characteristics: logical camera IDs, physical camera IDs, focal lengths, minimum focus distances, zoom ranges and supported stream combinations.
5. Only move the transition path to lower-level Camera2 if device testing shows that CameraX's logical-camera zoom cannot produce the needed behavior. A handoff between separate camera IDs can interrupt preview or recording and must be measured on the actual device.

## Current scope

The first implementation is intentionally a standard camera, not the finished custom lens-transition system. It is a foundation for testing on the Galaxy A56 before adding more invasive camera-session logic.
