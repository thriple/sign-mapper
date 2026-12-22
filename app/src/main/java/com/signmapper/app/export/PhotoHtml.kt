package com.signmapper.app.export

import java.util.Base64

/**
 * A marked photo as one self-contained web page (template in assets/photo/photo.html): the photo
 * with its marks drawn over it in the browser, so whoever opens it can zoom in and the labels keep
 * their size on screen and stay apart (the page lays them out like [LabelLayout]).
 */
object PhotoHtml {
    const val PLACEHOLDER = "/*MEMAP_PHOTO*/"

    /** One mark: shape LINE, BOX or TEXT in photo pixels, ARGB colours, label lines (text, size in units, wraps). */
    class Mark(
        val shape: String,
        val x1: Float, val y1: Float, val x2: Float, val y2: Float,
        val color: Int, val halo: Int,
        val lines: List<Triple<String, Float, Boolean>>,
    )

    fun build(template: String, title: String, jpeg: ByteArray, width: Int, height: Int, marks: List<Mark>): String {
        val sb = StringBuilder("const DATA = {")
        sb.append("\"title\":").append(str(title))
        sb.append(",\"width\":").append(width).append(",\"height\":").append(height)
        sb.append(",\"wrap\":7")
        sb.append(",\"marks\":[")
        marks.forEachIndexed { i, m ->
            if (i > 0) sb.append(',')
            sb.append("{\"shape\":").append(str(m.shape))
            sb.append(",\"x1\":").append(m.x1).append(",\"y1\":").append(m.y1)
            sb.append(",\"x2\":").append(m.x2).append(",\"y2\":").append(m.y2)
            sb.append(",\"color\":").append(str(hex(m.color))).append(",\"halo\":").append(str(hex(m.halo)))
            sb.append(",\"lines\":[")
            m.lines.forEachIndexed { j, (t, size, wrap) ->
                if (j > 0) sb.append(',')
                sb.append('[').append(str(t)).append(',').append(size).append(',').append(wrap).append(']')
            }
            sb.append("]}")
        }
        sb.append("],\"img\":\"data:image/jpeg;base64,").append(Base64.getEncoder().encodeToString(jpeg)).append("\"};")
        val i = template.indexOf(PLACEHOLDER)
        require(i >= 0) { "template has no $PLACEHOLDER" }
        val page = template.substring(0, i) + sb + template.substring(i + PLACEHOLDER.length)
        return page.replace("<title></title>", "<title>${title.replace("&", "&amp;").replace("<", "&lt;")}</title>")
    }

    private fun hex(c: Int) = "#%06x".format(c and 0xFFFFFF)

    /** A JSON string that can't end the page's script early. */
    private fun str(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '<' -> sb.append("\\u003c")
                '>' -> sb.append("\\u003e")
                '&' -> sb.append("\\u0026")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> if (ch < ' ') sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }
}
