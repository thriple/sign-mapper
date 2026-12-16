package com.signmapper.app.splat

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The 3D viewer's orbit camera (same maths as ScanViewerScreen's Orbit, so the Canvas overlays drawn
 * on top line up): looking at [center] from [dist] metres, turned by [yaw] and tilted by [pitch];
 * focal length min(width, height) × 0.9 pixels, centred.
 */
data class OrbitCamera(val yaw: Float, val pitch: Float, val dist: Float, val center: FloatArray)

/**
 * Draws trained splats with OpenGL ES 3 (shaders in assets/splat). Back-to-front order is sorted on a
 * background thread and redone when the view direction turns. Renders only when something changes.
 */
class SplatGlView(context: Context) : GLSurfaceView(context) {
    private val renderer = SplatRenderer(context, ::requestRender)

    init {
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** [sky]: the scan's sky sphere (equirectangular, geo/Far.kt) drawn behind the splats, or none. */
    fun show(cloud: SplatCloud?, camera: OrbitCamera, sky: Bitmap? = null) {
        renderer.cloud = cloud
        renderer.camera = camera
        renderer.sky = sky
        requestRender()
    }

    /** Stops the sorting thread; call when the view leaves the screen. */
    fun release() = renderer.release()
}

private class SplatRenderer(private val context: Context, private val redraw: () -> Unit) : GLSurfaceView.Renderer {
    @Volatile var cloud: SplatCloud? = null
    @Volatile var camera: OrbitCamera? = null
    @Volatile var sky: Bitmap? = null

    private val sorter = Executors.newSingleThreadExecutor { r -> Thread(r, "splat-sort").apply { isDaemon = true } }
    private val sorting = AtomicBoolean(false)
    private val sorted = AtomicReference<Pair<SplatCloud, IntArray>?>(null)

    private var program = 0
    private var vao = 0
    private var texture = 0
    private var indexBuffer = 0
    private var indices: IntBuffer? = null
    private var uploaded: SplatCloud? = null
    private var sortedFor = FloatArray(3) // forward direction of the order on the GPU
    private var width = 1
    private var height = 1
    private var maxTexture = 0
    private val view = FloatArray(16)
    private val forward = FloatArray(3)
    private val eye = FloatArray(3)

    private var uView = 0; private var uFocal = 0; private var uViewport = 0; private var uEye = 0; private var uData = 0
    private var skyProgram = 0
    private var skyTexture = 0
    private var skyUploaded: Bitmap? = null
    private var uSkyRot = 0; private var uSkyFocal = 0; private var uSkyViewport = 0; private var uSky = 0

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // A new GL context: everything has to be made again.
        uploaded = null
        texture = 0
        program = buildProgram(asset("splat/splat.vert"), asset("splat/splat.frag"))
        uView = GLES30.glGetUniformLocation(program, "u_view")
        uFocal = GLES30.glGetUniformLocation(program, "u_focal")
        uViewport = GLES30.glGetUniformLocation(program, "u_viewport")
        uEye = GLES30.glGetUniformLocation(program, "u_eye")
        uData = GLES30.glGetUniformLocation(program, "u_data")
        skyProgram = buildProgram(SKY_VS, SKY_FS)
        uSkyRot = GLES30.glGetUniformLocation(skyProgram, "u_rot")
        uSkyFocal = GLES30.glGetUniformLocation(skyProgram, "u_focal")
        uSkyViewport = GLES30.glGetUniformLocation(skyProgram, "u_viewport")
        uSky = GLES30.glGetUniformLocation(skyProgram, "u_sky")
        skyTexture = 0
        skyUploaded = null
        val ids = IntArray(3)
        GLES30.glGenVertexArrays(1, ids, 0)
        vao = ids[0]
        GLES30.glGenBuffers(2, ids, 1)
        indexBuffer = ids[2]
        GLES30.glBindVertexArray(vao)
        val corners = floatArrayOf(-2f, -2f, 2f, -2f, -2f, 2f, 2f, 2f)
        val cb = ByteBuffer.allocateDirect(corners.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(corners)
        cb.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[1])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, corners.size * 4, cb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, indexBuffer)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribIPointer(1, 1, GLES30.GL_UNSIGNED_INT, 0, 0)
        GLES30.glVertexAttribDivisor(1, 1)
        GLES30.glBindVertexArray(0)
        val max = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, max, 0)
        maxTexture = max[0]
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w
        height = h
        GLES30.glViewport(0, 0, w, h)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val c = cloud ?: return
        val cam = camera ?: return
        if (program == 0) return
        if (c !== uploaded && !upload(c)) return

        orbit(cam)
        drawSky()
        sorted.getAndSet(null)?.let { (forCloud, order) ->
            if (forCloud === c) {
                val buf = indices!!
                buf.position(0)
                buf.put(order, 0, c.count)
                buf.position(0)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, indexBuffer)
                GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, c.count * 4, buf)
            }
        }
        val turned = forward[0] * sortedFor[0] + forward[1] * sortedFor[1] + forward[2] * sortedFor[2] < 0.9998f
        if (turned && sorting.compareAndSet(false, true)) {
            val dir = forward.copyOf()
            sortedFor = dir
            sorter.execute {
                try {
                    val order = IntArray(c.count)
                    SplatSorter(c.count).sort(c.centers, dir, order)
                    sorted.set(c to order)
                } finally {
                    sorting.set(false)
                }
                redraw()
            }
        }

        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(uData, 0)
        GLES30.glUniformMatrix4fv(uView, 1, false, view, 0)
        val f = min(width, height) * 0.9f
        GLES30.glUniform2f(uFocal, f, f)
        GLES30.glUniform2f(uViewport, width.toFloat(), height.toFloat())
        GLES30.glUniform3f(uEye, eye[0], eye[1], eye[2])
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, c.count)
        GLES30.glBindVertexArray(0)
    }

    /** The sky sphere behind everything: per pixel, the view ray's direction looked up in the picture. */
    private fun drawSky() {
        val bmp = sky ?: return
        if (skyProgram == 0 || bmp.isRecycled) return
        if (bmp !== skyUploaded) {
            if (skyTexture == 0) {
                val t = IntArray(1)
                GLES30.glGenTextures(1, t, 0)
                skyTexture = t[0]
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, skyTexture)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            skyUploaded = bmp
        }
        GLES30.glUseProgram(skyProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, skyTexture)
        GLES30.glUniform1i(uSky, 0)
        // The camera's turn: the top-left 3×3 of [view] (rows are the camera's axes in the world).
        val rot = floatArrayOf(view[0], view[1], view[2], view[4], view[5], view[6], view[8], view[9], view[10])
        GLES30.glUniformMatrix3fv(uSkyRot, 1, false, rot, 0)
        GLES30.glUniform1f(uSkyFocal, min(width, height) * 0.9f)
        GLES30.glUniform2f(uSkyViewport, width.toFloat(), height.toFloat())
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glBindVertexArray(vao) // attribute 0 holds a quad's corners at ±2: covers the screen
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    /** Sends [c] to the GPU: the splat texture and a first (unsorted) order. False if it can't fit. */
    private fun upload(c: SplatCloud): Boolean {
        val rows = (c.count + SPLATS_PER_ROW - 1) / SPLATS_PER_ROW
        if (TEXTURE_WIDTH > maxTexture || rows > maxTexture) {
            Log.w(TAG, "${c.count} splats need a ${TEXTURE_WIDTH}x$rows texture; this GPU allows $maxTexture")
            uploaded = c // don't retry every frame
            return false
        }
        val data = ByteBuffer.allocateDirect(rows * TEXTURE_WIDTH * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        data.put(c.texels)
        data.position(0)
        if (texture == 0) {
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            texture = t[0]
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, TEXTURE_WIDTH, rows, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, data)

        val idx = ByteBuffer.allocateDirect(c.count * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
        for (i in 0 until c.count) idx.put(i, i)
        indices = idx
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, indexBuffer)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, c.count * 4, idx, GLES30.GL_DYNAMIC_DRAW)
        sortedFor = FloatArray(3) // forces a sort
        uploaded = c
        return true
    }

    /** Fills [view] (column-major, world to camera), [forward] and [eye] from the orbit camera. */
    private fun orbit(cam: OrbitCamera) {
        val cy = cos(cam.yaw); val sy = sin(cam.yaw); val cp = cos(cam.pitch); val sp = sin(cam.pitch)
        val r = arrayOf(floatArrayOf(cy, 0f, sy), floatArrayOf(sp * sy, cp, -sp * cy), floatArrayOf(-cp * sy, sp, cp * cy))
        val c = cam.center
        view.fill(0f)
        for (row in 0 until 3) {
            for (col in 0 until 3) view[col * 4 + row] = r[row][col]
            view[12 + row] = -(r[row][0] * c[0] + r[row][1] * c[1] + r[row][2] * c[2])
        }
        view[14] -= cam.dist
        view[15] = 1f
        for (k in 0 until 3) {
            forward[k] = -r[2][k]
            eye[k] = c[k] + cam.dist * r[2][k]
        }
    }

    fun release() = sorter.shutdownNow()

    private fun asset(path: String) = context.assets.open(path).bufferedReader().use { it.readText() }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) Log.e(TAG, "shader: " + GLES30.glGetShaderInfoLog(s))
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glBindAttribLocation(p, 0, "a_corner")
        GLES30.glBindAttribLocation(p, 1, "a_index")
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.e(TAG, "link: " + GLES30.glGetProgramInfoLog(p))
            return 0
        }
        return p
    }

    companion object {
        private const val TAG = "SplatView"
        const val SPLATS_PER_ROW = 512
        const val TEXTURE_WIDTH = SPLATS_PER_ROW * SplatCloud.TEXELS // 3584, matches splat.vert

        // Same lookup as geo/Far.kt skyBin: longitude 0 looks down -Z, row 0 is straight up.
        private const val SKY_VS = """#version 300 es
in vec2 a_corner;
void main() { gl_Position = vec4(a_corner * 0.5, 0.0, 1.0); }
"""
        private const val SKY_FS = """#version 300 es
precision highp float;
uniform sampler2D u_sky;
uniform mat3 u_rot;
uniform float u_focal;
uniform vec2 u_viewport;
out vec4 color;
void main() {
    vec3 d = vec3((gl_FragCoord.xy - 0.5 * u_viewport) / u_focal, -1.0);
    vec3 w = normalize(d * u_rot);
    float lon = atan(w.x, -w.z);
    float lat = asin(clamp(w.y, -1.0, 1.0));
    color = vec4(texture(u_sky, vec2(lon / 6.2831853 + 0.5, 0.5 - lat / 3.1415927)).rgb, 1.0);
}
"""
    }
}
