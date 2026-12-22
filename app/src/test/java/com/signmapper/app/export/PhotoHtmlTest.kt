package com.signmapper.app.export

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoHtmlTest {
    @Test
    fun fillsTemplateAndEscapesText() {
        val html = PhotoHtml.build(
            "<html><title></title><script>${PhotoHtml.PLACEHOLDER}</script></html>",
            "Truck <side>",
            byteArrayOf(1, 2, 3), 4000, 3000,
            listOf(PhotoHtml.Mark("LINE", 1f, 2f, 3f, 4f, 0xFFFFEB3B.toInt(), 0xFF000000.toInt(),
                listOf(Triple("35\"", 34f, false), Triple("Front </script> to door", 23.8f, true)))),
        )
        assertFalse(html.contains(PhotoHtml.PLACEHOLDER))
        assertTrue(html.indexOf("</script>") == html.lastIndexOf("</script>"))
        assertTrue(html.contains("<title>Truck &lt;side></title>"))
        assertTrue(html.contains("\"color\":\"#ffeb3b\""))
        assertTrue(html.contains("[\"35\\\"\",34.0,false]"))
        assertTrue(html.contains("data:image/jpeg;base64,AQID"))
        assertTrue(html.contains("\"width\":4000,\"height\":3000"))
    }
}
