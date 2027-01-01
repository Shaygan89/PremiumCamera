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
    private val releaseCallbacks = ArrayList<() -> Unit>()
    private var releaseCompleted = false
    private val releaseStarted = AtomicBoolean(false)

    private val compositor = GlFrameCompositor(
        onError = { error ->
            onFailure(
                "OpenGL compositor failure: " + (error.message ?: "unknown error"),
                error
            )
        }
    )

    private val cameraController: Camera2LensController
    @Volatile private var activeMediaSession: EncodedMediaSession? = null
    @Volatile private var activeCameraInfo: OpenedCameraInfo? = null
    private var stopInProgress = false

    init {
        try {
            compositor.start(
                previewSurface = previewSurface,
                previewWidth = previewWidth,
                previewHeight = previewHeight,
                previewRotationDegrees = 90
            )
        } catch (error: Throwable) {
            compositor.close()
            throw error
        }

        cameraController = Camera2LensController(
            context = appContext,
            compositor = compositor,
            onOpened = { info ->
                activeCameraInfo = info
                compositor.setPreviewRotation(info.sensorOrientation)
                onCameraReady(info)
            },
            onFailure = { message, error ->
                if (message.startsWith("Camera ") && message.contains("disconnected")) {
                    activeCameraInfo = null
                }
                onFailure(message, error)
            }
        )
        cameraController.open(initialCameraId)
    }

    fun switchCamera(cameraId: String) {
        if (!released.get()) cameraController.switchTo(cameraId)
    }

    fun updatePreviewSurface(
        surface: Surface?,
        width: Int,
        height: Int,
        rotationDegrees: Int = 90,
        onComplete: (() -> Unit)? = null
    ) {
        if (!released.get()) {
            compositor.updatePreviewSurface(
                surface, width, height, rotationDegrees, onComplete
            )
        } else {
            onComplete?.invoke()
        }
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
                    orientationHint = activeCameraInfo?.sensorOrientation ?: 90
                ).also { it.start() }
            } catch (error: Throwable) {
                onError(error)
                return
            }

            activeMediaSession = session
            compositor.attachEncoderSurface(session.inputSurface) { attachError ->
                if (attachError != null) {
                    synchronized(operationLock) {
                        if (activeMediaSession === session) activeMediaSession = null
                    }
                    session.close()
                    onError(attachError)
                } else if (!released.get()) {
                    onStarted()
                }
            }
        }
    }

    /**
     * Stops EGL frame submission first, then drains codecs/finalizes MP4 on a worker.
     */
    fun stopRecording(onCompleted: (Uri?, Throwable?) -> Unit) {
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

        compositor.detachEncoderSurface { detachError ->
            thread(name = "PremiumCamera-Finalize", isDaemon = true) {
                var uri: Uri? = null
                var failure: Throwable? = detachError
                try {
                    if (detachError != null) {
                        session.close()
                    } else {
                        uri = session.stopAndFinalize()
                    }
                } catch (error: Throwable) {
                    failure = error
                    runCatching { session.close() }
                }

                val mustRelease = synchronized(operationLock) {
                    if (activeMediaSession === session) activeMediaSession = null
                    stopInProgress = false
                    released.get()
                }
                onCompleted(uri, failure)
                if (mustRelease) releaseCameraAndGl()
            }
        }
    }

    /**
     * Release order is recording -> Camera2 device -> EGL. If a user stop is already
     * draining, shutdown waits for that operation rather than racing it.
     */
    fun release(onCompleted: (() -> Unit)? = null) {
        if (onCompleted != null) {
            val completeAlready = synchronized(operationLock) {
                if (releaseCompleted) true else {
                    releaseCallbacks += onCompleted
                    false
                }
            }
            if (completeAlready) {
                onCompleted()
                return
            }
        }
        if (!released.compareAndSet(false, true)) return

        val session: EncodedMediaSession?
        val shouldWait: Boolean
        synchronized(operationLock) {
            session = activeMediaSession
            shouldWait = stopInProgress
            if (session != null && !shouldWait) stopInProgress = true
        }

        if (shouldWait) return
        if (session == null) {
            releaseCameraAndGl()
            return
        }

        compositor.detachEncoderSurface { detachError ->
            thread(name = "PremiumCamera-Release", isDaemon = true) {
                try {
                    if (detachError != null) {
                        throw IOException("Could not detach the encoder surface.", detachError)
                    }
                    session.stopAndFinalize()
                } catch (error: Throwable) {
                    onFailure(
                        "Could not finalize the recording during camera shutdown.",
                        error
                    )
                    runCatching { session.close() }
                } finally {
                    synchronized(operationLock) {
                        if (activeMediaSession === session) activeMediaSession = null
                        stopInProgress = false
                    }
                    releaseCameraAndGl()
                }
            }
        }
    }

    private fun releaseCameraAndGl() {
        if (!releaseStarted.compareAndSet(false, true)) return
        cameraController.close {
            compositor.close()
            val callbacks = synchronized(operationLock) {
                releaseCompleted = true
                releaseCallbacks.toList().also { releaseCallbacks.clear() }
            }
            callbacks.forEach { callback -> runCatching { callback() } }
        }
    }

    override fun close() {
        release()
    }
}
