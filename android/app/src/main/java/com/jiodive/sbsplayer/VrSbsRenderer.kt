package com.jiodive.sbsplayer

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class VrSbsRenderer(
    private val onSurfaceReady: (Surface) -> Unit,
    private val requestRender: () -> Unit
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    @Volatile var screenScale: Float = 0.65f
    @Volatile var inwardShiftNorm: Float = 95f / 1212f // +95px inward away from left rounded corner
    @Volatile var barrelStrength: Float = 0.12f
    @Volatile var offsetXNorm: Float = 0.0f
    @Volatile var offsetYNorm: Float = 0.0f
    @Volatile var cinemaZoom: Boolean = false
    @Volatile var videoAspect: Float = 16f / 9f
    private val renderedFrames = java.util.concurrent.atomic.AtomicInteger(0)

    fun consumeFps(): Int = renderedFrames.getAndSet(0)

    private var viewWidth: Int = 1
    private var viewHeight: Int = 1
    private var textureId: Int = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var frameAvailable = false
    private val frameLock = Object()

    private var programId: Int = 0
    private var uTexLoc: Int = 0
    private var uTransformLoc: Int = 0
    private var uScaleLoc: Int = 0
    private var uShiftLoc: Int = 0
    private var uOffXLoc: Int = 0
    private var uOffYLoc: Int = 0
    private var uBarrelLoc: Int = 0
    private var uVideoAspectLoc: Int = 0
    private var uEyeAspectLoc: Int = 0
    private var uCinemaZoomLoc: Int = 0

    private val stMatrix = FloatArray(16)
    private val quadCoords = floatArrayOf(
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f
    )
    private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(quadCoords); position(0) }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val vs = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
        """.trimIndent()

        val fs = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            in vec2 vUv;
            out vec4 fragColor;

            uniform samplerExternalOES uTex;
            uniform mat4 uTransform;
            uniform float uScale;
            uniform float uShift;
            uniform float uOffX;
            uniform float uOffY;
            uniform float uBarrel;
            uniform float uVideoAspect;
            uniform float uEyeAspect;
            uniform int uCinemaZoom;

            void main() {
                vec2 p = (vUv - vec2(0.5 + uShift + uOffX, 0.5 + uOffY)) * 2.0;

                if (uBarrel > 0.001) {
                    float r2 = dot(p, p);
                    float k1 = uBarrel;
                    float k2 = uBarrel * 0.25;
                    p *= (1.0 + k1 * r2 + k2 * r2 * r2);
                }

                vec2 q = p / max(0.35, uScale);

                float targetAspect = (uCinemaZoom == 1) ? min(uVideoAspect, 1.7777) : uVideoAspect;
                float ratio = targetAspect / max(0.2, uEyeAspect);
                if (ratio > 1.0) {
                    q.y *= ratio;
                } else {
                    q.x /= ratio;
                }

                if (uCinemaZoom == 1 && uVideoAspect > 1.7777) {
                    q.x *= (1.7777 / uVideoAspect);
                }

                vec2 uv = q * 0.5 + 0.5;
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }

                vec4 tUv = uTransform * vec4(uv.x, uv.y, 0.0, 1.0);
                fragColor = texture(uTex, tUv.xy);
            }
        """.trimIndent()

        programId = buildProgram(vs, fs)
        uTexLoc = GLES30.glGetUniformLocation(programId, "uTex")
        uTransformLoc = GLES30.glGetUniformLocation(programId, "uTransform")
        uScaleLoc = GLES30.glGetUniformLocation(programId, "uScale")
        uShiftLoc = GLES30.glGetUniformLocation(programId, "uShift")
        uOffXLoc = GLES30.glGetUniformLocation(programId, "uOffX")
        uOffYLoc = GLES30.glGetUniformLocation(programId, "uOffY")
        uBarrelLoc = GLES30.glGetUniformLocation(programId, "uBarrel")
        uVideoAspectLoc = GLES30.glGetUniformLocation(programId, "uVideoAspect")
        uEyeAspectLoc = GLES30.glGetUniformLocation(programId, "uEyeAspect")
        uCinemaZoomLoc = GLES30.glGetUniformLocation(programId, "uCinemaZoom")

        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        surfaceTexture = SurfaceTexture(textureId).apply {
            setOnFrameAvailableListener(this@VrSbsRenderer)
        }
        surface = Surface(surfaceTexture).also { onSurfaceReady(it) }
        android.opengl.Matrix.setIdentityM(stMatrix, 0)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(2)
        viewHeight = height.coerceAtLeast(2)
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        synchronized(frameLock) { frameAvailable = true }
        requestRender()
    }

    override fun onDrawFrame(gl: GL10?) {
        synchronized(frameLock) {
            if (frameAvailable) {
                surfaceTexture?.updateTexImage()
                surfaceTexture?.getTransformMatrix(stMatrix)
                frameAvailable = false
            }
        }

        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(programId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glUniform1i(uTexLoc, 0)
        GLES30.glUniformMatrix4fv(uTransformLoc, 1, false, stMatrix, 0)

        val halfW = viewWidth / 2
        val eyeAspect = halfW.toFloat() / viewHeight.toFloat()

        GLES30.glUniform1f(uScaleLoc, screenScale)
        GLES30.glUniform1f(uOffXLoc, offsetXNorm)
        GLES30.glUniform1f(uOffYLoc, offsetYNorm)
        GLES30.glUniform1f(uBarrelLoc, barrelStrength)
        GLES30.glUniform1f(uVideoAspectLoc, videoAspect)
        GLES30.glUniform1f(uEyeAspectLoc, eyeAspect)
        GLES30.glUniform1i(uCinemaZoomLoc, if (cinemaZoom) 1 else 0)

        vertexBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)
        vertexBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)

        // Left Eye
        GLES30.glViewport(0, 0, halfW, viewHeight)
        GLES30.glUniform1f(uShiftLoc, inwardShiftNorm)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // Right Eye
        GLES30.glViewport(halfW, 0, viewWidth - halfW, viewHeight)
        GLES30.glUniform1f(uShiftLoc, -inwardShiftNorm)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        renderedFrames.incrementAndGet()
    }

    fun release() {
        surface?.release()
        surfaceTexture?.release()
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        return shader
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }
}
