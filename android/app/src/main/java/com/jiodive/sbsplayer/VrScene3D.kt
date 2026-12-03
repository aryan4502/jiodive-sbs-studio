package com.jiodive.sbsplayer

import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

enum class VrEnvironment(val label: String) {
    IMAX_THEATER("IMAX Theater"),
    COZY_LOUNGE("Cozy Lounge"),
    COSMIC_SPACE("Cosmic Space"),
    PURE_BLACK("Pure Black (Direct)")
}

enum class ScreenFollowMode(val label: String) {
    AUTO_RECLINE("Auto-Recline (Sit/Lie)"),
    LOCKED_FRONT("Always Front"),
    FIXED_ROOM("Fixed Theater")
}

class VrScene3D {

    private var colorProg: Int = 0
    private var uMvpColorLoc: Int = 0
    private var uAlphaColorLoc: Int = 0

    // Curved screen mesh (pos3 + uv2)
    private lateinit var screenBuf: FloatBuffer
    private var screenVertCount: Int = 0

    // Environment colored geometry buffers (pos3 + rgb3)
    private lateinit var theaterBuf: FloatBuffer
    private var theaterVertCount: Int = 0

    private lateinit var loungeBuf: FloatBuffer
    private var loungeVertCount: Int = 0

    private lateinit var starsBuf: FloatBuffer
    private var starsVertCount: Int = 0

    private var initialized = false

    fun initGl() {
        if (initialized) return
        val vs = """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aCol;
            uniform mat4 uMvp;
            out vec3 vCol;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                vCol = aCol;
            }
        """.trimIndent()

        val fs = """
            #version 300 es
            precision mediump float;
            in vec3 vCol;
            uniform float uAlpha;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(vCol, uAlpha);
            }
        """.trimIndent()

        colorProg = buildProgram(vs, fs)
        uMvpColorLoc = GLES30.glGetUniformLocation(colorProg, "uMvp")
        uAlphaColorLoc = GLES30.glGetUniformLocation(colorProg, "uAlpha")

        buildCurvedScreenMesh()
        buildTheaterMesh()
        buildLoungeMesh()
        buildStarsMesh()
        initialized = true
    }

    fun getScreenBuffer(): FloatBuffer = screenBuf
    fun getScreenVertCount(): Int = screenVertCount

    fun drawEnvironment(env: VrEnvironment, mvpMatrix: FloatArray) {
        if (!initialized || env == VrEnvironment.PURE_BLACK) return

        GLES30.glUseProgram(colorProg)
        GLES30.glUniformMatrix4fv(uMvpColorLoc, 1, false, mvpMatrix, 0)
        GLES30.glUniform1f(uAlphaColorLoc, 1.0f)

        when (env) {
            VrEnvironment.IMAX_THEATER -> drawColoredTriangles(theaterBuf, theaterVertCount)
            VrEnvironment.COZY_LOUNGE -> drawColoredTriangles(loungeBuf, loungeVertCount)
            VrEnvironment.COSMIC_SPACE -> {
                GLES30.glDrawArrays(GLES30.GL_POINTS, 0, 0) // no-op safety
                drawStars(mvpMatrix)
            }
            VrEnvironment.PURE_BLACK -> {}
        }
    }

    private fun drawColoredTriangles(buf: FloatBuffer, count: Int) {
        buf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 24, buf)
        buf.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 24, buf)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, count)
    }

    private fun drawStars(mvpMatrix: FloatArray) {
        GLES30.glUseProgram(colorProg)
        GLES30.glUniformMatrix4fv(uMvpColorLoc, 1, false, mvpMatrix, 0)
        GLES30.glUniform1f(uAlphaColorLoc, 1.0f)
        starsBuf.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 24, starsBuf)
        starsBuf.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 24, starsBuf)
        // Draw tiny star quads (each star = 6 verts)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, starsVertCount)
    }

    private fun buildCurvedScreenMesh() {
        // Curved cinema screen: 28 segments, radius 6.2m, arc 72 deg (-36..+36), height ~3.9m
        val segs = 28
        val radius = 6.2f
        val halfArcRad = Math.toRadians(36.0).toFloat()
        val halfH = 1.95f
        val yCenter = 0.35f
        val floats = ArrayList<Float>((segs + 1) * 2 * 5)

        for (i in 0..segs) {
            val t = i.toFloat() / segs.toFloat()
            val angle = -halfArcRad + t * (2f * halfArcRad)
            val x = radius * sin(angle)
            val z = -radius * cos(angle)
            // Bottom vertex
            floats.add(x); floats.add(yCenter - halfH); floats.add(z); floats.add(t); floats.add(0f)
            // Top vertex
            floats.add(x); floats.add(yCenter + halfH); floats.add(z); floats.add(t); floats.add(1f)
        }

        screenVertCount = (segs + 1) * 2
        screenBuf = toFloatBuffer(floats)
    }

    private fun buildTheaterMesh() {
        val v = ArrayList<Float>()

        // Floor (dark burgundy/charcoal carpet)
        addQuad(v, -7.5f, -1.8f, -8.0f, 7.5f, -1.8f, -8.0f, 7.5f, -1.8f, 6.0f, -7.5f, -1.8f, 6.0f,
            0.06f, 0.03f, 0.04f, 0.03f, 0.015f, 0.025f)

        // Red center carpet aisle
        addQuad(v, -1.1f, -1.79f, -6.5f, 1.1f, -1.79f, -6.5f, 1.1f, -1.79f, 5.0f, -1.1f, -1.79f, 5.0f,
            0.22f, 0.04f, 0.06f, 0.14f, 0.02f, 0.03f)

        // Ceiling (deep midnight with subtle front glow)
        addQuad(v, -7.5f, 4.4f, 6.0f, 7.5f, 4.4f, 6.0f, 7.5f, 4.4f, -8.0f, -7.5f, 4.4f, -8.0f,
            0.02f, 0.025f, 0.04f, 0.04f, 0.05f, 0.08f)

        // Left & Right acoustic walls
        addQuad(v, -7.5f, -1.8f, 6.0f, -7.5f, -1.8f, -8.0f, -7.5f, 4.4f, -8.0f, -7.5f, 4.4f, 6.0f,
            0.05f, 0.055f, 0.08f, 0.025f, 0.03f, 0.045f)
        addQuad(v, 7.5f, -1.8f, -8.0f, 7.5f, -1.8f, 6.0f, 7.5f, 4.4f, 6.0f, 7.5f, 4.4f, -8.0f,
            0.05f, 0.055f, 0.08f, 0.025f, 0.03f, 0.045f)

        // Front wall behind screen & back wall
        addQuad(v, -7.5f, -1.8f, -8.0f, 7.5f, -1.8f, -8.0f, 7.5f, 4.4f, -8.0f, -7.5f, 4.4f, -8.0f,
            0.02f, 0.02f, 0.03f, 0.03f, 0.04f, 0.06f)
        addQuad(v, 7.5f, -1.8f, 6.0f, -7.5f, -1.8f, 6.0f, -7.5f, 4.4f, 6.0f, 7.5f, 4.4f, 6.0f,
            0.03f, 0.03f, 0.045f, 0.02f, 0.02f, 0.03f)

        // Stage platform below screen
        addBox(v, -5.6f, -1.8f, -7.4f, 5.6f, -1.45f, -5.5f, 0.10f, 0.05f, 0.06f)

        // Warm amber wall sconces along left & right walls
        for (zPos in listOf(-4.5f, -1.5f, 1.5f, 4.0f)) {
            addBox(v, -7.42f, 0.6f, zPos - 0.12f, -7.32f, 1.9f, zPos + 0.12f, 0.85f, 0.55f, 0.22f)
            addBox(v, 7.32f, 0.6f, zPos - 0.12f, 7.42f, 1.9f, zPos + 0.12f, 0.85f, 0.55f, 0.22f)
        }

        // Tiered rows of crimson velvet cinema seats in front of viewer (leaving center aisle clear)
        val rows = listOf(Pair(-1.6f, -1.4f), Pair(-3.0f, -1.55f), Pair(-4.3f, -1.7f))
        for ((zRow, yBase) in rows) {
            for (seatIdx in -4..4) {
                if (seatIdx == 0) continue // center aisle
                val x = seatIdx * 1.15f
                // Seat cushion + backrest
                addBox(v, x - 0.42f, yBase, zRow - 0.3f, x + 0.42f, yBase + 0.35f, zRow + 0.25f, 0.36f, 0.06f, 0.09f)
                addBox(v, x - 0.42f, yBase + 0.35f, zRow - 0.3f, x + 0.42f, yBase + 1.05f, zRow - 0.14f, 0.45f, 0.08f, 0.12f)
            }
        }

        theaterVertCount = v.size / 6
        theaterBuf = toFloatBuffer(v)
    }

    private fun buildLoungeMesh() {
        val v = ArrayList<Float>()

        // Warm walnut floor
        addQuad(v, -6.5f, -1.6f, -7.5f, 6.5f, -1.6f, -7.5f, 6.5f, -1.6f, 5.5f, -6.5f, -1.6f, 5.5f,
            0.14f, 0.09f, 0.06f, 0.09f, 0.06f, 0.04f)

        // Cozy plush rug
        addQuad(v, -2.8f, -1.59f, -4.5f, 2.8f, -1.59f, -4.5f, 2.8f, -1.59f, 2.0f, -2.8f, -1.59f, 2.0f,
            0.18f, 0.16f, 0.20f, 0.12f, 0.11f, 0.15f)

        // Deep night ceiling
        addQuad(v, -6.5f, 4.0f, 5.5f, 6.5f, 4.0f, 5.5f, 6.5f, 4.0f, -7.5f, -6.5f, 4.0f, -7.5f,
            0.03f, 0.04f, 0.08f, 0.04f, 0.06f, 0.11f)

        // Soft indigo/slate walls
        addQuad(v, -6.5f, -1.6f, 5.5f, -6.5f, -1.6f, -7.5f, -6.5f, 4.0f, -7.5f, -6.5f, 4.0f, 5.5f,
            0.06f, 0.07f, 0.11f, 0.03f, 0.04f, 0.07f)
        addQuad(v, 6.5f, -1.6f, -7.5f, 6.5f, -1.6f, 5.5f, 6.5f, 4.0f, 5.5f, 6.5f, 4.0f, -7.5f,
            0.06f, 0.07f, 0.11f, 0.03f, 0.04f, 0.07f)
        addQuad(v, -6.5f, -1.6f, -7.5f, 6.5f, -1.6f, -7.5f, 6.5f, 4.0f, -7.5f, -6.5f, 4.0f, -7.5f,
            0.04f, 0.05f, 0.09f, 0.025f, 0.03f, 0.06f)
        addQuad(v, 6.5f, -1.6f, 5.5f, -6.5f, -1.6f, 5.5f, -6.5f, 4.0f, 5.5f, 6.5f, 4.0f, 5.5f,
            0.04f, 0.05f, 0.09f, 0.025f, 0.03f, 0.06f)

        // Warm bedside / lounge floor lamps
        addBox(v, -4.8f, -1.6f, -3.5f, -4.65f, 0.3f, -3.35f, 0.25f, 0.18f, 0.12f)
        addBox(v, -5.0f, 0.3f, -3.7f, -4.45f, 0.85f, -3.15f, 0.95f, 0.72f, 0.38f)
        addBox(v, 4.65f, -1.6f, -3.5f, 4.8f, 0.3f, -3.35f, 0.25f, 0.18f, 0.12f)
        addBox(v, 4.45f, 0.3f, -3.7f, 5.0f, 0.85f, -3.15f, 0.95f, 0.72f, 0.38f)

        // Low media console under screen
        addBox(v, -3.4f, -1.6f, -6.8f, 3.4f, -0.95f, -5.9f, 0.18f, 0.12f, 0.09f)

        loungeVertCount = v.size / 6
        loungeBuf = toFloatBuffer(v)
    }

    private fun buildStarsMesh() {
        val rng = Random(42)
        val v = ArrayList<Float>(360 * 18)
        for (i in 0 until 320) {
            val theta = rng.nextFloat() * (2f * Math.PI.toFloat())
            val phi = (rng.nextFloat() - 0.5f) * Math.PI.toFloat()
            val r = 18f + rng.nextFloat() * 14f
            val cx = r * cos(phi) * sin(theta)
            val cy = r * sin(phi)
            val cz = r * cos(phi) * cos(theta)
            val s = 0.045f + rng.nextFloat() * 0.065f
            val brightness = 0.55f + rng.nextFloat() * 0.45f
            val tintB = (brightness * 1.15f).coerceAtMost(1f)
            val tintR = brightness * (0.85f + rng.nextFloat() * 0.15f)
            // Small billboard-like triangle pair
            addQuad(v, cx - s, cy - s, cz, cx + s, cy - s, cz, cx + s, cy + s, cz, cx - s, cy + s, cz,
                tintR, brightness, tintB, tintR, brightness, tintB)
        }
        starsVertCount = v.size / 6
        starsBuf = toFloatBuffer(v)
    }

    private fun addQuad(
        v: ArrayList<Float>,
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        x2: Float, y2: Float, z2: Float,
        x3: Float, y3: Float, z3: Float,
        r1: Float, g1: Float, b1: Float,
        r2: Float, g2: Float, b2: Float
    ) {
        // Tri 1: 0, 1, 2
        v.add(x0); v.add(y0); v.add(z0); v.add(r1); v.add(g1); v.add(b1)
        v.add(x1); v.add(y1); v.add(z1); v.add(r1); v.add(g1); v.add(b1)
        v.add(x2); v.add(y2); v.add(z2); v.add(r2); v.add(g2); v.add(b2)
        // Tri 2: 0, 2, 3
        v.add(x0); v.add(y0); v.add(z0); v.add(r1); v.add(g1); v.add(b1)
        v.add(x2); v.add(y2); v.add(z2); v.add(r2); v.add(g2); v.add(b2)
        v.add(x3); v.add(y3); v.add(z3); v.add(r2); v.add(g2); v.add(b2)
    }

    private fun addBox(
        v: ArrayList<Float>,
        minX: Float, minY: Float, minZ: Float,
        maxX: Float, maxY: Float, maxZ: Float,
        r: Float, g: Float, b: Float
    ) {
        val dr = r * 0.72f
        val dg = g * 0.72f
        val db = b * 0.72f
        // Front (+Z)
        addQuad(v, minX, minY, maxZ, maxX, minY, maxZ, maxX, maxY, maxZ, minX, maxY, maxZ, r, g, b, r, g, b)
        // Back (-Z)
        addQuad(v, maxX, minY, minZ, minX, minY, minZ, minX, maxY, minZ, maxX, maxY, minZ, dr, dg, db, dr, dg, db)
        // Left (-X)
        addQuad(v, minX, minY, minZ, minX, minY, maxZ, minX, maxY, maxZ, minX, maxY, minZ, dr, dg, db, dr, dg, db)
        // Right (+X)
        addQuad(v, maxX, minY, maxZ, maxX, minY, minZ, maxX, maxY, minZ, maxX, maxY, maxZ, dr, dg, db, dr, dg, db)
        // Top (+Y)
        addQuad(v, minX, maxY, maxZ, maxX, maxY, maxZ, maxX, maxY, minZ, minX, maxY, minZ, r, g, b, r, g, b)
    }

    private fun toFloatBuffer(list: List<Float>): FloatBuffer {
        val arr = FloatArray(list.size) { list[it] }
        return ByteBuffer.allocateDirect(arr.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(arr); position(0) }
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
