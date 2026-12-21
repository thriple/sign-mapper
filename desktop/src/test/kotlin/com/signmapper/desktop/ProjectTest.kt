package com.signmapper.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProjectTest {
    @Test
    fun runsRoundTrip() {
        val dir = Files.createTempDirectory("proj").toFile()
        Pipeline.Project(1_000_000, listOf(Pipeline.Project.Run("good", 15_000, 540f, 600_000), Pipeline.Project.Run("more", 10_000, 360f, 820_000))).write(dir)
        val p = Pipeline.Project.read(dir)!!
        assertEquals(25_000, p.steps)
        assertEquals(900f, p.seconds, 0.01f)
        assertEquals(1_000_000, p.maxSplats)
        assertEquals("more", p.runs[1].kind)
    }

    @Test
    fun projectKeepsKeyframeDepthButLeavesOutRawCopies() {
        val work = Files.createTempDirectory("work").toFile()
        for (name in listOf("scan.json", "keyframes.json", "keyframes.raw.json", "points.full.bin", "keyframes/k1.jpg", "keyframes/k1.depth",
            "depth/frames.bin", "splat/frames/k1.jpg", "splat/splats.ply", "transforms.json", "memap-splat-train", "splats.ply")) {
            File(work, name).apply { parentFile.mkdirs(); writeText("x") }
        }
        val dir = Files.createTempDirectory("keep").toFile()
        Pipeline.keepProject(work, dir)
        for (kept in listOf("scan.json", "keyframes.json", "keyframes/k1.jpg", "keyframes/k1.depth", "splat/frames/k1.jpg", "transforms.json")) assertTrue(kept, File(dir, kept).exists())
        for (left in listOf("keyframes.raw.json", "points.full.bin", "depth/frames.bin", "splat/splats.ply", "memap-splat-train", "splats.ply")) assertFalse(left, File(dir, left).exists())
    }
}
