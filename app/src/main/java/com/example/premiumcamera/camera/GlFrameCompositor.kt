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
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Receives Camera2 frames as an external OES texture and renders them to a preview
 * surface and, while recording, to a persistent MediaCodec input surface.
 *
 * A fixed-rate encoder render loop repeats the last valid texture during camera
 * handoff. [beginLensTransition] snapshots that texture so the first frames from
 * the next lens can be blended in without restarting the video encoder.
 */
internal class GlFrameCompositor(
    private val outputWidth: Int = 1920,
    private val outputHeight: Int = 1080,
    private val frameRate: Int = 30,
    private val onCameraSurfaceReady: (Surface) -> Unit,
    private val onError: (Throwable) -> Unit
) : AutoCloseable {

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val FRAME_INTERVAL_MS = 1000L / 30L
        private const val TRANSITION_DURATION_NS = 280_000_000L

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTextureMatrix;
            uniform float uRotatePreview;
            uniform vec2 uCropScale;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = aPosition;
                vec2 p = aTexCoord - vec2(0.5, 0.5);
                if (uRotatePreview > 0.5) {
                    p = vec2(p.y, -p.x);
                }
                p *= uCropScale;
                vec2 uv = p + vec2(0.5, 0.5);
                vTextureCoord = (uTextureMatrix * vec4(uv, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uCameraTexture;
            uniform sampler2D uSnapshotTexture;
            uniform float uTransition;
            uniform float uHasSnapshot;
            varying vec2 vTextureCoord;
            void main() {
                vec4 currentFrame = texture2D(uCameraTexture, vTextureCoord);
                vec4 previousFrame = texture2D(uSnapshotTexture, vTextureCoord);
                gl_FragColor = mix(previousFrame, currentFrame, uTransition * uHasSnapshot
                    + (1.0 - uHasSnapshot));
            }
        """

        private val FULLSCREEN_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f
        )
    }

    private val glThread = HandlerThread("PremiumCamera-GL").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val readyLatch = CountDownLatch(1)

    @Volatile private var sourceSurface: Surface? = null
    @Volatile private var failure: Throwable? = null
    @Volatile private var initialized = false
    private var closed = false

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWidth = 0
    private var previewHeight = 0
    private var encoderInputSurface: Surface? = null

    private var cameraTextureId = 0
    private var snapshotTextureId = 0
    private var snapshotFramebufferId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var cameraInputSurface: Surface? = null

    private var shaderProgram = 0
    private var positionHandle = -1
    private var textureHandle = -1
    private var textureMatrixHandle = -1
    private var rotateHandle = -1
    private var cropHandle = -1
    private var cameraSamplerHandle = -1
    private var snapshotSamplerHandle = -1
    private var transitionHandle = -1
    private var snapshotEnabledHandle = -1

    private var frameAvailable = false
    private var recording = false
    private var snapshotValid = false
    private var waitingForFirstNewFrame = false
    private var transitionStartNs = 0L
    private var frameIndex = 0L
    private var sensorBufferWidth = outputWidth
    private var sensorBufferHeight = outputHeight
    private var previewRotation = 90
    private val textureMatrix = FloatArray(16)
    private var frameLoopPosted = false

    private val frameLoop = object : Runnable {
        override fun run() {
            frameLoopPosted = false
            if (closed || !initialized) return
            renderFrame()
            if (recording) scheduleFrameLoop()
        }
    }

    /**
     * Starts EGL and creates the camera input Surface. Waits for setup to complete,
     * but performs all graphics calls on the GL thread.
     */
    fun start(
        previewSurface: Surface?,
        previewWidth: Int,
        previewHeight: Int,
        initialPreviewRotation: Int = 90
    ): Surface {
        glHandler.post {
            try {
                this.previewWidth = previewWidth
                this.previewHeight = previewHeight
                previewRotation = if (initialPreviewRotation % 180 == 0) 0 else 90
                initializeEgl()
                if (previewSurface != null && previewSurface.isValid) {
                    createPreviewWindow(previewSurface, previewWidth, previewHeight)
                }
                createCameraInput()
                initialized = true
                readyLatch.countDown()
                scheduleFrameLoop()
            } catch (error: Throwable) {
                failure = error
                readyLatch.countDown()
                onError(error)
            }
        }

        check(readyLatch.await(5, TimeUnit.SECONDS)) {
            "OpenGL renderer initialization timed out."
        }
        failure?.let { throw IllegalStateException("OpenGL renderer initialization failed.", it) }
        return requireNotNull(sourceSurface)
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        glHandler.post {
            if (!initialized || closed) return@post
            destroyEglSurface(previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
            if (surface != null && surface.isValid && width > 0 && height > 0) {
                previewWidth = width
                previewHeight = height
                createPreviewWindow(surface, width, height)
            }
            renderFrame()
        }
    }

    fun setCameraBufferSize(width: Int, height: Int) {
        glHandler.post {
            if (width <= 0 || height <= 0) return@post
            sensorBufferWidth = width
            sensorBufferHeight = height
            surfaceTexture?.setDefaultBufferSize(width, height)
        }
    }

    fun setPreviewRotation(degrees: Int) {
        glHandler.post {
            previewRotation = if (degrees % 180 == 0) 0 else 90
        }
    }

    /** Attach/detach the persistent encoder output without touching camera input. */
    fun setEncoderSurface(surface: Surface?, onComplete: (() -> Unit)? = null) {
        glHandler.post {
            if (!initialized || closed) {
                onComplete?.invoke()
                return@post
            }
            destroyEglSurface(encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
            encoderInputSurface = surface
            if (surface != null && surface.isValid) {
                encoderEglSurface = EGL14.eglCreateWindowSurface(
                    display,
                    requireNotNull(config),
                    surface,
                    intArrayOf(EGL14.EGL_NONE),
                    0
                )
                check(encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    "Could not create the encoder EGL surface."
                }
                frameIndex = 0L
                recording = true
                scheduleFrameLoop()
            } else {
                recording = false
                frameLoopPosted = false
                glHandler.removeCallbacks(frameLoop)
            }
            onComplete?.invoke()
        }
    }

    /**
     * Save the current GL image before a sequential Camera2 lens handoff.
     * The snapshot remains visible until the next camera supplies its first frame.
     */
    fun beginLensTransition(onComplete: (() -> Unit)? = null) {
        glHandler.post {
            if (!initialized || closed) {
                onComplete?.invoke()
                return@post
            }
            try {
                if (frameAvailable) latchCameraFrame()
                captureSnapshot()
                snapshotValid = true
                waitingForFirstNewFrame = true
                transitionStartNs = 0L
            } catch (error: Throwable) {
                onError(error)
            } finally {
                onComplete?.invoke()
            }
        }
    }

    fun awaitReady(timeoutMs: Long = 5_000): Boolean =
        readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && failure == null

    private fun initializeEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "Could not obtain the EGL display." }

        val versions = IntArray(2)
        check(EGL14.eglInitialize(display, versions, 0, versions, 1)) {
            "Could not initialize EGL."
        }

        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(
            EGL14.eglChooseConfig(
                display,
                attributes,
                0,
                configs,
                0,
                configs.size,
                count,
                0
            ) && count[0] > 0
        ) { "No EGL configuration supports recordable OpenGL ES 2.0." }
        config = configs[0]

        context = EGL14.eglCreateContext(
            display,
            requireNotNull(config),
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "Could not create the EGL context." }

        createProgram()
        createTextures()
    }

    private fun createCameraInput() {
        val texture = IntArray(1)
        GLES20.glGenTextures(1, texture, 0)
        cameraTextureId = texture[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )

        surfaceTexture = SurfaceTexture(cameraTextureId).apply {
            setDefaultBufferSize(sensorBufferWidth, sensorBufferHeight)
            setOnFrameAvailableListener({
                frameAvailable = true
                if (!recording) scheduleFrameLoop()
            }, glHandler)
        }
        cameraInputSurface = Surface(requireNotNull(surfaceTexture))
        sourceSurface = cameraInputSurface
        check(GLES20.glGetError() == GLES20.GL_NO_ERROR) {
            "Could not initialize the camera input texture."
        }
    }

    private fun createTextures() {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        snapshotTextureId = textures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, snapshotTextureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            outputWidth,
            outputHeight,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null
        )

        val framebuffers = IntArray(1)
        GLES20.glGenFramebuffers(1, framebuffers, 0)
        snapshotFramebufferId = framebuffers[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapshotFramebufferId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            snapshotTextureId,
            0
        )
        check(
            GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) ==
                GLES20.GL_FRAMEBUFFER_COMPLETE
        ) { "Could not create the lens-transition snapshot buffer." }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun createProgram() {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        shaderProgram = GLES20.glCreateProgram()
        GLES20.glAttachShader(shaderProgram, vertex)
        GLES20.glAttachShader(shaderProgram, fragment)
        GLES20.glLinkProgram(shaderProgram)
        val status = IntArray(1)
        GLES20.glGetProgramiv(shaderProgram, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Could not link the OpenGL compositor: " +
                GLES20.glGetProgramInfoLog(shaderProgram)
        }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)

        positionHandle = GLES20.glGetAttribLocation(shaderProgram, "aPosition")
        textureHandle = GLES20.glGetAttribLocation(shaderProgram, "aTexCoord")
        textureMatrixHandle = GLES20.glGetUniformLocation(shaderProgram, "uTextureMatrix")
        rotateHandle = GLES20.glGetUniformLocation(shaderProgram, "uRotatePreview")
        cropHandle = GLES20.glGetUniformLocation(shaderProgram, "uCropScale")
        cameraSamplerHandle = GLES20.glGetUniformLocation(shaderProgram, "uCameraTexture")
        snapshotSamplerHandle = GLES20.glGetUniformLocation(shaderProgram, "uSnapshotTexture")
        transitionHandle = GLES20.glGetUniformLocation(shaderProgram, "uTransition")
        snapshotEnabledHandle = GLES20.glGetUniformLocation(shaderProgram, "uHasSnapshot")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Could not compile the OpenGL shader: " + GLES20.glGetShaderInfoLog(shader)
        }
        return shader
    }

    private fun createPreviewWindow(surface: Surface, width: Int, height: Int) {
        previewEglSurface = EGL14.eglCreateWindowSurface(
            display,
            requireNotNull(config),
            surface,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        check(previewEglSurface != EGL14.EGL_NO_SURFACE) {
            "Could not create the preview EGL surface."
        }
        previewWidth = width
        previewHeight = height
    }

    private fun captureSnapshot() {
        if (cameraTextureId == 0) return
        makeCurrent(encoderEglSurface.takeIf { it != EGL14.EGL_NO_SURFACE }
            ?: previewEglSurface)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapshotFramebufferId)
        GLES20.glViewport(0, 0, outputWidth, outputHeight)
        drawTexture(
            targetWidth = outputWidth,
            targetHeight = outputHeight,
            rotation = 0,
            currentTexture = cameraTextureId,
            isExternal = true,
            transition = 1f,
            hasSnapshot = false
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun renderFrame() {
        if (!initialized || closed) return
        try {
            if (frameAvailable) latchCameraFrame()

            val now = System.nanoTime()
            val mix = when {
                !snapshotValid -> 1f
                waitingForFirstNewFrame -> 0f
                transitionStartNs == 0L -> 1f
                else -> ((now - transitionStartNs).toFloat() /
                    TRANSITION_DURATION_NS.toFloat()).coerceIn(0f, 1f)
            }
            if (mix >= 1f && transitionStartNs != 0L) {
                snapshotValid = false
                waitingForFirstNewFrame = false
                transitionStartNs = 0L
            }

            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                drawToSurface(
                    previewEglSurface,
                    previewWidth,
                    previewHeight,
                    previewRotation,
                    mix,
                    if (snapshotValid) 1f else 0f,
                    null
                )
            }

            if (recording && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                val ptsNs = frameIndex * 1_000_000_000L / frameRate
                drawToSurface(
                    encoderEglSurface,
                    outputWidth,
                    outputHeight,
                    0,
                    mix,
                    if (snapshotValid) 1f else 0f,
                    ptsNs
                )
                frameIndex++
            }
        } catch (error: Throwable) {
            failure = error
            onError(error)
            recording = false
        }
    }

    private fun latchCameraFrame() {
        val current = surfaceTexture ?: return
        current.updateTexImage()
        current.getTransformMatrix(textureMatrix)
        frameAvailable = false
        if (waitingForFirstNewFrame) {
            waitingForFirstNewFrame = false
            transitionStartNs = System.nanoTime()
        }
    }

    private fun drawToSurface(
        eglSurface: EGLSurface,
        width: Int,
        height: Int,
        rotation: Int,
        transition: Float,
        hasSnapshot: Float,
        presentationTimeNs: Long?
    ) {
        if (width <= 0 || height <= 0) return
        makeCurrent(eglSurface)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val sourceAspect = if (rotation == 0) {
            sensorBufferWidth.toFloat() / max(1, sensorBufferHeight)
        } else {
            sensorBufferHeight.toFloat() / max(1, sensorBufferWidth)
        }
        val targetAspect = width.toFloat() / height
        val cropX = if (sourceAspect > targetAspect) targetAspect / sourceAspect else 1f
        val cropY = if (sourceAspect < targetAspect) sourceAspect / targetAspect else 1f
        drawTexture(
            targetWidth = width,
            targetHeight = height,
            rotation = rotation,
            currentTexture = cameraTextureId,
            isExternal = true,
            transition = transition,
            hasSnapshot = hasSnapshot,
            cropX = cropX,
            cropY = cropY
        )
        if (presentationTimeNs != null) {
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, presentationTimeNs)
        }
        check(EGL14.eglSwapBuffers(display, eglSurface)) {
            "Could not submit a frame to an EGL output surface."
        }
    }

    private fun drawTexture(
        targetWidth: Int,
        targetHeight: Int,
        rotation: Int,
        currentTexture: Int,
        isExternal: Boolean,
        transition: Float,
        hasSnapshot: Boolean,
        cropX: Float = 1f,
        cropY: Float = 1f
    ) {
        val vertices = java.nio.ByteBuffer.allocateDirect(FULLSCREEN_VERTICES.size * 4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(FULLSCREEN_VERTICES)
                position(0)
            }
        GLES20.glUseProgram(shaderProgram)
        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 16, vertices)
        vertices.position(2)
        GLES20.glEnableVertexAttribArray(textureHandle)
        GLES20.glVertexAttribPointer(textureHandle, 2, GLES20.GL_FLOAT, false, 16, vertices)

        GLES20.glUniformMatrix4fv(textureMatrixHandle, 1, false, textureMatrix, 0)
        GLES20.glUniform1f(rotateHandle, if (rotation == 0) 0f else 1f)
        GLES20.glUniform2f(cropHandle, cropX, cropY)
        GLES20.glUniform1f(transitionHandle, transition)
        GLES20.glUniform1f(snapshotEnabledHandle, if (hasSnapshot) 1f else 0f)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, currentTexture)
        GLES20.glUniform1i(cameraSamplerHandle, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, snapshotTextureId)
        GLES20.glUniform1i(snapshotSamplerHandle, 1)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(positionHandle)
        GLES20.glDisableVertexAttribArray(textureHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun makeCurrent(surface: EGLSurface) {
        check(surface != EGL14.EGL_NO_SURFACE) { "No EGL target surface is available." }
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) {
            "Could not make the EGL context current."
        }
    }

    private fun scheduleFrameLoop() {
        if (closed || frameLoopPosted) return
        frameLoopPosted = true
        glHandler.postDelayed(frameLoop, if (recording) FRAME_INTERVAL_MS else 0L)
    }

    private fun destroyEglSurface(surface: EGLSurface) {
        if (surface != EGL14.EGL_NO_SURFACE && display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(display, surface)
        }
    }

    override fun close() {
        val latch = CountDownLatch(1)
        glHandler.post {
            if (!closed) {
                closed = true
                glHandler.removeCallbacksAndMessages(null)
                destroyEglSurface(previewEglSurface)
                destroyEglSurface(encoderEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
                encoderEglSurface = EGL14.EGL_NO_SURFACE
                runCatching { cameraInputSurface?.release() }
                runCatching { surfaceTexture?.release() }
                if (display != EGL14.EGL_NO_DISPLAY) {
                    runCatching {
                        EGL14.eglMakeCurrent(
                            display,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT
                        )
                        EGL14.eglDestroyContext(display, context)
                        EGL14.eglTerminate(display)
                    }
                }
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        glThread.quitSafely()
    }
}
