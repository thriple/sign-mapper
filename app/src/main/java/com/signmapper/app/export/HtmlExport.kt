package com.signmapper.app.export

import com.signmapper.app.geo.Far
import com.signmapper.app.splat.PackedSplats
import java.util.Base64
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ExportPin(val x: Float, val y: Float, val z: Float, val label: String, val color: Int)
class ExportMarker(val number: Int, val x: Float, val y: Float, val z: Float)
/** A photo: embedded from [jpeg], or else linked by [src] (a path next to the page, for Memap Desktop's folder). */
class ExportPhoto(val x: Float, val y: Float, val z: Float, val jpeg: ByteArray?, val src: String? = null)

/**
 * Builds a single self-contained HTML page (template in assets/viewer/viewer.html) that shows a scan
 * in 3D in any browser, offline: points, pins, markers and photos. Points are packed as 16 bits per
 * axis within the scan's box (about 1 mm steps in a 60 m box) plus one RGB byte triple each.
 * Trained splats, if given, come packed (see [PackedSplats]) with the app's own splat shaders
 * ([splatVert], [splatFrag] from assets/splat), so the page draws them exactly like the app.
 * Fuzzy-layer points (Outdoor, geo/Far.kt: colour alpha Far.FUZZY_ALPHA) go last and are drawn
 * bigger ("soft": how many); [sky] (an equirectangular JPEG) is drawn behind the 3D view.
 */
object HtmlExport {
    const val PLACEHOLDER = "/*MEMAP_DATA*/"
    const val SPLAT_VERT = "/*SPLAT_VERT*/"
    const val SPLAT_FRAG = "/*SPLAT_FRAG*/"

    fun build(
        template: String,
        name: String,
        points: FloatArray,
        colors: IntArray?,
        pins: List<ExportPin>,
        markers: List<ExportMarker>,
        photos: List<ExportPhoto>,
        planAngle: Float = 0f,
        splats: PackedSplats? = null,
        splatVert: String = "",
        splatFrag: String = "",
        sky: ByteArray? = null,
    ): String {
        // Sharp points first, then the fuzzy ones.
        val order = colors?.takeIf { it.size == points.size / 3 }?.let { c ->
            c.indices.filter { !Far.isFuzzy(c[it]) } + c.indices.filter { Far.isFuzzy(c[it]) }
        }
        val soft = colors?.takeIf { order != null }?.count { Far.isFuzzy(it) } ?: 0
        @Suppress("NAME_SHADOWING")
        val points = if (order == null || soft == 0) points else FloatArray(points.size).also { out ->
            order.forEachIndexed { k, i -> System.arraycopy(points, i * 3, out, k * 3, 3) }
        }
        @Suppress("NAME_SHADOWING")
        val colors = if (order == null || soft == 0) colors else IntArray(order.size) { colors!![order[it]] }
        val n = points.size / 3
        val lo = FloatArray(3) { Float.MAX_VALUE }
        val hi = FloatArray(3) { -Float.MAX_VALUE }
        for (i in 0 until n) for (a in 0..2) {
            lo[a] = min(lo[a], points[i * 3 + a]); hi[a] = max(hi[a], points[i * 3 + a])
        }
        if (n == 0) for (a in 0..2) { lo[a] = 0f; hi[a] = 1f }
        val span = FloatArray(3) { max(hi[it] - lo[it], 1e-3f) }
        val pos = ByteArray(n * 6)
        for (i in 0 until n * 3) {
            val q = ((points[i] - lo[i % 3]) / span[i % 3] * 65535f).roundToInt().coerceIn(0, 65535)
            pos[i * 2] = q.toByte()
            pos[i * 2 + 1] = (q shr 8).toByte()
        }
        val col = colors?.takeIf { it.size == n }?.let { c ->
            ByteArray(n * 3).also { out ->
                for (i in 0 until n) {
                    val v = if (c[i] == 0) 0xFF808080.toInt() else c[i]
                    out[i * 3] = (v shr 16).toByte(); out[i * 3 + 1] = (v shr 8).toByte(); out[i * 3 + 2] = v.toByte()
                }
            }
        }
        val b64 = Base64.getEncoder()
        val sb = StringBuilder(pos.size * 2 + 4096)
        sb.append("window.MEMAP = {")
        sb.append("\"name\":").append(str(name))
        sb.append(",\"n\":").append(n)
        sb.append(",\"soft\":").append(soft)
        sb.append(",\"sky\":").append(if (sky == null) "null" else "\"data:image/jpeg;base64," + b64.encodeToString(sky) + "\"")
        sb.append(",\"angle\":").append(planAngle)
        sb.append(",\"min\":[").append(lo.joinToString(",")).append(']')
        sb.append(",\"span\":[").append(span.joinToString(",")).append(']')
        sb.append(",\"pos\":\"").append(b64.encodeToString(pos)).append('"')
        sb.append(",\"col\":").append(if (col == null) "null" else "\"" + b64.encodeToString(col) + "\"")
        sb.append(",\"pins\":[").append(pins.joinToString(",") {
            "{\"x\":${it.x},\"y\":${it.y},\"z\":${it.z},\"label\":${str(it.label)},\"color\":${it.color}}"
        }).append(']')
        sb.append(",\"markers\":[").append(markers.joinToString(",") {
            "{\"number\":${it.number},\"x\":${it.x},\"y\":${it.y},\"z\":${it.z}}"
        }).append(']')
        sb.append(",\"photos\":[").append(photos.joinToString(",") {
            val img = it.jpeg?.let { j -> "\"data:image/jpeg;base64," + b64.encodeToString(j) + "\"" } ?: it.src?.let { str(it) } ?: "null"
            "{\"x\":${it.x},\"y\":${it.y},\"z\":${it.z},\"img\":$img}"
        }).append(']')
        sb.append(",\"splats\":").append(
            if (splats == null || splats.count == 0) "null"
            else "{\"n\":${splats.count},\"min\":[${splats.min.joinToString(",")}],\"span\":[${splats.span.joinToString(",")}]," +
                "\"data\":\"${b64.encodeToString(splats.data)}\"}",
        )
        sb.append("};")
        return template.replace(PLACEHOLDER, sb.toString())
            .replace(SPLAT_VERT, splatVert)
            .replace(SPLAT_FRAG, splatFrag)
    }

    /** A JSON string that is also safe inside a script tag. */
    private fun str(s: String): String {
        val out = StringBuilder("\"")
        for (ch in s) {
            when {
                ch == '"' -> out.append("\\\"")
                ch == '\\' -> out.append("\\\\")
                ch == '<' || ch == '>' || ch == '&' || ch < ' ' || ch == ' ' || ch == ' ' ->
                    out.append("\\u").append(String.format("%04x", ch.code))
                else -> out.append(ch)
            }
        }
        return out.append('"').toString()
    }
}
