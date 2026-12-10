package com.signmapper.app.export

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlExportTest {
    @Test
    fun fillsTemplateAndEscapesText() {
        val html = HtmlExport.build(
            "<script>${HtmlExport.PLACEHOLDER}</script>",
            "Office </script> \"A\"",
            floatArrayOf(0f, 0f, 0f, 1f, 2f, 3f),
            intArrayOf(0xFFFF0000.toInt(), 0),
            listOf(ExportPin(1f, 1f, 1f, "24 in <sink>", 0xFF00FF00.toInt())),
            listOf(ExportMarker(3, 0f, 1f, 0f)),
            listOf(ExportPhoto(0f, 1f, 0f, byteArrayOf(1, 2, 3))),
        )
        assertFalse(html.contains(HtmlExport.PLACEHOLDER))
        assertTrue(html.contains("\"n\":2"))
        // Only the template's own closing tag; text can't end the script early.
        assertTrue(html.indexOf("</script>") == html.lastIndexOf("</script>"))
        assertTrue(html.contains("\\\"A\\\""))
        assertTrue(html.contains("data:image/jpeg;base64,AQID"))
    }
}
