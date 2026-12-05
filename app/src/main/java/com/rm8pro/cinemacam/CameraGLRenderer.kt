package com.rm8pro.cinemacam

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch

class CameraGLRenderer(private val gyroEngine: GyroStabilizerEngine) {

    private val glThread = HandlerThread("CameraGLThread").apply { start() }
    private val glHandler = Handler(glThread.looper)

    @Volatile
    private var isReleased = false

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null

    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recordEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var cameraTextureId: Int = 0
    var cameraSurfaceTexture: SurfaceTexture? = null
        private set

    private var programId: Int = 0
    private var uStMatrixLoc: Int = 0
    private var uShiftLoc: Int = 0
    private var uRollScaleLoc: Int = 0
    private var aPosLoc: Int = 0
    private var aTexLoc: Int = 0

    private val stMatrix = FloatArray(16)

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
                )
            )
            position(0)
        }

    private val vertexShaderCode = """
        attribute vec4 aPosition;
        attribute vec2 aTexCoord;
        uniform mat4 uSTMatrix;
        uniform vec2 uShift;
        uniform vec2 uRollScale;
        varying vec2 vTexCoord;

        void main() {
            gl_Position = aPosition;
            vec2 centered = aTexCoord - vec2(0.5, 0.5);
            centered /= uRollScale.y;
            float c = cos(uRollScale.x);
            float s = sin(uRollScale.x);
            vec2 rotated = vec2(
                centered.x * c - centered.y * s,
                centered.x * s + centered.y * c
            );
            vec2 stabilized = rotated + vec2(0.5, 0.5) - uShift;
            vTexCoord = (uSTMatrix * vec4(stabilized, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val fragmentShaderCode = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES sTexture;

        void main() {
            gl_FragColor = texture2D(sTexture, vTexCoord);
        }
    """.trimIndent()

    fun initPreview(
        previewSurface: Surface,
        bufferWidth: Int,
        bufferHeight: Int,
        onError: (String) -> Unit,
        onReady: (SurfaceTexture) -> Unit
    ) {
        if (isReleased) return
        glHandler.post {
            try {
                if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                    initEGL()
                }
                if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                    previewEglSurface = EGL14.EGL_NO_SURFACE
                }

                val attribList = intArrayOf(EGL14.EGL_NONE)
                previewEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, previewSurface, attribList, 0
                )
                if (previewEglSurface == EGL14.EGL_NO_SURFACE) {
                    throw RuntimeException("eglCreateWindowSurface gagal: 0x${Integer.toHexString(EGL14.eglGetError())}")
                }
                EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)

                if (programId == 0) {
                    setupGLObjects()
                }

                cameraSurfaceTexture?.release()
                cameraSurfaceTexture = SurfaceTexture(cameraTextureId).apply {
                    setDefaultBufferSize(bufferWidth, bufferHeight)
                    setOnFrameAvailableListener({ renderFrame() }, glHandler)
                }
                onReady(cameraSurfaceTexture!!)
            } catch (t: Throwable) {
                onError("OpenGL Error: ${t.message}")
            }
        }
    }

    fun attachRecordingSurface(recordSurface: Surface) {
        if (isReleased) return
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                val attribList = intArrayOf(EGL14.EGL_NONE)
                recordEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, recordSurface, attribList, 0
                )
            } catch (_: Throwable) {
                recordEglSurface = EGL14.EGL_NO_SURFACE
            } finally {
                latch.countDown()
            }
        }
        latch.await()
    }

    fun detachRecordingSurface() {
        if (isReleased) return
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                if (recordEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
                    EGL14.eglDestroySurface(eglDisplay, recordEglSurface)
                    recordEglSurface = EGL14.EGL_NO_SURFACE
                }
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        latch.await()
    }

    private fun renderFrame() {
        if (isReleased) return
        try {
            val st = cameraSurfaceTexture ?: return
            if (previewEglSurface == EGL14.EGL_NO_SURFACE || eglDisplay == EGL14.EGL_NO_DISPLAY) return

            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            val transform = gyroEngine.getTransformParams()

            drawQuad(previewEglSurface, transform)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)

            if (recordEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, recordEglSurface, recordEglSurface, eglContext)
                drawQuad(recordEglSurface, transform)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, recordEglSurface, st.timestamp)
                EGL14.eglSwapBuffers(eglDisplay, recordEglSurface)
            }
        } catch (_: Throwable) {
        }
    }

    private fun drawQuad(surface: EGLSurface, transform: FloatArray) {
        val width = IntArray(1)
        val height = IntArray(1)
        EGL14.eglQuerySurface(eglDisplay, surface, EGL14.EGL_WIDTH, width, 0)
        EGL14.eglQuerySurface(eglDisplay, surface, EGL14.EGL_HEIGHT, height, 0)
        if (width[0] <= 0 || height[0] <= 0) return

        GLES20.glViewport(0, 0, width[0], height[0])
        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)

        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform2f(uShiftLoc, transform[0], transform[1])
        GLES20.glUniform2f(uRollScaleLoc, transform[2], transform[3])

        quadVertices.position(0)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
        GLES20.glEnableVertexAttribArray(aPosLoc)

        quadVertices.position(2)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
        GLES20.glEnableVertexAttribArray(aTexLoc)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun initEGL() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw RuntimeException("EGL_NO_DISPLAY")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("eglInitialize gagal")
        }

        val primaryAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val fallbackAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)

        EGL14.eglChooseConfig(eglDisplay, primaryAttribs, 0, configs, 0, 1, numConfigs, 0)
        if (numConfigs[0] <= 0 || configs[0] == null) {
            EGL14.eglChooseConfig(eglDisplay, fallbackAttribs, 0, configs, 0, 1, numConfigs, 0)
        }
        eglConfig = configs[0] ?: throw RuntimeException("EGLConfig tidak ditemukan di GPU")

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw RuntimeException("eglCreateContext gagal: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    private fun setupGLObjects() {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)
        programId = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vShader)
            GLES20.glAttachShader(it, fShader)
            GLES20.glLinkProgram(it)
        }

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(programId, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(programId)
            throw RuntimeException("GL Program link gagal: $log")
        }

        aPosLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uStMatrixLoc = GLES20.glGetUniformLocation(programId, "uSTMatrix")
        uShiftLoc = GLES20.glGetUniformLocation(programId, "uShift")
        uRollScaleLoc = GLES20.glGetUniformLocation(programId, "uRollScale")
    }

    private fun compileShader(type: Int, code: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, code)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Shader compile gagal: $log")
        }
        return shader
    }

    fun release() {
        isReleased = true
        glHandler.post {
            try {
                cameraSurfaceTexture?.release()
                if (previewEglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                if (recordEglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, recordEglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(eglDisplay)
            } catch (_: Throwable) {
            } finally {
                glThread.quitSafely()
            }
        }
    }
}
