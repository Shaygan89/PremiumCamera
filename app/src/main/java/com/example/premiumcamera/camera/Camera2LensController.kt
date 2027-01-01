package com.example.premiumcamera.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal data class OpenedCameraInfo(
    val cameraId: String,
    val streamSize: Size,
    val sensorOrientation: Int,
    val lensFacing: Int?
)

/**
 * Sequential Camera2 controller. It never attempts simultaneous opening of sensors:
 * the previous device's onClosed callback is observed before the next ID is opened.
 */
internal class Camera2LensController(
    context: Context,
    private val compositor: GlFrameCompositor,
    private val onOpened: (OpenedCameraInfo) -> Unit,
    private val onFailure: (String, Throwable?) -> Unit
) : AutoCloseable {

    companion object {
        private const val TAG = "PremiumCamera-Camera2"
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("PremiumCamera-Camera2").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { command -> handler.post(command) }
    private val closingContinuations = java.util.IdentityHashMap<CameraDevice, () -> Unit>()
    private val closed = AtomicBoolean(false)

    init {
        Log.i(TAG, "Controller created; CameraManager IDs=${manager.cameraIdList.joinToString()}")
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    @Volatile private var currentInfo: OpenedCameraInfo? = null
    private var requestedCameraId: String? = null
    private var openPending = false
    private var switchInProgress = false
    private var queuedCameraId: String? = null
    private var shutdownCallback: (() -> Unit)? = null
    private var shutdownFinished = false
    private var generation = 0

    fun open(cameraId: String) {
        Log.i(TAG, "open() requested for cameraId=$cameraId")
        handler.post {
            if (closed.get()) {
                Log.w(TAG, "Ignoring open($cameraId): controller is closed")
                return@post
            }
            Log.i(TAG, "open() executing on Camera2 thread for cameraId=$cameraId")
            if (cameraDevice != null || openPending) {
                onFailure("A camera is already open. Use switchTo() to change lenses.", null)
                return@post
            }
            openInternal(cameraId, isSwitch = false)
        }
    }

    fun switchTo(cameraId: String) {
        if (closed.get()) return
        handler.post {
            if (closed.get()) return@post
            queuedCameraId = cameraId
            if (switchInProgress) return@post
            if (currentInfo?.cameraId == cameraId && cameraDevice != null) {
                queuedCameraId = null
                return@post
            }
            switchInProgress = true
            compositor.beginLensTransition {
                handler.post {
                    if (closed.get()) return@post
                    generation += 1
                    closeCurrent {
                        val target = queuedCameraId
                        queuedCameraId = null
                        if (target != null && !closed.get()) {
                            openInternal(target, isSwitch = true)
                        } else {
                            switchInProgress = false
                        }
                    }
                }
            }
        }
    }

    fun currentCameraId(): String? = currentInfo?.cameraId

    private fun openInternal(cameraId: String, isSwitch: Boolean) {
        Log.i(TAG, "openInternal(cameraId=$cameraId, isSwitch=$isSwitch)")
        if (closed.get()) {
            Log.w(TAG, "openInternal ignored: controller is closed")
            return
        }
        if (cameraId !in manager.cameraIdList) {
            switchInProgress = false
            onFailure("Camera ID " + cameraId + " is no longer available.", null)
            return
        }

        val token = ++generation
        requestedCameraId = cameraId
        val characteristics = try {
            manager.getCameraCharacteristics(cameraId)
        } catch (error: Throwable) {
            switchInProgress = false
            onFailure("Could not read camera " + cameraId + " characteristics.", error)
            return
        }

        Log.i(
            TAG,
            "Camera $cameraId characteristics loaded; hardwareLevel=" +
                characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        )

        val streamSize = try {
            chooseStreamSize(characteristics)
        } catch (error: Throwable) {
            switchInProgress = false
            onFailure("Could not find a supported camera stream size.", error)
            return
        }

        try {
            Log.i(TAG, "Selected stream size for camera $cameraId: ${streamSize.width}x${streamSize.height}")
            Log.d(TAG, "Updating GL SurfaceTexture buffer size")
            compositor.setCameraBufferSize(streamSize.width, streamSize.height)
            Log.d(TAG, "GL SurfaceTexture buffer size updated; requesting CameraManager.openCamera")
            openPending = true
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        Log.i(TAG, "CameraManager.onOpened(cameraId=$cameraId)")
                        openPending = false
                        if (closed.get()) {
                            closingContinuations[device] = { finishShutdown() }
                            device.close()
                            return
                        }
                        if (token != generation || requestedCameraId != cameraId) {
                            device.close()
                            return
                        }
                        cameraDevice = device
                        configureSession(device, cameraId, streamSize, characteristics, token, isSwitch)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        Log.e(TAG, "CameraManager.onDisconnected(cameraId=$cameraId)")
                        openPending = false
                        if (cameraDevice === device) {
                            cameraDevice = null
                            captureSession = null
                            currentInfo = null
                        }
                        device.close()
                        switchInProgress = false
                        if (!closed.get()) onFailure("Camera " + cameraId + " disconnected.", null)
                        else finishShutdown()
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        Log.e(TAG, "CameraManager.onError(cameraId=$cameraId, error=$error)")
                        openPending = false
                        if (cameraDevice === device) {
                            cameraDevice = null
                            captureSession = null
                            currentInfo = null
                        }
                        device.close()
                        switchInProgress = false
                        if (!closed.get()) {
                            onFailure(
                                "Camera " + cameraId + " failed with Camera2 error " + error + ".",
                                null
                            )
                        } else {
                            finishShutdown()
                        }
                    }

                    override fun onClosed(device: CameraDevice) {
                        Log.i(TAG, "CameraDevice.onClosed(cameraId=${device.id})")
                        closingContinuations.remove(device)?.invoke()
                        if (closed.get() && !openPending && cameraDevice == null) {
                            finishShutdown()
                        }
                    }
                },
                handler
            )
            Log.i(TAG, "CameraManager.openCamera request submitted for cameraId=$cameraId")
        } catch (error: Throwable) {
            Log.e(TAG, "openCamera path failed for cameraId=$cameraId", error)
            openPending = false
            switchInProgress = false
            onFailure("Could not open camera " + cameraId + ".", error)
            if (closed.get()) finishShutdown()
        }
    }

    private fun configureSession(
        device: CameraDevice,
        cameraId: String,
        size: Size,
        characteristics: CameraCharacteristics,
        token: Int,
        isSwitch: Boolean
    ) {
        Log.i(TAG, "configureSession(cameraId=$cameraId, size=${size.width}x${size.height})")
        val surface = compositor.cameraInputSurface
        try {
            val sessionConfiguration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(surface)),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        Log.i(TAG, "CameraCaptureSession.onConfigured(cameraId=$cameraId)")
                        if (closed.get() || token != generation || cameraDevice !== device) {
                            session.close()
                            return
                        }

                        try {
                            val requestBuilder = device.createCaptureRequest(
                                CameraDevice.TEMPLATE_RECORD
                            ).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

                                val afModes = characteristics.get(
                                    CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
                                ) ?: intArrayOf()
                                if (afModes.contains(
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                    )
                                ) {
                                    set(
                                        CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                    )
                                }

                                val aeModes = characteristics.get(
                                    CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES
                                ) ?: intArrayOf()
                                if (aeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON)) {
                                    set(
                                        CaptureRequest.CONTROL_AE_MODE,
                                        CaptureRequest.CONTROL_AE_MODE_ON
                                    )
                                }

                                val stabilizationModes = characteristics.get(
                                    CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
                                ) ?: intArrayOf()
                                if (stabilizationModes.contains(
                                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                    )
                                ) {
                                    set(
                                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                    )
                                }
                            }

                            Log.d(TAG, "Submitting repeating capture request for cameraId=$cameraId")
                            session.setRepeatingRequest(requestBuilder.build(), null, handler)
                            Log.i(TAG, "Repeating capture request accepted for cameraId=$cameraId")
                            captureSession = session
                            val info = OpenedCameraInfo(
                                cameraId = cameraId,
                                streamSize = size,
                                sensorOrientation = characteristics.get(
                                    CameraCharacteristics.SENSOR_ORIENTATION
                                ) ?: 0,
                                lensFacing = characteristics.get(
                                    CameraCharacteristics.LENS_FACING
                                )
                            )
                            currentInfo = info
                            if (isSwitch) {
                                switchInProgress = false
                                val queued = queuedCameraId
                                if (queued != null && queued != cameraId) {
                                    switchTo(queued)
                                } else {
                                    queuedCameraId = null
                                }
                            }
                            Log.i(TAG, "Camera $cameraId is ready; notifying UI")
                            onOpened(info)
                        } catch (error: Throwable) {
                            Log.e(TAG, "Could not start preview for cameraId=$cameraId", error)
                            session.close()
                            switchInProgress = false
                            onFailure(
                                "Could not start the camera preview for ID " + cameraId + ".",
                                error
                            )
                            closeCurrent {}
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "CameraCaptureSession.onConfigureFailed(cameraId=$cameraId)")
                        session.close()
                        switchInProgress = false
                        onFailure(
                            "Camera " + cameraId + " rejected the preview session at " +
                                size.width + "x" + size.height + ".",
                            null
                        )
                        closeCurrent {}
                    }
                }
            )
            device.createCaptureSession(sessionConfiguration)
        } catch (error: Throwable) {
            Log.e(TAG, "createCaptureSession failed for cameraId=$cameraId", error)
            switchInProgress = false
            onFailure("Could not configure camera " + cameraId + ".", error)
            closeCurrent {}
        }
    }

    private fun chooseStreamSize(characteristics: CameraCharacteristics): Size {
        val map = characteristics.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ) ?: throw IllegalStateException("Camera has no stream configuration map.")
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) {
            throw IllegalStateException("Camera does not support SurfaceTexture output.")
        }

        val candidates = sizes.filter {
            it.width <= 1920 && it.height <= 1080 &&
                it.width.toLong() * 9L == it.height.toLong() * 16L
        }
        return (candidates.ifEmpty {
            sizes.filter { it.width <= 1920 && it.height <= 1080 }
        }.ifEmpty { sizes })
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.first()
    }

    private fun closeCurrent(afterClosed: () -> Unit) {
        val device = cameraDevice
        val session = captureSession
        Log.i(TAG, "closeCurrent(device=${device?.id}, sessionPresent=${session != null})")
        cameraDevice = null
        captureSession = null
        currentInfo = null
        runCatching { session?.stopRepeating() }
        runCatching { session?.abortCaptures() }
        runCatching { session?.close() }

        if (device == null) {
            afterClosed()
            return
        }

        closingContinuations[device] = afterClosed
        try {
            device.close()
        } catch (error: Throwable) {
            closingContinuations.remove(device)
            afterClosed()
        }
    }

    fun close(afterClosed: (() -> Unit)?) {
        if (!closed.compareAndSet(false, true)) {
            afterClosed?.invoke()
            return
        }

        Log.i(TAG, "close() requested")
        handler.post {
            shutdownCallback = afterClosed
            shutdownFinished = false
            generation += 1
            queuedCameraId = null
            switchInProgress = false

            val device = cameraDevice
            val session = captureSession
            cameraDevice = null
            captureSession = null
            currentInfo = null
            runCatching { session?.stopRepeating() }
            runCatching { session?.abortCaptures() }
            runCatching { session?.close() }

            if (device != null) {
                closingContinuations[device] = { finishShutdown() }
                runCatching { device.close() }.onFailure {
                    closingContinuations.remove(device)
                    finishShutdown()
                }
            } else if (!openPending) {
                finishShutdown()
            }
            // If openCamera() is still pending, onOpened/onError finishes shutdown.
        }
    }

    private fun finishShutdown() {
        if (shutdownFinished) return
        shutdownFinished = true
        val callback = shutdownCallback
        shutdownCallback = null
        callback?.invoke()
        thread.quitSafely()
    }

    override fun close() = close(null)
}
