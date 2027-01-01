package com.example.premiumcamera.camera

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.content.Context
import android.content.ContextWrapper
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.ExperimentalPersistentRecording
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import java.util.Locale
import java.util.concurrent.TimeUnit

private fun Context.findLifecycleOwner(): LifecycleOwner? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is LifecycleOwner) return current
        current = current.baseContext
    }
    return current as? LifecycleOwner
}

private enum class CaptureMode {
    PHOTO,
    VIDEO
}

@OptIn(ExperimentalCamera2Interop::class, ExperimentalPersistentRecording::class)
@Suppress("DEPRECATION")
@Composable
fun CameraScreen() {
    val context = LocalContext.current
    val lifecycleOwner = remember(context) {
        context.findLifecycleOwner()
    } ?: error("CameraScreen must be hosted by a LifecycleOwner activity.")
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val previewView = remember(context) {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    val smoothPreviewView = remember(context) { TextureView(context) }
    var smoothPreviewSurface by remember { mutableStateOf<Surface?>(null) }
    var smoothPreviewWidth by remember { mutableIntStateOf(0) }
    var smoothPreviewHeight by remember { mutableIntStateOf(0) }
    var seamlessBackend by remember { mutableStateOf<SeamlessCameraBackend?>(null) }
    var smoothBackendReady by remember { mutableStateOf(false) }
    var smoothRecording by remember { mutableStateOf(false) }
    var useSmoothBackend by remember { mutableStateOf(false) }
    var cameraXUnboundForSmooth by remember { mutableStateOf(false) }
    var smoothBackendReleasing by remember { mutableStateOf(false) }
    var smoothBackendStarting by remember { mutableStateOf(false) }
    var smoothBackendGeneration by remember { mutableIntStateOf(0) }

    val smoothPreviewListener = remember(context) {
        object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                smoothPreviewSurface?.release()
                smoothPreviewSurface = Surface(surfaceTexture)
                smoothPreviewWidth = width
                smoothPreviewHeight = height
            }

            override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                smoothPreviewWidth = width
                smoothPreviewHeight = height
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                val oldSurface = smoothPreviewSurface
                smoothPreviewSurface = null
                smoothPreviewWidth = 0
                smoothPreviewHeight = 0
                val backend = seamlessBackend
                if (backend != null) {
                    backend.updatePreviewSurface(null, 0, 0, onComplete = {
                        oldSurface?.release()
                    })
                } else {
                    oldSurface?.release()
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var videoAvailable by remember { mutableStateOf(false) }
    var isFrontCamera by remember { mutableStateOf(false) }
    var flashEnabled by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(CaptureMode.PHOTO) }
    var zoomState by remember { mutableStateOf<ZoomState?>(null) }
    var currentZoomRatio by remember { mutableFloatStateOf(1f) }
    var isCapturing by remember { mutableStateOf(false) }
    var isRecording by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    val isAnyRecording = recording != null || smoothRecording
    var latestMediaUri by remember { mutableStateOf<Uri?>(null) }
    var latestMediaMime by remember { mutableStateOf("image/jpeg") }
    var zoomAnimationJob by remember { mutableStateOf<Job?>(null) }
    var lensTopology by remember { mutableStateOf<LensTopology?>(null) }
    var activeCameraId by remember { mutableStateOf<String?>(null) }
    var selectedRearCameraId by remember { mutableStateOf<String?>(null) }
    var activePhysicalCameraId by remember { mutableStateOf<String?>(null) }
    var lensSwitchCount by remember { mutableStateOf(0) }
    var zoomTransitioning by remember { mutableStateOf(false) }
    var showCameraDiagnostics by remember { mutableStateOf(false) }
    var requiresFullSessionRebind by remember { mutableStateOf(false) }
    var cameraSessionRefresh by remember { mutableIntStateOf(0) }
    var previewCallbackGeneration by remember { mutableIntStateOf(0) }

    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
    }
    val recorder = remember {
        Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(
                    Quality.FHD,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)
                )
            )
            .build()
    }
    val videoCapture = remember { VideoCapture.withOutput(recorder) }
    val coroutineScope = rememberCoroutineScope()
    val systemCameraInventory = remember(context, hasCameraPermission) {
        if (hasCameraPermission) {
            runCatching { LensTopologyInspector.inspectAll(context) }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }
    }
    val defaultRearCameraId = remember(cameraProvider) {
        cameraProvider?.let { provider ->
            runCatching {
                Camera2Interop.getCameraId(
                    provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
                )
            }.getOrNull()
        }
    }

    val ultraWideCameraId = remember(systemCameraInventory, defaultRearCameraId) {
        val metadataCandidate = systemCameraInventory
            .filter { it.isBackFacing && it.id != defaultRearCameraId }
            .filter { it.equivalent35mmMm != null }
            .minByOrNull { it.equivalent35mmMm!! }
            ?.id

        // Some Samsung camera providers omit useful focal-length metadata for a sensor.
        // GCam's camera list on this device identifies system camera ID 2 as the 0.6x lens.
        metadataCandidate ?: systemCameraInventory
            .firstOrNull { it.isBackFacing && it.id == "2" }
            ?.id
    }

    // The transition renderer currently targets the two rear sensors. Front video
    // automatically stays on the Classic CameraX path.
    val shouldUseSmoothBackend =
        mode == CaptureMode.VIDEO && useSmoothBackend && !isFrontCamera
    val latestShouldUseSmoothBackend = rememberUpdatedState(shouldUseSmoothBackend)

    val startVideoRecording: (Boolean) -> Unit = { includeAudio ->
        val values = ContentValues().apply {
            put(
                MediaStore.MediaColumns.DISPLAY_NAME,
                "PremiumCamera_" + System.currentTimeMillis() + ".mp4"
            )
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_MOVIES + "/PremiumCamera"
            )
        }
        val outputOptions = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()

        try {
            var pendingRecording = videoCapture.output.prepareRecording(context, outputOptions)
            if (includeAudio) {
                pendingRecording = pendingRecording.withAudioEnabled()
            }
            recording = pendingRecording
                .asPersistentRecording()
                .start(mainExecutor) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        isRecording = true
                    }
                    is VideoRecordEvent.Pause -> {
                        isRecording = false
                    }
                    is VideoRecordEvent.Resume -> {
                        isRecording = true
                    }
                    is VideoRecordEvent.Finalize -> {
                        isRecording = false
                        recording = null
                        if (requiresFullSessionRebind) {
                            requiresFullSessionRebind = false
                            cameraSessionRefresh += 1
                        }
                        val savedUri = event.outputResults.outputUri
                        if (savedUri != Uri.EMPTY) {
                            latestMediaUri = savedUri
                            latestMediaMime = "video/mp4"
                        }
                        if (event.hasError()) {
                            Toast.makeText(
                                context,
                                "Video recording failed (" + event.error + ")",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Toast.makeText(context, "Video saved", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        } catch (error: Exception) {
            isRecording = false
            recording = null
            Toast.makeText(
                context,
                "Could not start video: " + (error.localizedMessage ?: "unknown error"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    val startSmoothVideoRecording: (Boolean) -> Unit = { includeAudio ->
        val backend = seamlessBackend
        if (!smoothBackendReady || backend == null) {
            Toast.makeText(
                context,
                "Smooth camera backend is not ready yet.",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            backend.startRecording(
                includeAudio = includeAudio,
                onStarted = {
                    mainExecutor.execute {
                        smoothRecording = true
                        isRecording = true
                    }
                },
                onError = { error ->
                    mainExecutor.execute {
                        smoothRecording = false
                        isRecording = false
                        Toast.makeText(
                            context,
                            "Smooth recording failed: " +
                                (error.localizedMessage ?: "unknown error"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            )
        }
    }

    val startSelectedVideoRecording: (Boolean) -> Unit = { includeAudio ->
        if (shouldUseSmoothBackend) {
            startSmoothVideoRecording(includeAudio)
        } else {
            startVideoRecording(includeAudio)
        }
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasAudioPermission = granted
        startSelectedVideoRecording(granted)
    }

    val latestCamera = rememberUpdatedState(camera)
    val latestZoomState = rememberUpdatedState(zoomState)
    val latestZoomRatio = rememberUpdatedState(currentZoomRatio)
    val latestZoomJob = rememberUpdatedState(zoomAnimationJob)

    LaunchedEffect(hasCameraPermission) {
        if (hasCameraPermission && cameraProvider == null) {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                {
                    try {
                        cameraProvider = future.get()
                    } catch (error: Exception) {
                        cameraError = "Camera initialization failed: " +
                            (error.localizedMessage ?: "unknown error")
                    }
                },
                mainExecutor
            )
        }
    }

    LaunchedEffect(
        cameraProvider,
        hasCameraPermission,
        isFrontCamera,
        selectedRearCameraId,
        cameraSessionRefresh,
        shouldUseSmoothBackend,
        smoothBackendReleasing,
        smoothBackendStarting
    ) {
        val provider = cameraProvider ?: return@LaunchedEffect
        if (!hasCameraPermission) return@LaunchedEffect

        if (shouldUseSmoothBackend) {
            provider.unbindAll()
            camera = null
            activeCameraId = null
            lensTopology = null
            activePhysicalCameraId = null
            cameraError = null
            videoAvailable = true
            flashEnabled = false
            cameraXUnboundForSmooth = true
            return@LaunchedEffect
        }

        if (smoothBackendReleasing || smoothBackendStarting) return@LaunchedEffect
        val previousSmoothBackend = seamlessBackend
        if (previousSmoothBackend != null) {
            seamlessBackend = null
            smoothBackendReady = false
            smoothBackendReleasing = true
            previousSmoothBackend.release {
                mainExecutor.execute {
                    smoothRecording = false
                    isRecording = false
                    smoothBackendReleasing = false
                    cameraXUnboundForSmooth = false
                    cameraSessionRefresh += 1
                }
            }
            return@LaunchedEffect
        }

        cameraXUnboundForSmooth = false
        camera = null
        activeCameraId = null
        lensTopology = null
        activePhysicalCameraId = null
        lensSwitchCount = 0
        cameraError = null
        videoAvailable = false
        flashEnabled = false

        val selector = when {
            isFrontCamera -> CameraSelector.DEFAULT_FRONT_CAMERA
            selectedRearCameraId != null ->
                Camera2Interop.getCameraSelectorFromCameraId(selectedRearCameraId!!) 
            else -> CameraSelector.DEFAULT_BACK_CAMERA
        }

        try {
            if (!provider.hasCamera(selector)) {
                throw IllegalStateException(
                    if (isFrontCamera) "No front camera is available"
                    else "No rear camera is available"
                )
            }

            provider.unbindAll()
            val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
            imageCapture.targetRotation = rotation
            videoCapture.targetRotation = rotation

            fun makePreview(): Preview {
                val callbackGeneration = previewCallbackGeneration + 1
                previewCallbackGeneration = callbackGeneration
                val builder = Preview.Builder()

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Camera2Interop.Extender(builder).setSessionCaptureCallback(
                        object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                session: CameraCaptureSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult
                            ) {
                                val physicalId = runCatching {
                                    result.get(
                                        CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID
                                    )
                                }.getOrNull()
                                mainExecutor.execute {
                                    if (
                                        callbackGeneration == previewCallbackGeneration &&
                                        physicalId != activePhysicalCameraId
                                    ) {
                                        if (
                                            physicalId != null &&
                                            activePhysicalCameraId != null
                                        ) {
                                            lensSwitchCount += 1
                                        }
                                        activePhysicalCameraId = physicalId
                                    }
                                }
                            }
                        }
                    )
                }

                return builder.build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
            }

            fun makePreviewForBinding(): Preview = makePreview()

            try {
                val boundCamera = provider.bindToLifecycle(
                    lifecycleOwner,
                    selector,
                    makePreviewForBinding(),
                    imageCapture,
                    videoCapture
                )
                camera = boundCamera
                activeCameraId = Camera2Interop.getCameraId(boundCamera.cameraInfo)
                lensTopology = runCatching {
                    LensTopologyInspector.inspect(context, boundCamera.cameraInfo)
                }.getOrNull()
                videoAvailable = true
            } catch (videoBindError: Exception) {
                provider.unbindAll()

                if (recording != null) {
                    // Some devices reject Preview + ImageCapture + VideoCapture together
                    // after a lens change. Keep the persistent recording alive by retrying
                    // with the video stream only; still capture is restored after Finalize.
                    try {
                        val boundCamera = provider.bindToLifecycle(
                            lifecycleOwner,
                            selector,
                            makePreviewForBinding(),
                            videoCapture
                        )
                        camera = boundCamera
                        activeCameraId = Camera2Interop.getCameraId(boundCamera.cameraInfo)
                        lensTopology = runCatching {
                            LensTopologyInspector.inspect(context, boundCamera.cameraInfo)
                        }.getOrNull()
                        videoAvailable = true
                        requiresFullSessionRebind = true
                        cameraError =
                            "Video-only session active; photo capture returns after recording."
                    } catch (videoOnlyBindError: Exception) {
                        throw IllegalStateException(
                            "The selected lens could not resume video: " +
                                (videoOnlyBindError.localizedMessage
                                    ?: videoBindError.localizedMessage
                                    ?: "unknown camera error"),
                            videoOnlyBindError
                        )
                    }
                } else {
                    val boundCamera = provider.bindToLifecycle(
                        lifecycleOwner,
                        selector,
                        makePreviewForBinding(),
                        imageCapture
                    )
                    camera = boundCamera
                    activeCameraId = Camera2Interop.getCameraId(boundCamera.cameraInfo)
                    lensTopology = runCatching {
                        LensTopologyInspector.inspect(context, boundCamera.cameraInfo)
                    }.getOrNull()
                    videoAvailable = false
                    cameraError =
                        "Photo mode is ready; this camera configuration rejected video capture."
                }
            }
        } catch (error: Exception) {
            provider.unbindAll()
            camera = null
            activeCameraId = null
            if (recording != null) {
                recording?.stop()
                cameraError =
                    "The camera could not resume after switching. The recording was stopped."
            } else {
                cameraError = error.localizedMessage ?: "The camera could not be started."
            }
        }
    }

    LaunchedEffect(
        shouldUseSmoothBackend,
        cameraXUnboundForSmooth,
        smoothBackendReleasing,
        smoothPreviewSurface,
        smoothPreviewWidth,
        smoothPreviewHeight,
        selectedRearCameraId,
        defaultRearCameraId
    ) {
        if (!shouldUseSmoothBackend || !cameraXUnboundForSmooth ||
            smoothBackendReleasing
        ) return@LaunchedEffect

        val surface = smoothPreviewSurface
        val targetId = selectedRearCameraId ?: defaultRearCameraId

        if (surface == null || !surface.isValid ||
            smoothPreviewWidth <= 0 || smoothPreviewHeight <= 0
        ) {
            return@LaunchedEffect
        }
        if (targetId == null) {
            cameraError = "The selected camera ID is not available to the smooth backend."
            return@LaunchedEffect
        }

        val existingBackend = seamlessBackend
        if (existingBackend != null) {
            existingBackend.updatePreviewSurface(
                surface,
                smoothPreviewWidth,
                smoothPreviewHeight,
                90
            )
            if (activeCameraId != targetId) existingBackend.switchCamera(targetId)
            return@LaunchedEffect
        }

        smoothBackendGeneration += 1
        val generation = smoothBackendGeneration
        smoothBackendStarting = true
        smoothBackendReady = false
        cameraError = "Starting smooth recording backend…"

        val createdBackendReference = AtomicReference<SeamlessCameraBackend?>(null)
        try {
            val createdBackend = withContext(NonCancellable + Dispatchers.IO) {
                SeamlessCameraBackend(
                    context = context,
                    previewSurface = surface,
                    previewWidth = smoothPreviewWidth,
                    previewHeight = smoothPreviewHeight,
                    initialCameraId = targetId,
                    onCameraReady = { info ->
                        mainExecutor.execute {
                            if (generation == smoothBackendGeneration) {
                                if (activeCameraId != null && activeCameraId != info.cameraId) {
                                    lensSwitchCount += 1
                                }
                                activeCameraId = info.cameraId
                                currentZoomRatio = 1f
                                smoothBackendReady = true
                                cameraError = null
                            }
                        }
                    },
                    onFailure = { message, error ->
                        mainExecutor.execute {
                            if (generation == smoothBackendGeneration) {
                                cameraError = message
                                if (!smoothRecording) smoothBackendReady = false
                            }
                        }
                    }
                ).also { createdBackendReference.set(it) }
            }

            if (
                generation == smoothBackendGeneration &&
                latestShouldUseSmoothBackend.value &&
                cameraXUnboundForSmooth
            ) {
                seamlessBackend = createdBackend
                smoothBackendStarting = false
            } else {
                createdBackend.release {
                    mainExecutor.execute {
                        smoothBackendStarting = false
                        cameraXUnboundForSmooth = false
                        cameraSessionRefresh += 1
                    }
                }
            }
        } catch (error: Throwable) {
            val orphanedBackend = createdBackendReference.get()
            if (orphanedBackend != null) {
                orphanedBackend.release {
                    mainExecutor.execute {
                        smoothBackendReady = false
                        smoothBackendStarting = false
                        if (!latestShouldUseSmoothBackend.value) {
                            cameraXUnboundForSmooth = false
                            cameraSessionRefresh += 1
                        }
                    }
                }
            } else {
                smoothBackendReady = false
                smoothBackendStarting = false
                cameraError = "Smooth backend initialization failed: " +
                    (error.localizedMessage ?: "unknown error")
                if (!latestShouldUseSmoothBackend.value) {
                    cameraXUnboundForSmooth = false
                    cameraSessionRefresh += 1
                }
            }
        }
    }

    DisposableEffect(camera, lifecycleOwner) {
        val zoomLiveData = camera?.cameraInfo?.zoomState
        val observer = Observer<ZoomState> { state ->
            zoomState = state
            currentZoomRatio = state.zoomRatio
        }
        zoomLiveData?.observe(lifecycleOwner, observer)
        onDispose {
            zoomLiveData?.removeObserver(observer)
        }
    }

    DisposableEffect(cameraProvider) {
        onDispose {
            seamlessBackend?.release()
            cameraProvider?.unbindAll()
        }
    }

    LaunchedEffect(camera, flashEnabled, isFrontCamera, mode) {
        val activeCamera = camera
        val flashAvailable = activeCamera?.cameraInfo?.hasFlashUnit() == true && !isFrontCamera
        imageCapture.flashMode = if (
            flashEnabled && mode == CaptureMode.PHOTO && flashAvailable
        ) {
            ImageCapture.FLASH_MODE_ON
        } else {
            ImageCapture.FLASH_MODE_OFF
        }
        activeCamera?.cameraControl?.enableTorch(
            flashEnabled && mode == CaptureMode.VIDEO && flashAvailable
        )
    }

    fun animateZoomTo(requestedRatio: Float) {
        val activeCamera = camera ?: return
        val state = zoomState ?: return
        val target = requestedRatio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        val start = currentZoomRatio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        if (kotlin.math.abs(target - start) < 0.005f) return

        zoomAnimationJob?.cancel()
        zoomAnimationJob = coroutineScope.launch {
            zoomTransitioning = true
            try {
                val progress = Animatable(0f)
                progress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = 560,
                        easing = FastOutSlowInEasing
                    )
                ) {
                    val requestedZoom = SmoothZoomCurve.ratioAt(
                        startRatio = start,
                        targetRatio = target,
                        progress = value
                    )
                    currentZoomRatio = requestedZoom
                    // This updates the same CameraX session used by preview, photo and video.
                    // A logical multi-camera HAL can change its active physical sensor mid-ramp.
                    activeCamera.cameraControl.setZoomRatio(requestedZoom)
                }
            } finally {
                zoomTransitioning = false
            }
        }
    }

    fun takePhoto() {
        if (camera == null || isCapturing) return
        isCapturing = true
        val values = ContentValues().apply {
            put(
                MediaStore.MediaColumns.DISPLAY_NAME,
                "PremiumCamera_" + System.currentTimeMillis() + ".jpg"
            )
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/PremiumCamera"
            )
        }
        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values
        ).build()

        imageCapture.takePicture(
            outputOptions,
            mainExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    isCapturing = false
                    output.savedUri?.let {
                        latestMediaUri = it
                        latestMediaMime = "image/jpeg"
                    }
                    Toast.makeText(context, "Photo saved", Toast.LENGTH_SHORT).show()
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturing = false
                    Toast.makeText(
                        context,
                        "Photo capture failed: " +
                            (exception.localizedMessage ?: "unknown error"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        )
    }

    fun openLatestMedia() {
        val uri = latestMediaUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, latestMediaMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(intent)
        } catch (error: Exception) {
            Toast.makeText(context, "No app can open this media", Toast.LENGTH_SHORT).show()
        }
    }

    fun onShutterPressed() {
        if (mode == CaptureMode.PHOTO) {
            takePhoto()
            return
        }

        if (shouldUseSmoothBackend) {
            if (smoothRecording) {
                seamlessBackend?.stopRecording { uri, error ->
                    mainExecutor.execute {
                        smoothRecording = false
                        isRecording = false
                        if (uri != null) {
                            latestMediaUri = uri
                            latestMediaMime = "video/mp4"
                        }
                        if (error != null) {
                            Toast.makeText(
                                context,
                                "Smooth recording finalization failed: " +
                                    (error.localizedMessage ?: "unknown error"),
                                Toast.LENGTH_LONG
                            ).show()
                        } else if (uri != null) {
                            Toast.makeText(context, "Video saved", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } else if (hasAudioPermission) {
                startSmoothVideoRecording(true)
            } else {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            return
        }

        if (recording != null) {
            recording?.stop()
        } else if (hasAudioPermission) {
            startVideoRecording(true)
        } else {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val minZoom = zoomState?.minZoomRatio ?: 1f
    val maxZoom = zoomState?.maxZoomRatio ?: 1f
    val activeLensLabel = when {
        isFrontCamera -> "FRONT CAMERA"
        activePhysicalCameraId != null -> lensTopology
            ?.labelFor(activePhysicalCameraId!!)
            ?: "PHYSICAL $activePhysicalCameraId"
        activeCameraId != null -> systemCameraInventory
            .firstOrNull { it.id == activeCameraId }
            ?.lensLabel
            ?: "REAR CAMERA $activeCameraId"
        lensTopology?.isLogicalMultiCamera == true -> "LOGICAL CAMERA · AUTO LENS"
        lensTopology != null -> "SINGLE CAMERA · DIGITAL ZOOM"
        else -> "DETECTING CAMERA"
    }
    val cameraDiagnosticReport = lensTopology?.toDiagnosticReport(
        activePhysicalCameraId = activePhysicalCameraId,
        minZoomRatio = zoomState?.minZoomRatio,
        maxZoomRatio = zoomState?.maxZoomRatio,
        lensSwitchCount = lensSwitchCount
    ) ?: "Camera2 lens metadata is not available yet."

    if (!hasCameraPermission) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF090A0D)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier.padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    "Camera permission is required to use PremiumCamera.",
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    fontSize = 18.sp
                )
                Button(
                    onClick = { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFE7B86B),
                        contentColor = Color(0xFF17130D)
                    )
                ) {
                    Text("Allow camera")
                }
            }
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            if (shouldUseSmoothBackend) {
                AndroidView(
                    factory = { _ ->
                        smoothPreviewView.apply {
                            surfaceTextureListener = smoothPreviewListener
                            if (isAvailable) {
                                surfaceTexture?.let { texture ->
                                    smoothPreviewListener.onSurfaceTextureAvailable(
                                        texture,
                                        width,
                                        height
                                    )
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                AndroidView(
                    factory = { previewView },
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                val activeCamera = latestCamera.value ?: return@detectTapGestures
                                val point = previewView.meteringPointFactory.createPoint(
                                    offset.x,
                                    offset.y
                                )
                                val action = FocusMeteringAction.Builder(
                                    point,
                                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                                ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                                activeCamera.cameraControl.startFocusAndMetering(action)
                            }
                        }
                        .pointerInput(Unit) {
                            detectTransformGestures { _, _, zoomChange, _ ->
                                val activeCamera = latestCamera.value ?: return@detectTransformGestures
                                val state = latestZoomState.value ?: return@detectTransformGestures
                                latestZoomJob.value?.cancel()
                                val next = (latestZoomRatio.value * zoomChange).coerceIn(
                                    state.minZoomRatio,
                                    state.maxZoomRatio
                                )
                                currentZoomRatio = next
                                activeCamera.cameraControl.setZoomRatio(next)
                            }
                        }
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color(0xAA000000),
                                Color.Transparent,
                                Color.Transparent,
                                Color(0xDD000000)
                            )
                        )
                    )
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "PREMIUM CAMERA",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.6.sp
                        )
                        Text(
                            if (isAnyRecording) "RECORDING" else "LIVE VIEWFINDER",
                            color = if (isRecording) Color(0xFFFF625E) else Color.White.copy(alpha = 0.65f),
                            fontSize = 10.sp,
                            letterSpacing = 1.2.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CameraPill(
                            label = "INFO",
                            selected = showCameraDiagnostics,
                            enabled = camera != null ||
                                (shouldUseSmoothBackend && smoothBackendReady),
                            onClick = { showCameraDiagnostics = !showCameraDiagnostics }
                        )
                        CameraPill(
                            label = if (flashEnabled) "FLASH ON" else "FLASH",
                            selected = flashEnabled,
                            enabled = !isFrontCamera && camera?.cameraInfo?.hasFlashUnit() == true,
                            onClick = { flashEnabled = !flashEnabled }
                        )
                    }
                }

                if (cameraError != null) {
                    Text(
                        text = cameraError.orEmpty(),
                        color = Color(0xFFFFD7A8),
                        fontSize = 12.sp,
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x99000000))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }

                if (showCameraDiagnostics) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xDD101216))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            "LENS HANDOFF DIAGNOSTICS",
                            color = Color(0xFFE7B86B),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp
                        )
                        Text(
                            "Active: $activeLensLabel",
                            color = Color.White,
                            fontSize = 12.sp
                        )
                        Text(
                            "Zoom: ${String.format(Locale.US, "%.2f", currentZoomRatio)}x  ·  " +
                                "Range: ${String.format(Locale.US, "%.2f", minZoom)}–" +
                                "${String.format(Locale.US, "%.2f", maxZoom)}x",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 11.sp
                        )
                        Text(
                            "Physical ID: ${activePhysicalCameraId ?: "not reported"}  ·  " +
                                "Switches: $lensSwitchCount",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 11.sp
                        )
                        Text(
                            cameraDiagnosticReport,
                            color = Color.White.copy(alpha = 0.65f),
                            fontSize = 10.sp
                        )
                        CameraPill(
                            label = "COPY REPORT",
                            selected = false,
                            enabled = lensTopology != null,
                            onClick = {
                                val clipboard = context.getSystemService(
                                    Context.CLIPBOARD_SERVICE
                                ) as ClipboardManager
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText(
                                        "PremiumCamera lens diagnostics",
                                        cameraDiagnosticReport
                                    )
                                )
                                Toast.makeText(
                                    context,
                                    "Lens report copied",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                Text(
                    text = when {
                        zoomTransitioning -> "SMOOTH ZOOM RAMP  •  $activeLensLabel"
                        isAnyRecording -> "RECORDING  •  $activeLensLabel"
                        shouldUseSmoothBackend && smoothBackendReady ->
                            "CAMERA2 + GPU HANDOFF  •  $activeLensLabel"
                        shouldUseSmoothBackend ->
                            "STARTING SMOOTH CAMERA BACKEND…"
                        else -> "$activeLensLabel  •  TAP TO FOCUS  •  PINCH TO ZOOM"
                    },
                    color = if (zoomTransitioning) Color(0xFFE7B86B) else
                        Color.White.copy(alpha = 0.75f),
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 14.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CameraPill(
                        label = "0.6x",
                        selected = activeCameraId == ultraWideCameraId &&
                            ultraWideCameraId != null,
                        enabled = !isFrontCamera &&
                            ultraWideCameraId != null &&
                            (camera != null || (shouldUseSmoothBackend && smoothBackendReady)) &&
                            !isCapturing &&
                            (!isAnyRecording || isRecording),
                        onClick = {
                            if (ultraWideCameraId != null) {
                                if (shouldUseSmoothBackend) {
                                    seamlessBackend?.switchCamera(ultraWideCameraId)
                                } else {
                                    selectedRearCameraId = ultraWideCameraId
                                }
                            }
                        }
                    )
                    CameraPill(
                        label = "1.0x",
                        selected = !isFrontCamera &&
                            activeCameraId == defaultRearCameraId &&
                            kotlin.math.abs(currentZoomRatio - 1f) < 0.08f,
                        enabled = !isFrontCamera &&
                            defaultRearCameraId != null &&
                            (camera != null || (shouldUseSmoothBackend && smoothBackendReady)) &&
                            !isCapturing &&
                            (!isAnyRecording || isRecording),
                        onClick = {
                            if (defaultRearCameraId != null) {
                                if (shouldUseSmoothBackend) {
                                    seamlessBackend?.switchCamera(defaultRearCameraId)
                                } else if (activeCameraId == defaultRearCameraId) {
                                    animateZoomTo(1f)
                                } else {
                                    selectedRearCameraId = defaultRearCameraId
                                }
                            }
                        }
                    )
                    CameraPill(
                        label = "2.0x",
                        selected = !isFrontCamera &&
                            activeCameraId == defaultRearCameraId &&
                            kotlin.math.abs(currentZoomRatio - 2f) < 0.08f,
                        enabled = !shouldUseSmoothBackend &&
                            !isFrontCamera &&
                            camera != null &&
                            activeCameraId == defaultRearCameraId &&
                            zoomState != null &&
                            2f >= minZoom &&
                            2f <= maxZoom &&
                            !isCapturing,
                        onClick = { animateZoomTo(2f) }
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 22.dp, bottom = 18.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CameraPill(
                        label = "PHOTO",
                        selected = mode == CaptureMode.PHOTO,
                        enabled = !isAnyRecording,
                        onClick = { mode = CaptureMode.PHOTO }
                    )
                    CameraPill(
                        label = "VIDEO",
                        selected = mode == CaptureMode.VIDEO,
                        enabled = !isAnyRecording && videoAvailable,
                        onClick = { mode = CaptureMode.VIDEO }
                    )
                }

                if (mode == CaptureMode.VIDEO) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CameraPill(
                            label = "CLASSIC",
                            selected = !useSmoothBackend || isFrontCamera,
                            enabled = !isAnyRecording,
                            onClick = { useSmoothBackend = false }
                        )
                        CameraPill(
                            label = "SMOOTH",
                            selected = useSmoothBackend && !isFrontCamera,
                            enabled = !isAnyRecording &&
                                defaultRearCameraId != null &&
                                ultraWideCameraId != null,
                            onClick = { useSmoothBackend = true }
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CameraPill(
                        label = "LAST",
                        selected = false,
                        enabled = latestMediaUri != null,
                        onClick = { openLatestMedia() }
                    )

                    Box(
                        modifier = Modifier
                            .size(78.dp)
                            .clip(CircleShape)
                            .border(5.dp, Color.White, CircleShape)
                            .clickable(
                                enabled = isAnyRecording || (
                                    (camera != null || (shouldUseSmoothBackend && smoothBackendReady)) &&
                                        !isCapturing &&
                                        (mode == CaptureMode.PHOTO || videoAvailable)
                                    )
                            ) {
                                onShutterPressed()
                            }
                            .padding(7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                                .background(
                                    if (mode == CaptureMode.VIDEO) Color(0xFFFF514D)
                                    else Color.White
                                )
                        )
                    }

                    CameraPill(
                        label = if (isFrontCamera) "FRONT" else "REAR",
                        selected = false,
                        enabled = !isAnyRecording &&
                            (!shouldUseSmoothBackend || smoothBackendReady),
                        onClick = { isFrontCamera = !isFrontCamera }
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .clip(RoundedCornerShape(40.dp))
            .background(
                when {
                    !enabled -> Color(0x553B3D42)
                    selected -> Color(0xFFE7B86B)
                    else -> Color(0x990C0D10)
                }
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = when {
                !enabled -> Color.White.copy(alpha = 0.35f)
                selected -> Color(0xFF17130D)
                else -> Color.White
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp
        )
    }
}
