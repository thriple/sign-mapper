// Writes colour-matched copies of a scan export's keyframes (ColorMatch) into <out>/keyframes, for training tests.
// gradle -q run --args="colors <scan dir> <out dir>"
import com.signmapper.app.splat.ColorMatch
import java.awt.image.BufferedImage
import java.io.DataInputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

fun colorFrames(dir: File, out: File) {
    val points = DataInputStream(File(dir, "points.bin").inputStream().buffered()).use { s -> FloatArray(s.readInt() * 3) { s.readFloat() } }
    val colors = DataInputStream(File(dir, "colors.bin").inputStream().buffered()).use { s -> IntArray(s.readInt()) { s.readInt() } }
    val text = File(dir, "keyframes.json").readText()
    val rec = Regex("\"file\":\"([^\"]+)\",\"pose\":\\[([^\\]]+)\\],\"intrinsics\":\\[([^\\]]+)\\],\"width\":(\\d+),\"height\":(\\d+)")
    val frames = rec.findAll(text).map { m ->
        val f = m.groupValues
        listOf(f[1].replace("\\/", "/"), f[2], f[3], f[4], f[5])
    }.toList()
    val t0 = System.nanoTime()
    val imgs = frames.map { ImageIO.read(File(dir, it[0])) }
    val raw = frames.mapIndexed { i, f ->
        val img = imgs[i]
        val w = img.width; val h = img.height
        ColorMatch.frameGains(points, colors, f[1].split(",").map { it.toFloat() }.toFloatArray(),
            f[2].split(",").map { it.toFloat() }.toFloatArray(), w, h, img.getRGB(0, 0, w, h, null, 0, w))
    }
    val gains = ColorMatch.normalise(raw)
    println("gains in ${(System.nanoTime() - t0) / 1_000_000} ms (incl. decode); missing ${raw.count { it == null }}")
    File(out, "keyframes").mkdirs()
    val writer = ImageIO.getImageWritersByFormatName("jpg").next()
    frames.forEachIndexed { i, f ->
        val g = gains[i]
        val img = imgs[i]
        val o = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val p = img.getRGB(x, y)
            val r = (((p shr 16) and 255) * g[0]).toInt().coerceAtMost(255)
            val gg = (((p shr 8) and 255) * g[1]).toInt().coerceAtMost(255)
            val b = ((p and 255) * g[2]).toInt().coerceAtMost(255)
            o.setRGB(x, y, (r shl 16) or (gg shl 8) or b)
        }
        val param = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.92f }
        ImageIO.createImageOutputStream(File(out, f[0])).use { s -> writer.output = s; writer.write(null, IIOImage(o, null, null), param) }
        println("%s  r %.3f g %.3f b %.3f".format(f[0], g[0], g[1], g[2]))
    }
}

/** Crops a trained splats.ply to the trimmed points' region (as the viewer does) and reports the counts. */
fun cropSplats(dir: File, ply: File, out: File) {
    val points = DataInputStream(File(dir, "points.bin").inputStream().buffered()).use { s -> FloatArray(s.readInt() * 3) { s.readFloat() } }
    val keep = com.signmapper.app.geo.Trim.keep(points)
    val region = com.signmapper.app.geo.Trim.region(points, keep, margin = (System.getenv("MARGIN") ?: "1").toInt())
    val cloud = com.signmapper.app.splat.SplatCloud.parse(ply.readBytes())
    val cropped = cloud.filter(region::contains)
    println("points kept ${keep.count { it }} of ${keep.size}; splats kept ${cropped.count} of ${cloud.count}")
    // Write the kept splats back as a PLY with the same header, for viewing.
    val bytes = ply.readBytes()
    val end = String(bytes, 0, 8000, Charsets.ISO_8859_1).indexOf("end_header\n") + 11
    val header = String(bytes, 0, end, Charsets.ISO_8859_1)
    val stride = header.lines().count { it.startsWith("property") } * 4
    val n = Regex("element vertex (\\d+)").find(header)!!.groupValues[1].toInt()
    val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    val o = java.io.ByteArrayOutputStream()
    var kept = 0
    val body = java.io.ByteArrayOutputStream()
    for (i in 0 until n) {
        val at = end + i * stride
        if (region.contains(bb.getFloat(at), bb.getFloat(at + 4), bb.getFloat(at + 8))) { body.write(bytes, at, stride); kept++ }
    }
    o.write(header.replace("element vertex $n", "element vertex $kept").toByteArray(Charsets.ISO_8859_1))
    body.writeTo(o)
    out.writeBytes(o.toByteArray())
}

/** Writes the shared 3D page for an unzipped scan with its splats, as the app does (Trimmed on). */
fun htmlWithSplats(dir: File, ply: File, out: File) {
    val assets = File("../../app/src/main/assets")
    val points = DataInputStream(File(dir, "points.bin").inputStream().buffered()).use { s -> FloatArray(s.readInt() * 3) { s.readFloat() } }
    val colors = DataInputStream(File(dir, "colors.bin").inputStream().buffered()).use { s -> IntArray(s.readInt()) { s.readInt() } }
    val keep = com.signmapper.app.geo.Trim.keep(points)
    val region = com.signmapper.app.geo.Trim.region(points, keep, margin = 0)
    val kept = keep.indices.filter { keep[it] }
    val pts = FloatArray(kept.size * 3) { points[kept[it / 3] * 3 + it % 3] }
    val cols = IntArray(kept.size) { colors[kept[it]] }
    val packed = com.signmapper.app.splat.SplatPack.pack(ply.readBytes(), region::contains)
    val html = com.signmapper.app.export.HtmlExport.build(
        File(assets, "viewer/viewer.html").readText(), dir.name, pts, cols, emptyList(), emptyList(), emptyList(), 0f,
        packed, File(assets, "splat/splat.vert").readText(), File(assets, "splat/splat.frag").readText(),
    )
    out.writeText(html)
    println("splats ${packed.count} (${packed.data.size / 1024} KB packed), page ${out.length() / 1024} KB")
}
