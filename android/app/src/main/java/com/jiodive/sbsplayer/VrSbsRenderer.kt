package com.jiodive.sbsplayer

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2

class VrSbsRenderer(
    private val onSurfaceReady: (Surface) -> Unit,
    private val requestRender: () -> Unit
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    @Volatile var screenScale: Float = 0.70f
    @Volatile var inwardShiftNorm: Float = 0.074f // +90px on 1212px half-width
    @Volatile var barrelStrength: Float = 0.14f
    @Volatile var cinemaZoom: Boolean = false
    @Volatile var videoAspect: Float = 16f / 9f
    @Volatile var environment: VrEnvironment = VrEnvironment.IMAX_THEATER
    @Volatile var followMode: ScreenFollowMode = ScreenFollowMode.AUTO_RECLINE

    private val renderedFrames = java.util.concurrent.atomic.AtomicInteger(0)
    fun consumeFps(): Int = renderedFrames.getAndSet(0)

    private val scene3d = VrScene3D()

    private var viewWidth: Int = 1
    private var viewHeight: Int = 1
    private var oesTextureId: Int = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var frameAvailable = false
    private val frameLock = Object()

    // Direct 2D-in-SBS program (used for PURE_BLACK)
    private var directProg: Int = 0
    private var dTexLoc: Int = 0
    private var dTransformLoc: Int = 0
    private var dScaleLoc: Int = 0
    private var dShiftLoc: Int = 0
    private var dBarrelLoc: Int = 0
    private var dVideoAspectLoc: Int = 0
    private var dEyeAspectLoc: Int = 0
    private var dCinemaZoomLoc: Int = 0

    // 3D Curved Screen program (OES texture on 3D curved mesh)
    private var screen3dProg: Int = 0
    private var s3dMvpLoc: Int = 0
    private var s3dTexLoc: Int = 0
    private var s3dTransformLoc: Int = 0
    private var s3dVideoAspectLoc: Int = 0
    private var s3dCinemaZoomLoc: Int = 0

    // Post-process JioDive Barrel + IPD program (reads 2D eye FBO texture)
    private var postProg: Int = 0
    private var pTexLoc: Int = 0
    private var pScaleLoc: Int = 0
    private var pShiftLoc: Int = 0
    private var pBarrelLoc: Int = 0

    // Offscreen Eye FBO (1212x1080 or matched to halfW x viewHeight)
    private var eyeFbo: Int = 0
    private var eyeTex: Int = 0
    private var eyeDepthRb: Int = 0
    private var eyeFboW: Int = 0
    private var eyeFboH: Int = 0

    private val stMatrix = FloatArray(16)
    private val headLock = Object()
    private val currentHeadMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val anchorInvMat = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var anchorInitialized = false

    // Smooth auto-recline / follow state
    private var autoPitchDeg = 0f
    private var followYawDeg = 0f
    private var followPitchDeg = 0f
    private var pitchHoldStartMs = 0L

    private val relHeadMat = FloatArray(16)
    private val viewMat = FloatArray(16)
    private val projMat = FloatArray(16)
    private val modelMat = FloatArray(16)
    private val vpMat = FloatArray(16)
    private val mvpMat = FloatArray(16)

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

    fun updateHeadRotationMatrix(rotMat4: FloatArray) {
        synchronized(headLock) {
            System.arraycopy(rotMat4, 0, currentHeadMat, 0, 16)
            if (!anchorInitialized) {
                Matrix.transposeM(anchorInvMat, 0, currentHeadMat, 0)
                anchorInitialized = true
            }
        }
        if (environment != VrEnvironment.PURE_BLACK) {
            requestRender()
        }
    }

    fun recenterView() {
        synchronized(headLock) {
            Matrix.transposeM(anchorInvMat, 0, currentHeadMat, 0)
            anchorInitialized = true
            autoPitchDeg = 0f
            followYawDeg = 0f
            followPitchDeg = 0f
            pitchHoldStartMs = 0L
        }
        requestRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        scene3d.initGl()

        val quadVs = """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
        """.trimIndent()

        val directFs = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            in vec2 vUv;
            out vec4 fragColor;

            uniform samplerExternalOES uTex;
            uniform mat4 uTransform;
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
                    p *= (1.0 + uBarrel * r2 + (uBarrel * 0.25) * r2 * r2);
                }
                vec2 q = p / max(0.35, uScale);
                float targetAspect = (uCinemaZoom == 1) ? min(uVideoAspect, 1.7777) : uVideoAspect;
                float ratio = targetAspect / max(0.2, uEyeAspect);
                if (ratio > 1.0) q.y *= ratio; else q.x /= ratio;
                if (uCinemaZoom == 1 && uVideoAspect > 1.7777) q.x *= (1.7777 / uVideoAspect);
                vec2 uv = q * 0.5 + 0.5;
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                vec4 tUv = uTransform * vec4(uv.x, uv.y, 0.0, 1.0);
                fragColor = texture(uTex, tUv.xy);
            }
        """.trimIndent()

        directProg = buildProgram(quadVs, directFs)
        dTexLoc = GLES30.glGetUniformLocation(directProg, "uTex")
        dTransformLoc = GLES30.glGetUniformLocation(directProg, "uTransform")
        dScaleLoc = GLES30.glGetUniformLocation(directProg, "uScale")
        dShiftLoc = GLES30.glGetUniformLocation(directProg, "uShift")
        dBarrelLoc = GLES30.glGetUniformLocation(directProg, "uBarrel")
        dVideoAspectLoc = GLES30.glGetUniformLocation(directProg, "uVideoAspect")
        dEyeAspectLoc = GLES30.glGetUniformLocation(directProg, "uEyeAspect")
        dCinemaZoomLoc = GLES30.glGetUniformLocation(directProg, "uCinemaZoom")

        val s3dVs = """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec2 aUv;
            uniform mat4 uMvp;
            out vec2 vUv;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                vUv = aUv;
            }
        """.trimIndent()

        val s3dFs = """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            in vec2 vUv;
            out vec4 fragColor;
            uniform samplerExternalOES uTex;
            uniform mat4 uTransform;
            uniform float uVideoAspect;
            uniform int uCinemaZoom;

            void main() {
                // Curved screen mesh aspect is ~1.95:1 (7.6m wide / 3.9m tall)
                float screenAspect = 1.95;
                float targetAspect = (uCinemaZoom == 1) ? min(uVideoAspect, 1.7777) : uVideoAspect;
                vec2 uv = vUv;
                float ratio = targetAspect / screenAspect;
                if (ratio > 1.0) {
                    uv.y = (uv.y - 0.5) * ratio + 0.5;
                } else {
                    uv.x = (uv.x - 0.5) / max(0.2, ratio) + 0.5;
                }
                if (uCinemaZoom == 1 && uVideoAspect > 1.7777) {
                    uv.x = (uv.x - 0.5) * (1.7777 / uVideoAspect) + 0.5;
                }
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                    fragColor = vec4(0.02, 0.02, 0.03, 1.0);
                    return;
                }
                vec4 tUv = uTransform * vec4(uv.x, uv.y, 0.0, 1.0);
                fragColor = texture(uTex, tUv.xy);
            }
        """.trimIndent()

        screen3dProg = buildProgram(s3dVs, s3dFs)
        s3dMvpLoc = GLES30.glGetUniformLocation(screen3dProg, "uMvp")
        s3dTexLoc = GLES30.glGetUniformLocation(screen3dProg, "uTex")
        s3dTransformLoc = GLES30.glGetUniformLocation(screen3dProg, "uTransform")
        s3dVideoAspectLoc = GLES30.glGetUniformLocation(screen3dProg, "uVideoAspect")
        s3dCinemaZoomLoc = GLES30.glGetUniformLocation(screen3dProg, "uCinemaZoom")

        val postFs = """
            #version 300 es
            precision highp float;
            in vec2 vUv;
            out vec4 fragColor;
            uniform sampler2D uTex;
            uniform float uScale;
            uniform float uShift;
            uniform float uBarrel;

            void main() {
                vec2 p = (vUv - vec2(0.5 + uShift, 0.5)) * 2.0;
                if (uBarrel > 0.001) {
                    float r2 = dot(p, p);
                    p *= (1.0 + uBarrel * r2 + (uBarrel * 0.25) * r2 * r2);
                }
                // Slightly larger scale in 3D room so the theater fills peripheral vision nicely
                vec2 q = p / max(0.45, min(1.0, uScale + 0.22));
                vec2 uv = q * 0.5 + 0.5;
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                fragColor = texture(uTex, uv);
            }
        """.trimIndent()

        postProg = buildProgram(quadVs, postFs)
        pTexLoc = GLES30.glGetUniformLocation(postProg, "uTex")
        pScaleLoc = GLES30.glGetUniformLocation(postProg, "uScale")
        pShiftLoc = GLES30.glGetUniformLocation(postProg, "uShift")
        pBarrelLoc = GLES30.glGetUniformLocation(postProg, "uBarrel")

        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        surfaceTexture = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener(this@VrSbsRenderer)
        }
        surface = Surface(surfaceTexture).also { onSurfaceReady(it) }
        Matrix.setIdentityM(stMatrix, 0)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(2)
        viewHeight = height.coerceAtLeast(2)
        ensureEyeFbo(viewWidth / 2, viewHeight)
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

        if (environment == VrEnvironment.PURE_BLACK) {
            drawPureBlackSbs()
        } else {
            draw3dVrEnvironment()
        }
        renderedFrames.incrementAndGet()
    }

    private fun drawPureBlackSbs() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(directProg)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(dTexLoc, 0)
        GLES30.glUniformMatrix4fv(dTransformLoc, 1, false, stMatrix, 0)

        val halfW = viewWidth / 2
        val eyeAspect = halfW.toFloat() / viewHeight.toFloat()

        GLES30.glUniform1f(dScaleLoc, screenScale)
        GLES30.glUniform1f(dBarrelLoc, barrelStrength)
        GLES30.glUniform1f(dVideoAspectLoc, videoAspect)
        GLES30.glUniform1f(dEyeAspectLoc, eyeAspect)
        GLES30.glUniform1i(dCinemaZoomLoc, if (cinemaZoom) 1 else 0)

        bindQuadAttribs()

        GLES30.glViewport(0, 0, halfW, viewHeight)
        GLES30.glUniform1f(dShiftLoc, inwardShiftNorm)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glViewport(halfW, 0, viewWidth - halfW, viewHeight)
        GLES30.glUniform1f(dShiftLoc, -inwardShiftNorm)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun draw3dVrEnvironment() {
        val halfW = viewWidth / 2
        if (eyeFbo == 0 || eyeFboW != halfW || eyeFboH != viewHeight) {
            ensureEyeFbo(halfW, viewHeight)
        }

        // Compute relative head pose from anchor
        synchronized(headLock) {
            Matrix.multiplyMM(relHeadMat, 0, anchorInvMat, 0, currentHeadMat, 0)
        }

        // Forward vector in world space is -Z column of transpose(relHeadMat) -> row 2 negated
        val fwdX = -relHeadMat[8]
        val fwdY = -relHeadMat[9]
        val fwdZ = -relHeadMat[10]
        val headPitchDeg = Math.toDegrees(asin(fwdY.coerceIn(-0.99f, 0.99f).toDouble())).toFloat()
        val headYawDeg = Math.toDegrees(atan2(-fwdX.toDouble(), -fwdZ.toDouble())).toFloat()

        val now = System.currentTimeMillis()
        when (followMode) {
            ScreenFollowMode.AUTO_RECLINE -> {
                if (abs(headPitchDeg - autoPitchDeg) > 18f) {
                    if (pitchHoldStartMs == 0L) pitchHoldStartMs = now
                    if (now - pitchHoldStartMs > 850L) {
                        autoPitchDeg += (headPitchDeg - autoPitchDeg) * 0.08f
                    }
                } else {
                    pitchHoldStartMs = 0L
                    autoPitchDeg += (headPitchDeg - autoPitchDeg) * 0.02f
                }
                followYawDeg += (0f - followYawDeg) * 0.1f
                followPitchDeg = autoPitchDeg
            }
            ScreenFollowMode.LOCKED_FRONT -> {
                followYawDeg += (headYawDeg - followYawDeg) * 0.14f
                followPitchDeg += (headPitchDeg - followPitchDeg) * 0.14f
            }
            ScreenFollowMode.FIXED_ROOM -> {
                followYawDeg += (0f - followYawDeg) * 0.1f
                followPitchDeg += (0f - followPitchDeg) * 0.1f
            }
        }

        val eyeAspect = eyeFboW.toFloat() / eyeFboH.coerceAtLeast(1).toFloat()
        Matrix.perspectiveM(projMat, 0, 62f, eyeAspect, 0.1f, 60f)

        // Clear main screen once
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        val eyeOffsets = floatArrayOf(-0.032f, 0.032f)
        val ipdShifts = floatArrayOf(inwardShiftNorm, -inwardShiftNorm)
        val viewportsX = intArrayOf(0, halfW)
        val viewportsW = intArrayOf(halfW, viewWidth - halfW)

        for (eye in 0..1) {
            // Pass 1: Render 3D scene + curved screen into offscreen eyeFbo
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, eyeFbo)
            GLES30.glViewport(0, 0, eyeFboW, eyeFboH)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)

            when (environment) {
                VrEnvironment.IMAX_THEATER -> GLES30.glClearColor(0.015f, 0.015f, 0.025f, 1f)
                VrEnvironment.COZY_LOUNGE -> GLES30.glClearColor(0.02f, 0.025f, 0.05f, 1f)
                VrEnvironment.COSMIC_SPACE -> GLES30.glClearColor(0.005f, 0.008f, 0.02f, 1f)
                VrEnvironment.PURE_BLACK -> GLES30.glClearColor(0f, 0f, 0f, 1f)
            }
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

            // View matrix: transpose(relHeadMat) * translate(-eyeX, 0, 0)
            Matrix.transposeM(viewMat, 0, relHeadMat, 0)
            Matrix.translateM(viewMat, 0, -eyeOffsets[eye], 0f, 0f)
            Matrix.multiplyMM(vpMat, 0, projMat, 0, viewMat, 0)

            // World model matrix (tilts for Auto-Recline so floor/walls/screen match lying-down posture)
            Matrix.setIdentityM(modelMat, 0)
            if (followMode == ScreenFollowMode.AUTO_RECLINE) {
                Matrix.rotateM(modelMat, 0, autoPitchDeg, 1f, 0f, 0f)
            }
            Matrix.multiplyMM(mvpMat, 0, vpMat, 0, modelMat, 0)
            scene3d.drawEnvironment(environment, mvpMat)

            // Screen model matrix (follows gaze in LOCKED_FRONT, or tilts with room in AUTO_RECLINE)
            Matrix.setIdentityM(modelMat, 0)
            if (followMode == ScreenFollowMode.LOCKED_FRONT) {
                Matrix.rotateM(modelMat, 0, followYawDeg, 0f, 1f, 0f)
                Matrix.rotateM(modelMat, 0, followPitchDeg, 1f, 0f, 0f)
            } else if (followMode == ScreenFollowMode.AUTO_RECLINE) {
                Matrix.rotateM(modelMat, 0, autoPitchDeg, 1f, 0f, 0f)
            }
            Matrix.multiplyMM(mvpMat, 0, vpMat, 0, modelMat, 0)

            GLES30.glUseProgram(screen3dProg)
            GLES30.glUniformMatrix4fv(s3dMvpLoc, 1, false, mvpMat, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(s3dTexLoc, 0)
            GLES30.glUniformMatrix4fv(s3dTransformLoc, 1, false, stMatrix, 0)
            GLES30.glUniform1f(s3dVideoAspectLoc, videoAspect)
            GLES30.glUniform1i(s3dCinemaZoomLoc, if (cinemaZoom) 1 else 0)

            val sBuf = scene3d.getScreenBuffer()
            sBuf.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, sBuf)
            sBuf.position(3)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, sBuf)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, scene3d.getScreenVertCount())

            // Pass 2: Post-process eyeFbo -> Screen Half with JioDive Barrel Warp + IPD Shift
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glViewport(viewportsX[eye], 0, viewportsW[eye], viewHeight)

            GLES30.glUseProgram(postProg)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, eyeTex)
            GLES30.glUniform1i(pTexLoc, 0)
            GLES30.glUniform1f(pScaleLoc, screenScale)
            GLES30.glUniform1f(pShiftLoc, ipdShifts[eye])
            GLES30.glUniform1f(pBarrelLoc, barrelStrength)

            bindQuadAttribs()
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    private fun bindQuadAttribs() {
        vertexBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)
        vertexBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)
    }

    private fun ensureEyeFbo(w: Int, h: Int) {
        val safeW = w.coerceAtLeast(2)
        val safeH = h.coerceAtLeast(2)
        if (eyeFbo != 0 && eyeFboW == safeW && eyeFboH == safeH) return
        deleteEyeFbo()

        eyeFboW = safeW
        eyeFboH = safeH

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        eyeFbo = fbos[0]

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        eyeTex = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, eyeTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, safeW, safeH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val rbs = IntArray(1)
        GLES30.glGenRenderbuffers(1, rbs, 0)
        eyeDepthRb = rbs[0]
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, eyeDepthRb)
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT16, safeW, safeH)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, eyeFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, eyeTex, 0)
        GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, eyeDepthRb)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun deleteEyeFbo() {
        if (eyeFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(eyeFbo), 0); eyeFbo = 0 }
        if (eyeTex != 0) { GLES30.glDeleteTextures(1, intArrayOf(eyeTex), 0); eyeTex = 0 }
        if (eyeDepthRb != 0) { GLES30.glDeleteRenderbuffers(1, intArrayOf(eyeDepthRb), 0); eyeDepthRb = 0 }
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
