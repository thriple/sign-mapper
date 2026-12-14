package com.signmapper.desktop

import com.signmapper.app.export.KeyframeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipInputStream

/** A pin, photo or marker spot from scan.json (metres, Y up). */
class Pin(val x: Float, val y: Float, val z: Float, val color: Int, val inches: Double?, val note: String)
class Photo(val id: String, val x: Float, val y: Float, val z: Float)
class Marker(val number: Int, val x: Float, val y: Float, val z: Float)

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
)

/** Reads an unzipped scan export ("Save raw scan data" on the phone). */
class ScanFolder(val dir: File) {
    val info: ScanInfo = parseScan(JSONObject(File(dir, "scan.json").readText()))

    /** Whether to use the depth-fusion points, as the phone does. */
    private val fused = info.useFused && info.fusedPoints > 0 && File(dir, "points.fused.bin").exists()

    fun points(): FloatArray = readFloats(File(dir, if (fused) "points.fused.bin" else "points.bin"))

    fun colors(): IntArray? = File(dir, if (fused) "colors.fused.bin" else "colors.bin").takeIf { it.exists() }?.let { f ->
        DataInputStream(f.inputStream().buffered()).use { inp -> IntArray(inp.readInt()) { inp.readInt() } }
    }

    /** Keyframes whose pictures are in the zip. */
    fun keyframes(): List<KeyframeInfo> {
        val f = File(dir, "keyframes.json").takeIf { it.exists() } ?: return emptyList()
        val a = JSONArray(f.readText())
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            KeyframeInfo(
                o.getString("file"), o.getJSONArray("pose").toFloats(), o.getJSONArray("intrinsics").toFloats(),
                o.getInt("width"), o.getInt("height"), o.getLong("timestampNs"), o.getDouble("sharpness").toFloat(),
            )
        }.filter { File(dir, it.file).exists() }
    }

    /** A photo with its marks drawn on (photos/<id>.jpg, in zips from build 94 on). */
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

        private fun JSONArray.toFloats() = FloatArray(length()) { getDouble(it).toFloat() }

        internal fun parseScan(o: JSONObject): ScanInfo {
            fun list(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
            return ScanInfo(
                name = o.optString("name", "Scan"),
                pins = list("pins").map {
                    Pin(
                        it.getDouble("x").toFloat(), it.getDouble("y").toFloat(), it.getDouble("z").toFloat(), it.getInt("color"),
                        if (it.has("inches")) it.getDouble("inches") else null, it.optString("note", ""),
                    )
                },
                // A photo's spot is where the camera was (the pose's translation), as on the phone.
                photos = list("photos").map {
                    val p = it.getJSONArray("pose").toFloats()
                    Photo(it.getString("photoId"), p[0], p[1], p[2])
                },
                markers = list("markers").map {
                    val p = it.getJSONArray("pose").toFloats()
                    Marker(it.getInt("number"), p[0], p[1], p[2])
                },
                haze = o.optInt("haze", 0),
                flat = o.optBoolean("flat", false),
                fusedPoints = o.optInt("fusedPoints", -1),
                useFused = o.optBoolean("useFused", true),
            )
        }
    }
}
