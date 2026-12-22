package com.sangege.moqpublisher

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One persistent camera input, independent preview and codec outputs, no CPU pixel readback. */
internal class CameraSurfaceRenderer(
    private val encoderSurface: (Int, Int, Int, LiveVideoModeChange?, Boolean) -> Surface?,
    private val frameTimestamp: (Long) -> Long?,
    private val onFailure: (Throwable) -> Unit,
    private val onSubmitted: (Long) -> Unit = {},
    private val onTransform: (Map<String, Any?>) -> Unit = {},
    private val onOverlayError: (Throwable) -> Unit
) {
    private val thread = HandlerThread("MoqCameraGpu", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentSurface: EGLSurface? = null
    private var program = 0
    private var imageUniform = 0
    private var transformUniform = 0
    private var positionAttribute = 0
    private var coordinateAttribute = 0
    private var input: Input? = null
    private var screenInput: Input? = null
    private var preview: Output? = null
    private var previewTexture: SurfaceTexture? = null
    private var codec: Output? = null
    private val overlay = OverlayTexture()
    private val pendingOverlay = AtomicReference<OverlayFrame?>()
    @Volatile private var previewMapping: PreviewMapping? = null
    private var encoding = false
    private var previewVisible = false
    private var previewRotation = 0
    private var encodeRotation = 0
    private var mirrorPreview = false
    private var lastPreviewNs = 0L
    private val textureMatrix = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private val coordinates = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0) }
    private data class Input(
        val texture: SurfaceTexture, val surface: Surface, val id: Int, var width: Int, var height: Int,
        var fps: Int, val modeChange: LiveVideoModeChange?,
        val direction: VideoDirection, val mirrored: Boolean,
        var lastTimestamp: Long = -1, var transformReported: Boolean = false,
        val screenToken: Any? = null,
        var frameAvailable: Boolean = false,
        var hasFrame: Boolean = false
    )
    private data class Output(val surface: Surface, val egl: EGLSurface, var width: Int, var height: Int, val ownsSurface: Boolean) {
        var mapping: FloatArray? = null
        var mappedWidth = 0; var mappedHeight = 0; var sourceWidth = 0; var sourceHeight = 0
        var rotation = -1; var mirror = false
        private var viewport = FrameViewport(0, 0, width, height)
        private var fitWidth = 0
        private var fitHeight = 0
        private var fullWidth = width
        private var fullHeight = height

        fun viewport(compositionWidth: Int, compositionHeight: Int): FrameViewport {
            if (width != fullWidth || height != fullHeight || compositionWidth != fitWidth || compositionHeight != fitHeight) {
                fullWidth = width
                fullHeight = height
                fitWidth = compositionWidth
                fitHeight = compositionHeight
                viewport = if (compositionWidth > 0) FrameViewport.fit(width, height, compositionWidth, compositionHeight)
                    else FrameViewport(0, 0, width, height)
            }
            return viewport
        }
    }

    private data class PreviewMapping(
        val viewport: FrameViewport, val surfaceHeight: Int, val sourceWidth: Int, val sourceHeight: Int,
        val rotation: Int, val mirror: Boolean
    ) {
        fun point(x: Float, y: Float): CameraGeometry.Point {
            val fromTop = surfaceHeight - viewport.y - viewport.height
            return CameraGeometry.meteringPoint(x - viewport.x, y - fromTop, viewport.width, viewport.height,
                sourceWidth, sourceHeight, rotation, mirror)
        }
    }

    fun updateOverlay(frame: OverlayFrame) {
        pendingOverlay.getAndSet(frame)?.bitmap?.recycle()
    }

    fun previewPoint(x: Float, y: Float): CameraGeometry.Point? = previewMapping?.point(x, y)

    private fun refreshOverlay() {
        val frame = pendingOverlay.getAndSet(null) ?: return
        try {
            ensureContext()
            overlay.upload(frame)
        } catch (error: Exception) {
            overlay.clear()
            onOverlayError(error)
        } finally {
            frame.bitmap?.recycle()
        }
    }

    fun provide(
        request: SurfaceRequest, fps: Int, modeChange: LiveVideoModeChange?, direction: VideoDirection, mirrored: Boolean
    ) { handler.post {
        try {
            if (screenInput == null) releaseCodec()
            val size = request.resolution
            val next = createInput(size.width, size.height, fps, modeChange, direction, mirrored)
            input = next
            lastPreviewNs = 0L
            next.texture.setOnFrameAvailableListener({ render(next) }, handler)
            request.provideSurface(next.surface, executor) {
                if (input === next) {
                    input = null
                    if (screenInput == null) releaseCodec()
                }
                releaseInput(next)
            }
        } catch (error: Throwable) {
            request.willNotProvideSurface()
            if (modeChange?.result?.value == LiveVideoModeChange.Result.PENDING) modeChange.finish(false)
            else onFailure(error)
        }
    } }

    fun provideScreen(
        token: Any, width: Int, height: Int, fps: Int,
        isValid: () -> Boolean, onSurface: (Surface) -> Unit, onError: (Throwable) -> Unit
    ) {
        handler.post {
            if (!isValid()) return@post
            try {
                check(screenInput == null)
                releaseCodec()
                val next = createInput(width, height, fps, screenToken = token)
                screenInput = next
                next.texture.setOnFrameAvailableListener({ next.frameAvailable = true }, handler)
                onSurface(next.surface)
                val intervalMs = 1_000.0 / fps
                var frameDeadline = SystemClock.uptimeMillis().toDouble()
                val renderFrame = object : Runnable {
                    override fun run() {
                        if (screenInput !== next || !isValid()) return
                        try {
                            if (next.frameAvailable) {
                                next.frameAvailable = false
                                ensureContext()
                                next.texture.updateTexImage()
                                next.hasFrame = true
                            }
                            if (next.hasFrame) {
                                next.texture.getTransformMatrix(textureMatrix)
                                val timestamp = System.nanoTime()
                                refreshOverlay()
                                renderEncoded(next, timestamp, rotation = 0)
                                renderPreview(next, timestamp, rotation = 0, mirror = false, encodedRotation = 0)
                            }
                            val now = SystemClock.uptimeMillis()
                            frameDeadline += intervalMs
                            if (frameDeadline < now) frameDeadline = now + intervalMs
                            handler.postAtTime(this, token, frameDeadline.toLong())
                        } catch (error: Exception) {
                            onError(error)
                        }
                    }
                }
                handler.postAtTime(renderFrame, token, frameDeadline.toLong())
            } catch (error: Exception) {
                onError(error)
            }
        }
    }

    fun resizeScreen(token: Any, width: Int, height: Int, onResized: () -> Unit, onError: (Throwable) -> Unit) {
        handler.post {
            val current = screenInput ?: return@post
            if (current.screenToken !== token) return@post
            try {
                if (current.width != width || current.height != height) {
                    current.texture.setDefaultBufferSize(width, height)
                    current.width = width
                    current.height = height
                    current.hasFrame = false
                    current.frameAvailable = false
                }
                onResized()
            } catch (error: Exception) { onError(error) }
        }
    }

    fun releaseScreen(token: Any) {
        handler.post {
            val current = screenInput ?: return@post
            if (current.screenToken !== token) return@post
            handler.removeCallbacksAndMessages(token)
            screenInput = null
            try { releaseCodec() } finally { releaseInput(current) }
        }
    }

    private fun createInput(
        width: Int, height: Int, fps: Int, modeChange: LiveVideoModeChange? = null,
        direction: VideoDirection = VideoDirection.FIXED_AT_START, mirrored: Boolean = false,
        screenToken: Any? = null
    ): Input {
        initialize()
        makeCurrent(pbuffer)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(target, ids[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val texture = SurfaceTexture(ids[0])
        return try {
            texture.setDefaultBufferSize(width, height)
            Input(texture, Surface(texture), ids[0], width, height, fps, modeChange, direction, mirrored, screenToken = screenToken)
        } catch (error: Exception) {
            texture.release()
            GLES20.glDeleteTextures(1, ids, 0)
            throw error
        }
    }

    private fun releaseInput(source: Input) {
        source.texture.setOnFrameAvailableListener(null)
        source.surface.release()
        source.texture.release()
        makeCurrent(pbuffer)
        GLES20.glDeleteTextures(1, intArrayOf(source.id), 0)
    }

    fun attachPreview(texture: SurfaceTexture, width: Int, height: Int) { handler.post {
        try {
            initialize()
            if (previewTexture !== texture) {
                releaseOutput(preview)
                previewTexture = texture
                preview = output(Surface(texture), width, height, ownsSurface = true)
            } else preview?.let { it.width = width; it.height = height }
        } catch (error: Throwable) { android.util.Log.w("MoqCameraGpu", "Display surface unavailable", error) }
    } }

    fun detachPreview(texture: SurfaceTexture) { handler.post {
        if (previewTexture === texture) {
            releaseOutput(preview); preview = null; previewTexture = null
            previewMapping = null
        }
        texture.release()
    } }

    fun setPresentation(rotation: Int, mirror: Boolean, visible: Boolean) { handler.post {
        previewRotation = rotation; mirrorPreview = mirror; previewVisible = visible
    } }

    fun setEncoding(enabled: Boolean, rotation: Int) { handler.post {
        if (screenInput == null && (encoding != enabled || encodeRotation != rotation)) releaseCodec()
        encoding = enabled; encodeRotation = rotation
    } }

    fun detachEncoder() {
        if (android.os.Looper.myLooper() === thread.looper) { releaseCodec(); return }
        val finished = CountDownLatch(1)
        if (handler.post { try { runCatching { releaseCodec() } } finally { finished.countDown() } }) finished.await(2, TimeUnit.SECONDS)
    }

    private fun render(source: Input) {
        if (input !== source || screenInput != null) return
        try {
            ensureContext()
            source.texture.updateTexImage()
            val timestamp = source.texture.timestamp
            if (timestamp == source.lastTimestamp) return
            source.lastTimestamp = timestamp
            source.texture.getTransformMatrix(textureMatrix)
            val normalized = CameraGeometry.normalizeTextureTransform(textureMatrix)
            if (!source.transformReported) {
                source.transformReported = true
                onTransform(mapOf("input" to "${source.width}x${source.height}", "hal_texture" to textureMatrix.toList(),
                    "normalized_texture" to normalized.toList()))
            }
            normalized.copyInto(textureMatrix)
            refreshOverlay()
            var encodedRotation: Int? = null
            if (encoding) {
                val rotation = CameraCapturePolicy.outputRotation(source.width, source.height, encodeRotation, source.direction)
                if (overlay.visible) encodedRotation = rotation
                renderEncoded(source, timestamp, rotation)
            }
            renderPreview(source, timestamp, previewRotation, mirrorPreview, encodedRotation)
        } catch (error: Throwable) {
            when (source.modeChange?.result?.value) {
                LiveVideoModeChange.Result.PENDING -> source.modeChange.finish(false)
                LiveVideoModeChange.Result.FAILED -> Unit
                else -> onFailure(error)
            }
        }
    }

    private fun renderPreview(source: Input, timestamp: Long, rotation: Int, mirror: Boolean, encodedRotation: Int?) {
        val target = preview ?: return
        if (!previewVisible || timestamp >= lastPreviewNs && timestamp - lastPreviewNs < 30_000_000L) return
        if (runCatching {
                val rotated = encodedRotation != null && encodedRotation % 180 != 0
                val viewport = if (encodedRotation == null) target.viewport(0, 0) else target.viewport(
                    if (rotated) source.height else source.width, if (rotated) source.width else source.height
                )
                val frameRotation = encodedRotation ?: rotation
                val frameMirror = if (encodedRotation == null) mirror else source.mirrored
                draw(source, target, frameRotation, frameMirror, viewport)
                previewMapping = if (source.screenToken == null) PreviewMapping(
                    viewport, target.height, source.width, source.height, frameRotation, frameMirror
                ) else null
                EGL14.eglSwapBuffers(display, target.egl)
            }.getOrDefault(false)) {
            lastPreviewNs = timestamp
        } else {
            runCatching { releaseOutput(target) }
            preview = null
            previewTexture = null
            previewMapping = null
        }
    }

    private fun renderEncoded(source: Input, timestamp: Long, rotation: Int) {
        val rotated = rotation % 180 != 0
        val width = if (rotated) source.height else source.width
        val height = if (rotated) source.width else source.height
        val surface = encoderSurface(width, height, source.fps, source.modeChange, source.screenToken != null)
        if (codec?.surface !== surface) {
            releaseCodec()
            surface?.let { codec = output(it, width, height, ownsSurface = false) }
        }
        val target = codec ?: return
        val pts = frameTimestamp(timestamp) ?: return
        val submittedAt = System.nanoTime()
        draw(source, target, rotation, source.mirrored, target.viewport(0, 0))
        check(EGLExt.eglPresentationTimeANDROID(display, target.egl, pts))
        check(EGL14.eglSwapBuffers(display, target.egl)) { "Encoder surface swap failed" }
        onSubmitted(System.nanoTime() - submittedAt)
    }

    private fun draw(source: Input, target: Output, rotation: Int, mirror: Boolean, viewport: FrameViewport) {
        makeCurrent(target.egl)
        if (viewport.width != target.width || viewport.height != target.height) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }
        GLES20.glViewport(viewport.x, viewport.y, viewport.width, viewport.height)
        // Rotate/crop UVs in image coordinates, never the already transformed GL quad.
        // Using one mapping for display, encoding and metering keeps aspect and direction aligned.
        if (target.mapping == null || target.mappedWidth != viewport.width || target.mappedHeight != viewport.height ||
            target.sourceWidth != source.width || target.sourceHeight != source.height || target.rotation != rotation || target.mirror != mirror) {
            target.mapping = CameraGeometry.textureCoordinates(source.width, source.height, viewport.width, viewport.height, rotation, mirror)
            target.mappedWidth = viewport.width; target.mappedHeight = viewport.height
            target.sourceWidth = source.width; target.sourceHeight = source.height
            target.rotation = rotation; target.mirror = mirror
            onTransform(mapOf("output" to if (target.ownsSurface) "preview" else "encoder",
                "source" to "${source.width}x${source.height}", "target" to "${target.width}x${target.height}",
                "rotation" to rotation, "mirror" to mirror, "uv" to target.mapping?.toList()))
        }
        coordinates.position(0)
        coordinates.put(checkNotNull(target.mapping)).position(0)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, source.id)
        GLES20.glUniform1i(imageUniform, 0)
        GLES20.glUniformMatrix4fv(transformUniform, 1, false, textureMatrix, 0)
        GLES20.glEnableVertexAttribArray(positionAttribute); GLES20.glEnableVertexAttribArray(coordinateAttribute)
        GLES20.glVertexAttribPointer(positionAttribute, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glVertexAttribPointer(coordinateAttribute, 2, GLES20.GL_FLOAT, false, 0, coordinates)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        overlay.draw(vertices, viewport)
    }

    private fun initialize() {
        if (display != EGL14.EGL_NO_DISPLAY) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
        val choices = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142, 1, EGL14.EGL_NONE
        ), 0, choices, 0, 1, count, 0) && count[0] > 0)
        config = choices[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT)
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        makeCurrent(pbuffer)
        program = linkRenderProgram(
            "attribute vec4 position; attribute vec4 coordinate; uniform mat4 transform; varying vec2 uv; void main(){gl_Position=position; uv=(transform*coordinate).xy;}",
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES image; varying vec2 uv; void main(){gl_FragColor=texture2D(image,uv);}"
        )
        // Location lookups are driver calls. Resolve them once per program, not for every frame.
        imageUniform = GLES20.glGetUniformLocation(program, "image")
        transformUniform = GLES20.glGetUniformLocation(program, "transform")
        positionAttribute = GLES20.glGetAttribLocation(program, "position")
        coordinateAttribute = GLES20.glGetAttribLocation(program, "coordinate")
    }

    private fun output(surface: Surface, width: Int, height: Int, ownsSurface: Boolean): Output {
        val egl = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(egl != EGL14.EGL_NO_SURFACE) { "Cannot create EGL output" }
        makeCurrent(egl); EGL14.eglSwapInterval(display, 0)
        return Output(surface, egl, width.coerceAtLeast(1), height.coerceAtLeast(1), ownsSurface)
    }

    private fun makeCurrent(surface: EGLSurface) {
        if (currentSurface === surface) return
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "Cannot activate camera EGL context" }
        currentSurface = surface
    }

    /** Texture updates work with any current surface; avoid an extra flush-inducing switch per frame. */
    private fun ensureContext() {
        if (currentSurface == null) makeCurrent(pbuffer)
    }

    private fun releaseOutput(output: Output?) {
        if (output == null) return
        makeCurrent(pbuffer)
        EGL14.eglDestroySurface(display, output.egl)
        if (output.ownsSurface) output.surface.release()
    }
    private fun releaseCodec() { releaseOutput(codec); codec = null }
}
