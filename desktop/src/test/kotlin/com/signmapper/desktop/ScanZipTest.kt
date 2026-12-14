package com.signmapper.desktop

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ScanZipTest {
    private fun zipOf(vararg entries: Pair<String, String>): File {
        val f = Files.createTempFile("scan", ".zip").toFile()
        ZipOutputStream(f.outputStream()).use { z ->
            for ((name, text) in entries) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() }
        }
        return f
    }

    @Test
    fun refusesEntriesOutsideTheFolder() {
        val zip = zipOf("scan.json" to "{}", "../evil.txt" to "x")
        val into = Files.createTempDirectory("unzip").toFile()
        assertThrows(IllegalArgumentException::class.java) { ScanFolder.unzip(zip, into) }
    }

    @Test
    fun refusesZipsWithoutScanJson() {
        val into = Files.createTempDirectory("unzip").toFile()
        assertThrows(IllegalArgumentException::class.java) { ScanFolder.unzip(zipOf("a.txt" to "x"), into) }
    }

    @Test
    fun readsSpotsAndSettings() {
        val s = ScanFolder.parseScan(JSONObject("""
            {"id":"a","name":"Hall","created":1,"haze":3,"flat":true,
             "pins":[{"id":"p","x":1,"y":2,"z":3,"color":-1,"inches":12.5,"note":"door"}],
             "photos":[{"photoId":"ph","pose":[4,5,6,0,0,0,1],"intrinsics":[1,1,1,1,1,1],"rotation":0}],
             "markers":[{"number":9,"pose":[7,8,9,0,0,0,1]}]}
        """))
        assertEquals("Hall", s.name)
        assertEquals(3, s.haze)
        assertEquals(true, s.flat)
        assertEquals(true, s.useFused) // default, as on the phone
        assertEquals(12.5, s.pins[0].inches!!, 0.0)
        assertEquals(5f, s.photos[0].y)
        assertEquals(9, s.markers[0].number)
        assertEquals(9f, s.markers[0].z)
    }

    @Test
    fun safeNameKeepsReadableCharacters() {
        assertEquals("Scan 11 · Dec 14, 8-39 AM", Pipeline.safeName("Scan 11 · Dec 14, 8:39 AM"))
        assertEquals("Scan", Pipeline.safeName("..."))
    }
}
