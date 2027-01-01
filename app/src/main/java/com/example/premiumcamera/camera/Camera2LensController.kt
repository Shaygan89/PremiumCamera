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
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal data class OpenedCameraInfo(
    val cameraId: String,
    val streamSize: Size,
    val sensorOrientation: Int,
    val lensFacing: Int?
)

/**
 * Sequential Camera2 controller for independently addressable lenses.
 *
 * This class deliberately opens only one camera at a time. It reuses the same
 * compositor Surface when changing IDs and waits for the previous device's onClosed
 * callback before opening the next one.
 */
internal class Camera2LensController(
    context: Context,
    private val compositor: GlFrameCompositor,
    private val onOpened: (OpenedCameraInfo) -> Unit,
    private val onFailure: (String, Throwable?) -> Unit
) : AutoCloseable {

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("PremiumCamera-Camera2").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { command -> handler.post(command) }
    private val closingContinuations = java.util.IdentityHashMap<CameraDevice, () -> Unit>()
    private val closed = AtomicBoolean(false)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var currentInfo: OpenedCameraInfo? = null
    private var requestedCameraId: String? = null
    private var generation = 0

    fun open(cameraId: String) {
        handler.post {
            if (closed.get()) return@post
            if (cameraDevice != null) {
                onFailure("A camera is already open. Use switchTo() to change lenses.", null)
                return@post
            }
            openInternal(cameraId)
        }
    }

    fun switchTo(cameraId: String) {
        if (closed.get()) return
        compositor.beginLensTransition {
            handler.post {
                if (closed.get()) return@post
                if (currentInfo?.cameraId == cameraId && cameraDevice != null) return@post
                requestedCameraId = cameraId
                generation += 1
                closeCurrent {
                    if (!closed.get()) openInternal(cameraId)
                }
            }
        }
    }

    fun currentCameraId(): String? = currentInfo?.cameraId

    private fun openInternal(cameraId: String) {
        if (closed.get()) return
        if (cameraId !in manager.cameraIdList) {
            onFailure("Camera ID " + cameraId + " is no longer available.", null)
            return
        }

        val token = ++generation
        requestedCameraId = cameraId
        val characteristics = try {
            manager.getCameraCharacteristics(cameraId)
        } catch (error: Throwable) {
            onFailure("Could not read camera " + cameraId + " characteristics.", error)
            return
        }

        val streamSize = try {
            chooseStreamSize(characteristics)
        } catch (error: Throwable) {
            onFailure("Could not find a supported camera stream size.", error)
            return
        }

        try {
            compositor.setCameraBufferSize(streamSize.width, streamSize.height)
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (closed.get() || token != generation ||
                            requestedCameraId != cameraId
                        ) {
                            device.close()
                            return
                        }
                        cameraDevice = device
                        configureSession(device, cameraId, streamSize, characteristics, token)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        if (cameraDevice === device) {
                            cameraDevice = null
                            captureSession = null
                            currentInfo = null
                        }
                        device.close()
                        onFailure("Camera " + cameraId + " disconnected.", null)
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        if (cameraDevice === device) {
                            cameraDevice = null
                            captureSession = null
                            currentInfo = null
                        }
                        device.close()
                        onFailure("Camera " + cameraId + " failed with Camera2 error " +
                            error + ".", null)
                    }

                    override fun onClosed(device: CameraDevice) {
                        val continuation = closingContinuations.remove(device)
                        continuation?.invoke()
                    }
                },
                handler
            )
        } catch (error: Throwable) {
            onFailure("Could not open camera " + cameraId + ".", error)
        }
    }

    private fun configureSession(
        device: CameraDevice,
        cameraId: String,
        size: Size,
        characteristics: CameraCharacteristics,
        token: Int
    ) {
        val surface = compositorSurface()
        try {
            val output = OutputConfiguration(surface)
            val sessionConfiguration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(output),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (closed.get() || token != generation || cameraDevice !== device) {
                            session.close()
                            return
                        }

                        try {
                            val request = device.createCaptureRequest(
                                CameraDevice.TEMPLATE_RECORD
                            ).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

                                val afModes = characteristics.get(
                                    CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES
                                ).orEmpty()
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
                                ).orEmpty()
                                if (aeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON)) {
                                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                }

                                val stabilization = characteristics.get(
                                    CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
                                ).orEmpty()
                                if (stabilization.contains(
                                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                    )
                                ) {
                                    set(
                                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                    )
                                }
                            }.build()

                            session.setRepeatingRequest(request, null, handler)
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
                            onOpened(info)
                        } catch (error: Throwable) {
                            session.close()
                            onFailure("Could not start camera preview for ID " +
                                cameraId + ".", error)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        session.close()
                        onFailure("Camera " + cameraId + " rejected the recording preview session.", null)
                    }
                }
            )
            device.createCaptureSession(sessionConfiguration)
        } catch (error: Throwable) {
            onFailure("Could not configure camera " + cameraId + ".", error)
        }
    }

    private fun compositorSurface(): Surface {
        // The compositor owns this Surface and keeps it alive until backend shutdown.
        val field = GlFrameCompositor::class.java.getDeclaredField("cameraSurface")
        field.isAccessible = true
        return requireNotNull(field.get(compositor) as? Surface) {
            "The OpenGL camera input Surface is not ready."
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
        return (candidates.ifEmpty { sizes.filter { it.width <= 1920 && it.height <= 1080 } }
            .ifEmpty { sizes })
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.first()
    }

    private fun closeCurrent(afterClosed: () -> Unit) {
        val device = cameraDevice
        val session = captureSession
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

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.post {
            generation += 1
            val device = cameraDevice
            val session = captureSession
            cameraDevice = null
            captureSession = null
            currentInfo = null
            runCatching { session?.stopRepeating() }
            runCatching { session?.abortCaptures() }
            runCatching { session?.close() }
            if (device == null) {
                thread.quitSafely()
            } else {
                closingContinuations[device] = { thread.quitSafely() }
                runCatching { device.close() }.onFailure {
                    closingContinuations.remove(device)
                    thread.quitSafely()
                }
            }
        }
    }
}
