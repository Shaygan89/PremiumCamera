package com.example.premiumcamera.camera

import android.content.Context
import android.net.Uri
import android.view.Surface
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Experimental recording backend:
 * Camera2 -> stable SurfaceTexture -> EGL compositor -> persistent MediaCodec -> MP4.
 *
 * It owns its camera session and must not be used at the same time as CameraX.
 * The caller is responsible for unbinding CameraX before creating this backend.
 */
internal class SeamlessCameraBackend(
    context: Context,
    previewSurface: Surface?,
    previewWidth: Int,
    previewHeight: Int,
    initialCameraId: String,
    private val onCameraReady: (OpenedCameraInfo) -> Unit,
    private val onFailure: (String, Throwable?) -> Unit
) : AutoCloseable {

    private val appContext = context.applicationContext
    private val released = AtomicBoolean(false)
    private val operationLock = Any()

    private val compositor = GlFrameCompositor(
        onError = { error -> onFailure("OpenGL compositor failure: " +
            (error.message ?: "unknown error"), error) }
    )

    private val cameraController: Camera2LensController
    @Volatile private var activeMediaSession: EncodedMediaSession? = null
    @Volatile private var stopInProgress = false

    init {
        compositor.start(
            previewSurface = previewSurface,
            previewWidth = previewWidth,
            previewHeight = previewHeight,
            previewRotationDegrees = 90
        )
        cameraController = Camera2LensController(
            context = appContext,
            compositor = compositor,
            onOpened = { info ->
                onCameraReady(info)
            },
            onFailure = { message, error ->
                onFailure(message, error)
            }
        )
        cameraController.open(initialCameraId)
    }

    fun switchCamera(cameraId: String) {
        if (released.get()) return
        cameraController.switchTo(cameraId)
    }

    fun updatePreviewSurface(
        surface: Surface?,
        width: Int,
        height: Int,
        rotationDegrees: Int = 90
    ) {
        if (released.get()) return
        compositor.updatePreviewSurface(surface, width, height, rotationDegrees)
    }

    fun startRecording(
        includeAudio: Boolean,
        onStarted: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        synchronized(operationLock) {
            if (released.get()) {
                onError(IllegalStateException("The smooth camera backend has been released."))
                return
            }
            if (activeMediaSession != null || stopInProgress) {
                onError(IllegalStateException("A recording is already active or stopping."))
                return
            }

            val session = try {
                EncodedMediaSession(
                    context = appContext,
                    includeAudio = includeAudio,
                    width = 1920,
                    height = 1080,
                    frameRate = 30,
                    videoBitRate = 12_000_000,
                    orientationHint = 90
                ).also { it.start() }
            } catch (error: Throwable) {
                onError(error)
                return
            }

            activeMediaSession = session
            compositor.attachEncoderSurface(session.inputSurface) {
                if (released.get()) {
                    activeMediaSession = null
                    session.close()
                    onError(IllegalStateException("Backend was released while starting video."))
                } else {
                    onStarted()
                }
            }
        }
    }

    /**
     * Stops EGL frame submission first, then drains both codecs and finalizes the MP4
     * on a worker thread. The returned URI is ready to open after the callback.
     */
    fun stopRecording(
        onCompleted: (Uri?, Throwable?) -> Unit
    ) {
        val session: EncodedMediaSession
        synchronized(operationLock) {
            session = activeMediaSession ?: run {
                onCompleted(null, IllegalStateException("There is no active smooth recording."))
                return
            }
            if (stopInProgress) {
                onCompleted(null, IllegalStateException("The recording is already stopping."))
                return
            }
            stopInProgress = true
        }

        compositor.detachEncoderSurface {
            thread(name = "PremiumCamera-Finalize", isDaemon = true) {
                var uri: Uri? = null
                var failure: Throwable? = null
                try {
                    uri = session.stopAndFinalize()
                } catch (error: Throwable) {
                    failure = error
                    runCatching { session.close() }
                } finally {
                    synchronized(operationLock) {
                        if (activeMediaSession === session) activeMediaSession = null
                        stopInProgress = false
                    }
                }
                onCompleted(uri, failure)
            }
        }
    }

    /**
     * Release in dependency order: finish recording, close Camera2, then destroy EGL.
     */
    fun release(onCompleted: (() -> Unit)? = null) {
        if (!released.compareAndSet(false, true)) {
            onCompleted?.invoke()
            return
        }

        val releaseCameraAndGl = {
            cameraController.close {
                compositor.close()
                onCompleted?.invoke()
            }
        }

        val session = activeMediaSession
        if (session != null && !stopInProgress) {
            // The backend is being dismissed; a background worker can safely finalize.
            synchronized(operationLock) {
                stopInProgress = true
            }
            compositor.detachEncoderSurface {
                thread(name = "PremiumCamera-Release", isDaemon = true) {
                    try {
                        session.stopAndFinalize()
                    } catch (error: Throwable) {
                        onFailure("Could not finalize the recording during camera shutdown.",
                            error)
                        runCatching { session.close() }
                    } finally {
                        synchronized(operationLock) {
                            activeMediaSession = null
                            stopInProgress = false
                        }
                        releaseCameraAndGl()
                    }
                }
            }
        } else {
            releaseCameraAndGl()
        }
    }

    override fun close() {
        release()
    }
}
