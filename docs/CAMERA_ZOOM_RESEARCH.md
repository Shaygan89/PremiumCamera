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

## PremiumCamera implementation

The current implementation now contains the first real 0.5x-to-1x transition path:

1. CameraX remains responsible for preview, still capture, video recording, focus metering, front/rear selection and zoom.
2. Quick zoom buttons animate the actual CameraX zoom ratio over 560 ms using logarithmic interpolation. Pinch zoom remains direct for responsive interaction.
3. The zoom animation updates the already-bound camera control, so the same camera session continues to feed preview, photo capture and video recording.
4. The preview's Camera2 capture callback reads LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID when Android API 29+ and the selected device advertise that result key. The callback only reads metadata and never mutates CameraX's session.
5. LensTopologyInspector records the selected CameraX camera ID, logical-multi-camera capability, physical camera IDs, focal lengths, approximate 35mm-equivalent focal lengths, and whether active-physical-ID reporting is advertised.
6. The INFO panel shows the active lens where metadata is available and copies a full diagnostic report for device validation.

### Why this is the first implementation

Android's documented logical multi-camera behavior lets the camera device choose the active physical camera as zoom/focal length changes. The active physical ID result is updated at lens changes when the device advertises the key. The HAL may also perform internal fusion or processing that a third-party app cannot reproduce by simply opening two unrelated camera IDs.

PremiumCamera therefore does not hardcode the A56 lens threshold, assume that every 0.5x ratio is an ultra-wide lens, or open a second physical sensor while CameraX owns the recording session. Those decisions require the A56's actual camera metadata and on-device testing.

### Validation on the Galaxy A56

1. Open the camera and tap INFO.
2. Confirm whether the selected rear camera is a logical multi-camera and whether physical sensor IDs are listed.
3. Tap 0.5x, then 1x, and observe whether the active physical ID changes.
4. Repeat the zoom ramp during video recording and inspect the resulting file.
5. Copy the diagnostics report and share it with visual observations.

If the default rear CameraX camera does not expose a logical multi-camera that spans the main and ultra-wide sensors, the selector / Camera2 strategy must be adapted based on the diagnostic report. A direct physical-stream implementation is a separate fallback because support and stream combinations are device-specific.

## Current testing status

The zoom-curve unit tests are included, and the source is committed. The code has not yet been built or exercised on the Galaxy A56 in this session.


## Independent rear camera IDs discovered on the Galaxy A56

The user's GCam camera list reports a separate rear 0.6x camera as system ID 2 and a 1.0x rear camera as system ID 0. PremiumCamera's first CameraX diagnostic only inspected the default rear selector (ID 0), so it incorrectly treated the available zoom range of 1.0x–8.0x as the full rear-camera capability and disabled the 0.5x button.

The implementation now enumerates CameraManager.getCameraIdList(), reads LENS_FACING and focal-length metadata for every system camera, and selects a rear camera by Camera2 ID through CameraX's CameraFilter. The UI presents the ultra-wide as 0.6x and main as 1.0x. It does not label the ultra-wide as 0.5x because the GCam-reported optical field of view is 0.6x.

A genuine simultaneous crossfade is not yet implemented. The diagnostic report includes CameraManager.getConcurrentCameraIds(). If the main and ultra-wide IDs are reported together as a concurrent pair, a two-preview CameraX implementation can be evaluated. Otherwise, a single-camera session handoff is required and should be visually softened without claiming that both sensors are streaming at once.
