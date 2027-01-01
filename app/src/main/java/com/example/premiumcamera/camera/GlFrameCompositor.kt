package com.example.premiumcamera.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Camera2-to-EGL compositor. Its SurfaceTexture Surface remains stable across Camera2
 * device/session changes. During a handoff it retains the last complete rendered frame
 * and continues feeding the encoder at a fixed cadence.
 *
 * All EGL/GLES operations are confined to the private GL thread.
 */
internal class GlFrameCompositor(
    private val outputWidth: Int = 1920,
    private val outputHeight: Int = 1080,
    private val frameRate: Int = 30,
    private val onError: (Throwable) -> Unit
) : AutoCloseable {

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val TRANSITION_NS = 280_000_000L

        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTextureMatrix;
            uniform float uRotationQuarterTurns;
            uniform vec2 uCrop;
            varying vec2 vCameraUv;
            varying vec2 vSnapshotUv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vec2 p = aTexCoord - vec2(0.5);
                if (uRotationQuarterTurns > 0.5 && uRotationQuarterTurns < 1.5) {
                    p = vec2(p.y, -p.x);
                } else if (uRotationQuarterTurns >= 1.5 && uRotationQuarterTurns < 2.5) {
                    p = -p;
                } else if (uRotationQuarterTurns >= 2.5) {
                    p = vec2(-p.y, p.x);
                }
                p *= uCrop;
                vec2 uv = p + vec2(0.5);
                vSnapshotUv = uv;
                vCameraUv = (uTextureMatrix * vec4(uv, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCamera;
            uniform sampler2D uSnapshot;
            uniform float uBlend;
            uniform float uHasSnapshot;
            varying vec2 vCameraUv;
            varying vec2 vSnapshotUv;
            void main() {
                vec4 liveImage = texture2D(uCamera, vCameraUv);
                if (uHasSnapshot > 0.5) {
                    vec4 oldImage = texture2D(uSnapshot, vSnapshotUv);
                    gl_FragColor = mix(oldImage, liveImage, uBlend);
                } else {
                    gl_FragColor = liveImage;
                }
            }
        """

        private val VERTICES = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f
        )
    }

    private val thread = HandlerThread("PremiumCamera-GL").apply { start() }
    private val handler = Handler(thread.looper)
    private val ready = CountDownLatch(1)
    private val vertexBuffer = ByteBuffer.allocateDirect(VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(VERTICES); position(0) }

    @Volatile private var cameraSurface: Surface? = null
    @Volatile private var initializationFailure: Throwable? = null
    @Volatile private var closed = false
    private var initialized = false

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var bootstrapSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    val cameraInputSurface: Surface get() = requireNotNull(inputSurface)
    private var cameraTextureId = 0
    private var snapshotTextureId = 0
    private var snapshotFramebufferId = 0
    private var program = 0

    private var positionLocation = -1
    private var uvLocation = -1
    private var matrixLocation = -1
    private var rotationLocation = -1
    private var cropLocation = -1
    private var cameraSamplerLocation = -1
    private var snapshotSamplerLocation = -1
    private var blendLocation = -1
    private var snapshotEnabledLocation = -1

    private val textureMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var inputWidth = outputWidth
    private var inputHeight = outputHeight
    private var previewWidth = 0
    private var previewHeight = 0
    private var previewRotationDegrees = 90
    private var frameAvailable = false
    private var recording = false
    private var snapshotValid = false
    private var waitingForNewFrame = false
    private var transitionStartNs = 0L
    private var frameNumber = 0L
    private var nextFrameDeadlineMs = 0L
    private var recordingStartUptimeMs = 0L
    private var loopScheduled = false

    private val frameLoop = object : Runnable {
        override fun run() {
            loopScheduled = false
            if (closed || !initialized) return
            render()
            if (recording) {
                nextFrameDeadlineMs = recordingStartUptimeMs +
                    (frameNumber * 1_000L / frameRate)
                scheduleFrameLoop()
            }
        }
    }

    fun start(
        previewSurface: Surface?,
        previewWidth: Int,
        previewHeight: Int,
        previewRotationDegrees: Int = 90
    ): Surface {
        handler.post {
            try {
                this.previewWidth = previewWidth
                this.previewHeight = previewHeight
                this.previewRotationDegrees = normalizeRotation(previewRotationDegrees)
                initializeEgl()
                if (previewSurface != null && previewSurface.isValid &&
                    previewWidth > 0 && previewHeight > 0
                ) {
                    previewEglSurface = createWindowSurface(previewSurface)
                }
                createCameraInput()
                initialized = true
                ready.countDown()
                scheduleFrameLoop()
            } catch (error: Throwable) {
                initializationFailure = error
                ready.countDown()
                onError(error)
            }
        }

        check(ready.await(5, TimeUnit.SECONDS)) { "OpenGL initialization timed out." }
        initializationFailure?.let {
            throw IllegalStateException("OpenGL initialization failed.", it)
        }
        return requireNotNull(cameraSurface)
    }

    /** Applies the selected Camera2 stream size before a capture session is configured. */
    fun setCameraBufferSize(width: Int, height: Int) {
        require(width > 0 && height > 0)
        runOnGlAndWait {
            inputWidth = width
            inputHeight = height
            surfaceTexture?.setDefaultBufferSize(width, height)
        }
    }

    fun updatePreviewSurface(
        surface: Surface?,
        width: Int,
        height: Int,
        rotation: Int,
        onComplete: (() -> Unit)? = null
    ) {
        handler.post {
            try {
                if (!initialized || closed) return@post
                makeCurrent(bootstrapSurface)
                destroySurface(previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
                previewWidth = width
                previewHeight = height
                previewRotationDegrees = normalizeRotation(rotation)
                if (surface != null && surface.isValid && width > 0 && height > 0) {
                    previewEglSurface = createWindowSurface(surface)
                }
                render()
            } catch (error: Throwable) {
                onError(error)
            } finally {
                onComplete?.invoke()
            }
        }
    }

    fun setPreviewRotation(rotationDegrees: Int) {
        handler.post {
            previewRotationDegrees = normalizeRotation(rotationDegrees)
        }
    }

    /** Attach one persistent MediaCodec input surface for the entire recording. */
    fun attachEncoderSurface(
        surface: Surface,
        onComplete: ((Throwable?) -> Unit)? = null
    ) {
        handler.post {
            var failure: Throwable? = null
            try {
                check(initialized && !closed) { "The compositor is not ready." }
                makeCurrent(bootstrapSurface)
                destroySurface(encoderEglSurface)
                encoderEglSurface = createWindowSurface(surface)
                frameNumber = 0L
                recordingStartUptimeMs = SystemClock.uptimeMillis()
                nextFrameDeadlineMs = recordingStartUptimeMs
                recording = true
                scheduleFrameLoop()
            } catch (error: Throwable) {
                failure = error
                onError(error)
            }
            onComplete?.invoke(failure)
        }
    }

    fun detachEncoderSurface(onComplete: ((Throwable?) -> Unit)? = null) {
        handler.post {
            var failure: Throwable? = null
            try {
                recording = false
                nextFrameDeadlineMs = 0L
                handler.removeCallbacks(frameLoop)
                loopScheduled = false
                makeCurrent(bootstrapSurface)
                destroySurface(encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            } catch (error: Throwable) {
                failure = error
                onError(error)
            }
            onComplete?.invoke(failure)
        }
    }

    /**
     * Copy the currently displayed sensor frame to a 2D texture before Camera2 closes
     * the old device. The same image is reused until a new sensor frame is latched.
     */
    fun beginLensTransition(onComplete: (() -> Unit)? = null) {
        handler.post {
            try {
                check(initialized && !closed) { "The compositor is not ready." }
                if (frameAvailable) updateCameraTexture()
                captureCurrentFrame()
                snapshotValid = true
                waitingForNewFrame = true
                transitionStartNs = 0L
            } catch (error: Throwable) {
                onError(error)
            } finally {
                onComplete?.invoke()
            }
        }
    }

    private fun initializeEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "No EGL display." }
        val versions = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1)) {
            "Could not initialize EGL."
        }

        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(
            eglDisplay, attrs, 0, configs, 0, 1, count, 0
        ) && count[0] > 0) { "No recordable EGL config." }
        eglConfig = configs[0]

        eglContext = EGL14.eglCreateContext(
            eglDisplay, requireNotNull(eglConfig), EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "Could not create EGL context." }

        bootstrapSurface = EGL14.eglCreatePbufferSurface(
            eglDisplay,
            requireNotNull(eglConfig),
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0
        )
        check(bootstrapSurface != EGL14.EGL_NO_SURFACE) { "Could not create EGL pbuffer." }
        makeCurrent(bootstrapSurface)
        createProgram()
        createTextures()
    }

    private fun createCameraInput() {
        val texture = IntArray(1)
        GLES20.glGenTextures(1, texture, 0)
        cameraTextureId = texture[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        setTextureParameters(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        surfaceTexture = SurfaceTexture(cameraTextureId).apply {
            setDefaultBufferSize(inputWidth, inputHeight)
            setOnFrameAvailableListener({
                frameAvailable = true
                if (!recording) scheduleFrameLoop()
            }, handler)
        }
        inputSurface = Surface(requireNotNull(surfaceTexture))
        cameraSurface = inputSurface
        checkGl("Camera input texture initialization")
    }

    private fun setTextureParameters(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun createTextures() {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        snapshotTextureId = textures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, snapshotTextureId)
        setTextureParameters(GLES20.GL_TEXTURE_2D)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            outputWidth, outputHeight, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )

        val framebuffers = IntArray(1)
        GLES20.glGenFramebuffers(1, framebuffers, 0)
        snapshotFramebufferId = framebuffers[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapshotFramebufferId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, snapshotTextureId, 0
        )
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) ==
            GLES20.GL_FRAMEBUFFER_COMPLETE) { "Snapshot framebuffer is incomplete." }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun createProgram() {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Shader link failed: " + GLES20.glGetProgramInfoLog(program)
        }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)

        positionLocation = GLES20.glGetAttribLocation(program, "aPosition")
        uvLocation = GLES20.glGetAttribLocation(program, "aTexCoord")
        matrixLocation = GLES20.glGetUniformLocation(program, "uTextureMatrix")
        rotationLocation = GLES20.glGetUniformLocation(program, "uRotationQuarterTurns")
        cropLocation = GLES20.glGetUniformLocation(program, "uCrop")
        cameraSamplerLocation = GLES20.glGetUniformLocation(program, "uCamera")
        snapshotSamplerLocation = GLES20.glGetUniformLocation(program, "uSnapshot")
        blendLocation = GLES20.glGetUniformLocation(program, "uBlend")
        snapshotEnabledLocation = GLES20.glGetUniformLocation(program, "uHasSnapshot")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Shader compilation failed: " + GLES20.glGetShaderInfoLog(shader)
        }
        return shader
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        val result = EGL14.eglCreateWindowSurface(
            eglDisplay, requireNotNull(eglConfig), surface,
            intArrayOf(EGL14.EGL_NONE), 0
        )
        check(result != EGL14.EGL_NO_SURFACE) { "Could not create EGL window surface." }
        return result
    }

    private fun updateCameraTexture() {
        val texture = surfaceTexture ?: return
        texture.updateTexImage()
        texture.getTransformMatrix(textureMatrix)
        frameAvailable = false
        if (waitingForNewFrame) {
            waitingForNewFrame = false
            transitionStartNs = System.nanoTime()
        }
    }

    private fun captureCurrentFrame() {
        makeCurrent(bootstrapSurface)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapshotFramebufferId)
        GLES20.glViewport(0, 0, outputWidth, outputHeight)
        // Do not sample snapshotTexture while rendering into that same FBO.
        // The shader's uHasSnapshot=0 branch samples only the live camera texture.
        drawQuad(0, 1f, 0f, 1f, 1f)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        checkGl("Capture transition snapshot")
    }

    private fun render() {
        if (!initialized || closed) return
        try {
            if (frameAvailable) updateCameraTexture()

            val now = System.nanoTime()
            val blend = when {
                !snapshotValid -> 1f
                waitingForNewFrame -> 0f
                transitionStartNs == 0L -> 1f
                else -> ((now - transitionStartNs).toFloat() / TRANSITION_NS)
                    .coerceIn(0f, 1f)
            }
            if (blend >= 1f && transitionStartNs != 0L) {
                snapshotValid = false
                waitingForNewFrame = false
                transitionStartNs = 0L
            }

            // Submit the recording frame first so preview-vsync cannot delay the encoder.
            if (recording && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                val ptsNs = frameNumber * 1_000_000_000L / frameRate
                drawOutput(
                    encoderEglSurface, outputWidth, outputHeight,
                    0, blend, snapshotValid, ptsNs
                )
                frameNumber++
            }
            if (previewEglSurface != EGL14.EGL_NO_SURFACE &&
                previewWidth > 0 && previewHeight > 0
            ) {
                drawOutput(
                    previewEglSurface, previewWidth, previewHeight,
                    previewRotationDegrees, blend, snapshotValid, null
                )
            }
        } catch (error: Throwable) {
            onError(error)
            recording = false
        }
    }

    private fun drawOutput(
        target: EGLSurface,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        blend: Float,
        hasSnapshot: Boolean,
        ptsNs: Long?
    ) {
        makeCurrent(target)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val sourceAspect = if (rotationDegrees % 180 != 0) {
            inputHeight.toFloat() / max(1, inputWidth)
        } else {
            inputWidth.toFloat() / max(1, inputHeight)
        }
        val targetAspect = width.toFloat() / height
        val cropX = if (sourceAspect > targetAspect) targetAspect / sourceAspect else 1f
        val cropY = if (sourceAspect < targetAspect) sourceAspect / targetAspect else 1f
        drawQuad(rotationDegrees, blend, if (hasSnapshot) 1f else 0f, cropX, cropY)

        if (ptsNs != null) {
            check(EGLExt.eglPresentationTimeANDROID(eglDisplay, target, ptsNs)) {
                "Could not assign video frame timestamp."
            }
        }
        check(EGL14.eglSwapBuffers(eglDisplay, target)) { "EGL frame submission failed." }
    }

    private fun drawQuad(
        rotationDegrees: Int,
        blend: Float,
        hasSnapshot: Float,
        cropX: Float,
        cropY: Float
    ) {
        GLES20.glUseProgram(program)
        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
        vertexBuffer.position(2)
        GLES20.glEnableVertexAttribArray(uvLocation)
        GLES20.glVertexAttribPointer(uvLocation, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)

        GLES20.glUniformMatrix4fv(matrixLocation, 1, false, textureMatrix, 0)
        val quarterTurns = normalizeRotation(rotationDegrees) / 90f
        GLES20.glUniform1f(rotationLocation, quarterTurns)
        GLES20.glUniform2f(cropLocation, cropX, cropY)
        GLES20.glUniform1f(blendLocation, blend)
        GLES20.glUniform1f(snapshotEnabledLocation, hasSnapshot)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glUniform1i(cameraSamplerLocation, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, snapshotTextureId)
        GLES20.glUniform1i(snapshotSamplerLocation, 1)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionLocation)
        GLES20.glDisableVertexAttribArray(uvLocation)
    }

    private fun normalizeRotation(degrees: Int): Int =
        ((degrees % 360) + 360) % 360

    private fun makeCurrent(surface: EGLSurface) {
        check(surface != EGL14.EGL_NO_SURFACE &&
            EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
        ) { "Could not activate EGL surface." }
    }

    private fun scheduleFrameLoop() {
        if (closed || loopScheduled) return
        loopScheduled = true
        if (recording) {
            handler.postAtTime(frameLoop, nextFrameDeadlineMs)
        } else {
            handler.post(frameLoop)
        }
    }

    private fun destroySurface(surface: EGLSurface) {
        if (surface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(eglDisplay, surface)
        }
    }

    private fun checkGl(operation: String) {
        val error = GLES20.glGetError()
        check(error == GLES20.GL_NO_ERROR) { operation + " failed (GL 0x" +
            Integer.toHexString(error) + ")." }
    }

    private fun runOnGlAndWait(action: () -> Unit) {
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        handler.post {
            try {
                check(initialized && !closed) { "The compositor is not ready." }
                action()
            } catch (error: Throwable) {
                failure = error
            } finally {
                latch.countDown()
            }
        }
        check(latch.await(3, TimeUnit.SECONDS)) { "GL operation timed out." }
        failure?.let { throw IllegalStateException("GL operation failed.", it) }
    }

    override fun close() {
        val latch = CountDownLatch(1)
        handler.post {
            if (!closed) {
                closed = true
                handler.removeCallbacksAndMessages(null)
                recording = false
                makeCurrentOrNothing()
                if (cameraTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(cameraTextureId), 0)
                }
                if (snapshotTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(snapshotTextureId), 0)
                }
                if (snapshotFramebufferId != 0) {
                    GLES20.glDeleteFramebuffers(1, intArrayOf(snapshotFramebufferId), 0)
                }
                if (program != 0) GLES20.glDeleteProgram(program)

                destroySurface(previewEglSurface)
                destroySurface(encoderEglSurface)
                destroySurface(bootstrapSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
                encoderEglSurface = EGL14.EGL_NO_SURFACE
                bootstrapSurface = EGL14.EGL_NO_SURFACE
                runCatching { inputSurface?.release() }
                runCatching { surfaceTexture?.release() }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    runCatching {
                        EGL14.eglMakeCurrent(
                            eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT
                        )
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                        EGL14.eglTerminate(eglDisplay)
                    }
                }
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun makeCurrentOrNothing() {
        if (bootstrapSurface != EGL14.EGL_NO_SURFACE) {
            runCatching { makeCurrent(bootstrapSurface) }
        }
    }
}
