package com.signmapper.desktop

import com.signmapper.app.export.KeyframeInfo
import com.signmapper.app.geo.Sighting
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * A pin, photo or marker spot from scan.json (metres, Y up), with when it was recorded ([t] seconds
 * into the scan, -1 if unknown) so refining the scan can move it.
 */
class Pin(val x: Float, val y: Float, val z: Float, val color: Int, val inches: Double?, val note: String, val t: Float = -1f)
class Photo(val id: String, val x: Float, val y: Float, val z: Float, val t: Float = -1f)
class Marker(val number: Int, val x: Float, val y: Float, val z: Float, val t: Float = -1f)

/** What the desktop needs from a scan's scan.json (the phone's ScanStore writes it). */
class ScanInfo(
    val name: String,
    val pins: List<Pin>,
    val photos: List<Photo>,
    val markers: List<Marker>,
    val haze: Int,
    val flat: Boolean,
    val fusedPoints: Int,
    val useFused: Boolean,
    /** Every marker sighting as recorded, and the scan's clock start (for refining). */
    val sightings: List<Sighting> = emptyList(),
    val clockStartNs: Long = 0L,
    /** Outdoor fuzzy layer and sky sphere switches (View options "Far fill" and "Sky" on the phone). */
    val farFill: Boolean = true,
    val sky: Boolean = true,
    /** Made from a video or photos (Video.kt): few points, no depth, and no real size of its own. */
    val video: Boolean = false,
)

/** Reads an unzipped scan export ("Save raw scan data" on the phone). */
class ScanFolder(val dir: File) {
    /** The scan's settings and spots; replaced when the scan is refined here (Pipeline). */
    var info: ScanInfo = parseScan(JSONObject(File(dir, "scan.json").readText()))

    /** Writes [info]'s spots and fused point count back into scan.json (after a refine), keeping its other keys. */
    fun saveInfo() {
        val o = JSONObject(File(dir, "scan.json").readText())
        fun spots(key: String, xyz: List<Triple<Float, Float, Float>>, inPose: Boolean) {
            val a = o.optJSONArray(key) ?: return
            for (i in 0 until minOf(a.length(), xyz.size)) {
                val e = a.getJSONObject(i)
                val (x, y, z) = xyz[i]
                if (inPose) e.getJSONArray("pose").apply { put(0, x.toDouble()); put(1, y.toDouble()); put(2, z.toDouble()) }
                else e.put("x", x.toDouble()).put("y", y.toDouble()).put("z", z.toDouble())
            }
        }
        spots("pins", info.pins.map { Triple(it.x, it.y, it.z) }, false)
        spots("photos", info.photos.map { Triple(it.x, it.y, it.z) }, true)
        spots("markers", info.markers.map { Triple(it.x, it.y, it.z) }, true)
        o.put("fusedPoints", info.fusedPoints)
        File(dir, "scan.json").writeText(o.toString())
    }

    /** Whether to use the depth-fusion points, as the phone does. */
    private val fused get() = info.useFused && info.fusedPoints > 0 && File(dir, "points.fused.bin").exists()

    /** Whether the Outdoor fuzzy layer goes after the fused points (geo/Far.kt), as the phone does. */
    private val fuzzy get() = fused && info.farFill && File(dir, "points.fuzzy.bin").exists() && File(dir, "colors.fuzzy.bin").exists()

    /** A close-up scan's points from its photos (Video.placeScan), used in place of the phone's. */
    private val photo get() = File(dir, "points.photo.bin").exists()

    /** Few, scattered points (from photos) rather than a filled surface. */
    val sparse get() = info.video || photo

    fun points(): FloatArray {
        if (photo) return readFloats(File(dir, "points.photo.bin"))
        val pts = readFloats(File(dir, if (fused) "points.fused.bin" else "points.bin"))
        return if (fuzzy) pts + readFloats(File(dir, "points.fuzzy.bin")) else pts
    }

    fun colors(): IntArray? {
        if (photo) return readInts(File(dir, "colors.photo.bin"))
        val c = readInts(File(dir, if (fused) "colors.fused.bin" else "colors.bin")) ?: return null
        return if (fuzzy) c + (readInts(File(dir, "colors.fuzzy.bin")) ?: IntArray(0)) else c
    }

    /** The sky sphere picture (JPEG), when the scan has one and shows it. */
    fun sky(): ByteArray? = File(dir, "sky.jpg").takeIf { info.sky && it.exists() }?.readBytes()

    /** Keyframes whose pictures are in the zip. */
    fun keyframes(): List<KeyframeInfo> {
        val f = File(dir, "keyframes.json").takeIf { it.exists() } ?: return emptyList()
        val a = JSONArray(f.readText())
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            KeyframeInfo(
                o.getString("file"), o.getJSONArray("pose").toFloats(), o.getJSONArray("intrinsics").toFloats(),
                o.getInt("width"), o.getInt("height"), o.getLong("timestampNs"), o.getDouble("sharpness").toFloat(), o.optDouble("exposure", 0.0).toFloat(),
            )
        }.filter { File(dir, it.file).exists() }
    }

    /** A photo with its marks drawn on (photos/<id>.jpg, in zips from build 95 on). */
    fun photoFile(id: String): File? = File(dir, "photos/$id.jpg").takeIf { it.exists() }

    /** Splats trained on the phone, if the zip has them. */
    fun phoneSplats(): File? = File(dir, "splats.ply").takeIf { it.exists() }

    companion object {
        /** Unzips [zip] into [into], refusing entries that would land outside it. */
        fun unzip(zip: File, into: File): ScanFolder {
            val root = into.canonicalFile
            ZipInputStream(zip.inputStream().buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val out = File(root, e.name).canonicalFile
                    require(out.path.startsWith(root.path + File.separator)) { "bad entry in zip: ${e.name}" }
                    if (e.isDirectory) { out.mkdirs(); continue }
                    out.parentFile.mkdirs()
                    out.outputStream().use { z.copyTo(it) }
                }
            }
            require(File(root, "scan.json").exists()) { "not a Memap scan zip (no scan.json)" }
            return ScanFolder(root)
        }

        private fun readFloats(f: File): FloatArray {
            if (!f.exists()) return FloatArray(0)
            return DataInputStream(f.inputStream().buffered()).use { inp -> FloatArray(inp.readInt() * 3) { inp.readFloat() } }
        }

        private fun readInts(f: File): IntArray? = f.takeIf { it.exists() }?.let {
            DataInputStream(it.inputStream().buffered()).use { inp -> IntArray(inp.readInt()) { inp.readInt() } }
        }

        private fun JSONArray.toFloats() = FloatArray(length()) { getDouble(it).toFloat() }

        internal fun parseScan(o: JSONObject): ScanInfo {
            fun list(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
            return ScanInfo(
                name = o.optString("name", "Scan"),
                pins = list("pins").map {
                    Pin(
                        it.getDouble("x").toFloat(), it.getDouble("y").toFloat(), it.getDouble("z").toFloat(), it.getInt("color"),
                        if (it.has("inches")) it.getDouble("inches") else null, it.optString("note", ""),
                        it.optDouble("t", -1.0).toFloat(),
                    )
                },
                // A photo's spot is where the camera was (the pose's translation), as on the phone.
                photos = list("photos").map {
                    val p = it.getJSONArray("pose").toFloats()
                    Photo(it.getString("photoId"), p[0], p[1], p[2], it.optDouble("t", -1.0).toFloat())
                },
                markers = list("markers").map {
                    val p = it.getJSONArray("pose").toFloats()
                    Marker(it.getInt("number"), p[0], p[1], p[2], it.optDouble("t", -1.0).toFloat())
                },
                haze = o.optInt("haze", 0),
                flat = o.optBoolean("flat", false),
                fusedPoints = o.optInt("fusedPoints", -1),
                useFused = o.optBoolean("useFused", true),
                sightings = list("sightings").map {
                    Sighting(it.getInt("number"), it.optDouble("t", -1.0).toFloat(), it.getJSONArray("pose").toFloats())
                },
                clockStartNs = o.optLong("clockStartNs", 0L),
                farFill = o.optBoolean("farFill", true),
                sky = o.optBoolean("sky", true),
                video = o.optString("source") == "video",
            )
        }
    }
}
