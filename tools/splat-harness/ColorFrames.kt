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
