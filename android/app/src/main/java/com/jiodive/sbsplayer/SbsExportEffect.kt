package com.jiodive.sbsplayer

import android.content.Context
import android.opengl.GLES30
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

@UnstableApi
class SbsExportEffect(
    private val screenScale: Float,
    private val inwardShiftNorm: Float,
    private val barrelStrength: Float,
    private val cinemaZoom: Boolean,
    private val outWidth: Int = 2424,
    private val outHeight: Int = 1080
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return SbsExportShaderProgram(
            useHdr = useHdr,
            screenScale = screenScale,
            inwardShiftNorm = inwardShiftNorm,
            barrelStrength = barrelStrength,
            cinemaZoom = cinemaZoom,
            outWidth = outWidth,
            outHeight = outHeight
        )
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

@UnstableApi
private class SbsExportShaderProgram(
    useHdr: Boolean,
    private val screenScale: Float,
    private val inwardShiftNorm: Float,
    private val barrelStrength: Float,
    private val cinemaZoom: Boolean,
    private val outWidth: Int,
    private val outHeight: Int
) : BaseGlShaderProgram(useHdr, 1) {

    private var programId: Int = 0
    private var uTexLoc: Int = 0
    private var uScaleLoc: Int = 0
    private var uShiftLoc: Int = 0
    private var uBarrelLoc: Int = 0
    private var uVideoAspectLoc: Int = 0
    private var uEyeAspectLoc: Int = 0
    private var uCinemaZoomLoc: Int = 0
    private var videoAspect: Float = 16f / 9f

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

    init {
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
            precision highp float;
            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D uTex;
            uniform float uScale;
            uniform float uShift;
            uniform float uBarrel;
            uniform float uVideoAspect;
            uniform float uEyeAspect;
            uniform int uCinemaZoom;

            void main() {
                vec2 p = (vUv - vec2(0.5 + uShift, 0.5)) * 2.0;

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

                fragColor = texture(uTex, uv);
            }
        """.trimIndent()

        programId = buildProgram(vs, fs)
        uTexLoc = GLES30.glGetUniformLocation(programId, "uTex")
        uScaleLoc = GLES30.glGetUniformLocation(programId, "uScale")
        uShiftLoc = GLES30.glGetUniformLocation(programId, "uShift")
        uBarrelLoc = GLES30.glGetUniformLocation(programId, "uBarrel")
        uVideoAspectLoc = GLES30.glGetUniformLocation(programId, "uVideoAspect")
        uEyeAspectLoc = GLES30.glGetUniformLocation(programId, "uEyeAspect")
        uCinemaZoomLoc = GLES30.glGetUniformLocation(programId, "uCinemaZoom")
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        videoAspect = inputWidth.toFloat() / inputHeight.coerceAtLeast(1).toFloat()
        return Size(outWidth, outHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(programId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexId)
        GLES30.glUniform1i(uTexLoc, 0)

        val halfW = outWidth / 2
        val eyeAspect = halfW.toFloat() / outHeight.toFloat()

        GLES30.glUniform1f(uScaleLoc, screenScale)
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
        GLES30.glViewport(0, 0, halfW, outHeight)
        GLES30.glUniform1f(uShiftLoc, inwardShiftNorm)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // Right Eye
        GLES30.glViewport(halfW, 0, outWidth - halfW, outHeight)
        GLES30.glUniform1f(uShiftLoc, -inwardShiftNorm)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    override fun release() {
        super.release()
        if (programId != 0) {
            GLES30.glDeleteProgram(programId)
            programId = 0
        }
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
