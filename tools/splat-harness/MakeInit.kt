// Writes init.ply for an unzipped scan export, using the app's SplatInit.
// Run through tools/splat-harness/build.gradle.kts: gradle -q run --args="<scan dir> [thickness] [opacity] [neighbours]"
import com.signmapper.app.splat.SplatInit
import java.io.DataInputStream
import java.io.File

fun main(args: Array<String>) {
    if (args[0] == "colors") return colorFrames(File(args[1]), File(args[2]))
    if (args[0] == "html") return htmlWithSplats(File(args[1]), File(args[2]), File(args[3]))
    if (args[0] == "crop") return cropSplats(File(args[1]), File(args[2]), File(args[3]))
    val dir = File(args[0])
    val points = DataInputStream(File(dir, "points.bin").inputStream().buffered()).use { s ->
        FloatArray(s.readInt() * 3) { s.readFloat() }
    }
    val colorFile = File(dir, "colors.bin")
    val colors = if (colorFile.exists()) DataInputStream(colorFile.inputStream().buffered()).use { s ->
        IntArray(s.readInt()) { s.readInt() }
    } else null
    val settings = SplatInit.Settings(
        thickness = args.getOrNull(1)?.toFloat() ?: 0.2f,
        opacity = args.getOrNull(2)?.toFloat() ?: 0.1f,
        neighbours = args.getOrNull(3)?.toInt() ?: 10,
        minSplats = args.getOrNull(4)?.toInt() ?: 0,
    )
    val t0 = System.nanoTime()
    val splats = SplatInit.build(points, colors, settings)
    File(dir, "init.ply").writeBytes(SplatInit.toPly(splats, settings.opacity))
    println("${splats.size} splats in ${(System.nanoTime() - t0) / 1_000_000} ms -> ${File(dir, "init.ply")}")
}
