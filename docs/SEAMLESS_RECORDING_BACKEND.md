# Seamless Camera2 / OpenGL recording backend

Status: implemented experimental prototype; build/device verification still required
Branch: `experimental/camera2-gl-recorder`
Baseline fallback: existing CameraX `Recorder.asPersistentRecording()` path is retained as the Classic mode and remains unchanged on `master`

## Current UI integration

In VIDEO mode, the camera screen offers **CLASSIC** and **SMOOTH**. CLASSIC is the default and uses the existing CameraX pipeline. SMOOTH unbinds CameraX before creating the independent Camera2/GL/MediaCodec pipeline. Returning to CLASSIC waits for Camera2 and EGL shutdown before rebinding CameraX.

SMOOTH is currently limited to the rear main/ultra-wide path. Selecting the front camera routes back through CLASSIC. The 2x preset, tap-to-focus, pinch zoom, and torch controls are not yet implemented in SMOOTH; the 0.6x and 1x buttons perform physical camera-ID switches.

## Goal

Keep the encoded video timeline alive while the app switches between independently addressable camera IDs. The existing CameraX recorder remains available as a compatibility fallback and is not deleted or rewritten by this experiment.

## Why a separate backend is needed

The Galaxy A56 diagnostic report currently available to PremiumCamera identifies the rear main and ultra-wide as separate system camera IDs (main ID 0 and ultra-wide ID 2), with no concurrent camera-ID combination reported. Android's public Camera2 concurrency API only guarantees concurrent operation for combinations returned by `CameraManager.getConcurrentCameraIds()`. This means the app must treat the sensor handoff as a sequential camera close/open operation unless new device diagnostics prove otherwise.

The current CameraX persistent recording path preserves the recording session across use-case rebinding, but its Recorder may still lose input frames while the encoder is detached/re-attached. The experimental path therefore owns the encoder independently of camera binding.

## Pipeline

```text
Camera2 camera ID (one active at a time)
              |
              v
       SurfaceTexture
       (external OES)
              |
              v
       OpenGL ES compositor
          |          |
          |          +--> preview EGL window surface
          |
          +--> encoder EGL window surface
                       |
                       v
              persistent H.264 MediaCodec
                       |
                       +--------------------+
                                            |
AudioRecord -> AAC MediaCodec --------------+--> MediaMuxer -> MediaStore MP4
```

The OpenGL renderer runs on its own thread and produces output at a fixed target cadence (initially 30 fps). When a lens switch begins, the renderer snapshots its current image to a 2D texture. While Camera2 closes the old device, opens the new ID, configures the new session, and produces its first frame, the renderer keeps submitting output frames from the snapshot. Once a new camera frame arrives, a short GPU crossfade transitions to the new sensor. The H.264 encoder itself is never stopped or recreated during a lens switch.

Audio is captured continuously with AudioRecord and encoded to AAC. Video frame timestamps and audio sample timestamps must share one recording-relative monotonic timeline. MediaMuxer must not start until all expected track formats are available; encoded samples arriving before that point are buffered, not silently discarded.

## Recording and camera state invariants

- The video encoder, its input Surface, the EGL context, the renderer, the muxer, and the audio capture pipeline live for the full recording.
- Lens switching may close/reopen Camera2 devices and capture sessions, but must not stop/reconfigure the encoder or muxer.
- The renderer continues generating encoder frames when camera input is temporarily unavailable.
- Camera open/configure failures are surfaced to the controller. They must not silently leave a broken recording running.
- A failed experimental-backend startup must release all acquired resources before the caller activates the existing CameraX fallback.
- The CameraX fallback path remains available and is not routed through the experimental MediaCodec pipeline.
- Camera2 devices are opened sequentially on this phone unless a later diagnostic explicitly reports a valid concurrent combination.
- All camera and EGL operations run off the main/UI thread. UI state is updated through callbacks on the main executor.
- Stop order is deliberate: stop audio capture to unblock the audio worker, signal video input EOS, let the audio worker queue AAC EOS, drain both encoders, stop/release the muxer, finalize the MediaStore row, then release EGL and camera resources.

## Transition behavior

The transition is not described as a live crossfade between two sensors because this device does not advertise simultaneous operation of those camera IDs. Instead, the renderer blends a retained image from the previous lens into the first available frames of the next lens. While waiting for those frames, it continues submitting frames at the encoder cadence. This avoids a timestamp hole and prevents the output from depending on CameraX Recorder's encoder reattachment behavior.

The renderer accounts for:
- SurfaceTexture's per-frame transform matrix.
- Rear-sensor orientation and aspect-ratio crop for preview and encoder targets.
- EGL presentation timestamps.
- Camera frame callbacks during camera teardown/reopen.

Front-facing video is intentionally routed through Classic because front-preview mirroring is not implemented in this experimental renderer. A bounded first-frame timeout after a successful Camera2 session configuration remains a device-validation item.

## Audio/video muxing

- Use AAC-LC at 48 kHz (mono initially, unless the device's input configuration reliably supports stereo).
- Audio timestamps are offset from the monotonic recording start using the first captured PCM buffer's estimated capture time, then advanced by submitted PCM sample count. Video PTS is generated from the fixed output-frame clock.
- Buffer samples until every expected track format has been added and the muxer starts.
- Preserve per-track timestamp order. Do not write codec-config buffers as media samples.
- Finalize the MediaStore item only after the muxer has been stopped successfully; delete incomplete pending items on failure.

## Samsung Camera SDK

Samsung's public ecosystem description says the Camera SDK exposes capabilities such as Smooth Zoom to selected vendors, through a client/service architecture. The old Galaxy Camera SDK content is now listed as retired on Samsung Developer. The app will not depend on an unverified private SDK artifact or privileged service. If Samsung provides an officially licensed, accessible SDK for this app/device later, it can be evaluated as a separate backend.

## Validation plan

1. Build on the repository's existing dependency versions; do not upgrade AGP, Kotlin, Compose, or CameraX just to implement this backend.
2. Confirm preview and photo mode are unchanged when Classic is selected.
3. Confirm native preview works before recording and supports the same main/ultra-wide camera IDs as diagnostics.
4. Record a 30-second clip with audio and inspect duration, orientation, frame cadence, and audio/video sync.
5. Switch 1x -> 0.6x -> 1x repeatedly while recording; confirm the encoder instance and muxer remain alive.
6. Inspect frame timestamps around switches and check that the output has no large PTS gaps. Repeated image content during the physical handoff is expected; dropped output timestamps are not.
7. Test denied audio permission, camera-open failures, app backgrounding, rotation, storage errors, stop during a switch, and fallback activation.
8. Test on the Galaxy A56 itself. Emulator or static source inspection is not sufficient to validate camera-HAL behavior.
9. Build with the repository wrapper before installing: `.\gradlew :app:assembleDebug`.
10. Compare Classic and Smooth on the same scene, including recording start/stop, rapid 1x/0.6x changes, orientation, audio sync, lifecycle changes, and file playback.

## Important limitation

A fixed-rate renderer can make the output timeline continuous, but it cannot invent real scene motion while the camera is unavailable. The best possible public-API result on a non-concurrent camera pair is a short, intentional GPU transition over retained imagery, followed by live frames from the new lens.