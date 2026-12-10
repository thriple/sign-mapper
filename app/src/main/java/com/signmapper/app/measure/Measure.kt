package com.signmapper.app.measure

import java.util.Locale
import kotlin.math.roundToLong

/**
 * Turns spoken or typed measurements ("forty two and three eighths", "6 ft 4 1/2",
 * "5'6\"", "3 8ths") into inches, and formats inches for labels.
 */
object Measure {

    // ---------- formatting ----------

    /** Up to 3 decimals, trailing zeros dropped: 42.375, 76.5, 12. */
    fun formatNumber(v: Double): String {
        val thousandths = (v * 1000).roundToLong()
        val whole = thousandths / 1000
        val frac = Math.abs(thousandths % 1000)
        if (frac == 0L) return whole.toString()
        return (String.format(Locale.US, "%d.%03d", whole, frac)).trimEnd('0')
    }

    /** Main label: 76.5" */
    fun formatInches(v: Double): String = formatNumber(v) + "\""

    /** Secondary label: 6' 4.5" (or 10'), null below one foot. */
    fun formatFeetInches(v: Double): String? {
        val thousandths = (v * 1000).roundToLong()
        if (thousandths < 12_000) return null
        val feet = thousandths / 12_000
        val rest = thousandths - feet * 12_000
        return if (rest == 0L) "$feet'" else "$feet' ${formatNumber(rest / 1000.0)}\""
    }

    /** Box label: 24" x 12" */
    fun formatDims(w: Double, h: Double): String = formatInches(w) + " x " + formatInches(h)

    /** Box secondary label: 2' x 1', or null when both sides are under a foot. */
    fun formatDimsFeet(w: Double, h: Double): String? {
        if (formatFeetInches(w) == null && formatFeetInches(h) == null) return null
        return (formatFeetInches(w) ?: formatInches(w)) + " x " + (formatFeetInches(h) ?: formatInches(h))
    }

    // ---------- parsing ----------

    /**
     * The measurement in [text], in inches; no unit means inches. Prefers one with a unit or
     * fraction ("that one is twenty inches" is 20, not 1), else the first number.
     */
    fun parseInches(text: String): Double? {
        val toks = tokenize(text)
        val p = Parser(toks)
        var plain: Double? = null
        for (i in toks.indices) {
            val q = p.quantity(i) ?: continue
            if (q.worthConverting) return q.inches
            if (plain == null) plain = q.inches
        }
        return plain
    }

    /** First alternative (speech results come best-first) that holds a measurement. */
    fun parseInches(alternatives: List<String>): Pair<String, Double>? {
        for (a in alternatives) parseInches(a)?.let { return a to it }
        return null
    }

    /**
     * Width and optional height for a box: "24 by 12 inches", "24 x 12", "2 by 3 feet".
     * A unit on the second number alone applies to both. Without "by"/"x", acts like [parseInches].
     */
    fun parseDims(text: String): Pair<Double, Double?>? {
        val toks = tokenize(text)
        val p = Parser(toks)
        for (i in toks.indices) {
            val a = p.quantity(i) ?: continue
            if (!p.word(a.end, "by", "x", "times")) continue
            val b = p.quantity(a.end + 1) ?: continue
            val w = if (a.unit == null && b.unit == Unit.FEET) a.inches * 12 else a.inches
            return w to b.inches
        }
        return parseInches(text)?.let { it to null }
    }

    /** Prefers the first alternative with two dimensions, else the first with one. */
    fun parseDims(alternatives: List<String>): Pair<String, Pair<Double, Double?>>? {
        for (a in alternatives) parseDims(a)?.takeIf { it.second != null }?.let { return a to it }
        for (a in alternatives) parseDims(a)?.let { return a to it }
        return null
    }

    /**
     * Rewrites spoken numbers in a note as decimals: "twenty and a half inches from bumper"
     * becomes "20.5 in from bumper"; feet become inches with feet in brackets.
     * Single number words with no unit or fraction ("this one") are left alone.
     */
    fun convertNote(text: String): String {
        val toks = tokenize(text)
        val out = StringBuilder()
        var last = 0
        var i = 0
        while (i < toks.size) {
            val q = Parser(toks).quantity(i)
            if (q != null && q.worthConverting) {
                out.append(text, last, toks[i].start)
                out.append(formatNumber(q.inches))
                if (q.unit != null) out.append(" in")
                if (q.unit == Unit.FEET) formatFeetInches(q.inches)?.let { out.append(" ($it)") }
                last = toks[q.end - 1].end
                i = q.end
            } else i++
        }
        out.append(text, last, text.length)
        return out.toString()
    }

    // ---------- tokens ----------

    internal enum class Kind { NUM, FRAC, ORDINAL, WORD, FEET_MARK, INCH_MARK }

    internal class Tok(
        val kind: Kind,
        val text: String,       // lower-case word, or digits
        val value: Double,      // NUM value, FRAC value, ORDINAL denominator
        val start: Int,
        val end: Int,
        val breakBefore: Boolean, // punctuation (not just spaces) since the previous token
    )

    private val tokenRegex = Regex(
        "(thirty[\\s-]+seconds?)" +                       // 1: 32nds in words
            "|(\\d+)\\s*/\\s*(\\d+)" +                     // 2,3: 3/8
            "|(\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d*\\.\\d+|\\d+)((?:st|nd|rd|th)s?\\b)?" + // 4: number, 5: ordinal suffix
            "|([a-z]+)" +                                  // 6: word
            "|(['’′])" +                         // 7: feet mark
            "|([\"”“″])" +                   // 8: inch mark
            "|(×)",                                   // 9: multiplication sign, read as "x"
        RegexOption.IGNORE_CASE,
    )

    internal fun tokenize(text: String): List<Tok> {
        val toks = ArrayList<Tok>()
        var prevEnd = 0
        for (m in tokenRegex.findAll(text)) {
            val gap = text.substring(prevEnd, m.range.first)
            val brk = toks.isNotEmpty() && gap.any { !it.isWhitespace() && it != '-' }
            val s = m.range.first
            val e = m.range.last + 1
            val g = m.groups
            val t = when {
                g[1] != null -> Tok(Kind.ORDINAL, "thirtyseconds", 32.0, s, e, brk)
                g[2] != null -> {
                    val den = g[3]!!.value.toDouble()
                    if (den == 0.0) null else Tok(Kind.FRAC, m.value, g[2]!!.value.toDouble() / den, s, e, brk)
                }
                g[4] != null -> {
                    val n = g[4]!!.value.replace(",", "").toDouble()
                    if (g[5] != null) Tok(Kind.ORDINAL, m.value.lowercase(), n, s, e, brk)
                    else Tok(Kind.NUM, g[4]!!.value, n, s, e, brk)
                }
                g[6] != null -> Tok(Kind.WORD, m.value.lowercase(), 0.0, s, e, brk)
                g[7] != null -> Tok(Kind.FEET_MARK, "'", 0.0, s, e, brk)
                g[9] != null -> Tok(Kind.WORD, "x", 0.0, s, e, brk)
                else -> Tok(Kind.INCH_MARK, "\"", 0.0, s, e, brk)
            }
            if (t != null) toks.add(t)
            prevEnd = e
        }
        return toks
    }

    // ---------- grammar ----------

    internal enum class Unit { FEET, INCHES }

    internal class Quantity(
        val inches: Double,
        val unit: Unit?,
        val end: Int,                 // token index after the quantity
        val worthConverting: Boolean, // for notes
    )

    private class Amount(
        val value: Double,
        val end: Int,
        val fancy: Boolean,       // fraction, decimal point or several number words
        val aNumerator: Boolean,  // "a half" with no whole number: only a measurement if a unit follows
        val bareDenominator: Boolean, // "half" alone: same rule
    )

    private val ones = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6,
        "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
        "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17,
        "eighteen" to 18, "nineteen" to 19,
    )
    private val tens = mapOf(
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fourty" to 40, "fifty" to 50,
        "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
    )
    private val denomWords = mapOf(
        "half" to 2, "halves" to 2, "third" to 3, "thirds" to 3, "quarter" to 4, "quarters" to 4,
        "fourth" to 4, "fourths" to 4, "eighth" to 8, "eighths" to 8, "sixteenth" to 16,
        "sixteenths" to 16, "thirtyseconds" to 32,
    )
    private val digitWords = mapOf(
        "zero" to 0, "oh" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
    )
    private val feetWords = setOf("foot", "feet", "ft")
    private val inchWords = setOf("inch", "inches", "inchs")

    private class Parser(val t: List<Tok>) {

        fun at(i: Int): Tok? = t.getOrNull(i)

        /** Token i, if it is not separated from token i-1 by punctuation. */
        fun next(i: Int): Tok? = at(i)?.takeIf { !it.breakBefore }

        fun word(i: Int, vararg w: String): Boolean = next(i)?.let { it.kind == Kind.WORD && it.text in w } == true

        fun denominator(i: Int): Int? {
            val k = next(i) ?: return null
            return when (k.kind) {
                Kind.WORD -> denomWords[k.text]
                Kind.ORDINAL -> k.value.toInt().takeIf { it in setOf(3, 4, 8, 16, 32, 64) }
                else -> null
            }
        }

        /** A whole number: digits, or number words like "one hundred sixty two". Returns value, end, wordCount. */
        fun whole(i: Int, first: Boolean): Triple<Double, Int, Int>? {
            val k = (if (first) at(i) else next(i)) ?: return null
            if (k.kind == Kind.NUM) return Triple(k.value, i + 1, 0)
            if (k.kind != Kind.WORD) return null
            var total = 0
            var current = 0
            var j = i
            var count = 0
            var afterTens = false
            while (true) {
                val w = (if (j == i) k else next(j))?.takeIf { it.kind == Kind.WORD }?.text ?: break
                val chunkEmpty = current % 100 == 0
                when {
                    w in tens && chunkEmpty -> { current += tens.getValue(w); afterTens = true }
                    w in ones && (chunkEmpty || (afterTens && ones.getValue(w) in 1..9)) -> {
                        current += ones.getValue(w); afterTens = false
                    }
                    w == "hundred" && current in 1..99 -> { current *= 100; afterTens = false }
                    w == "thousand" && total + current > 0 -> { total = (total + current) * 1000; current = 0; afterTens = false }
                    else -> break
                }
                j++
                count++
            }
            if (count == 0) return null
            return Triple((total + current).toDouble(), j, count)
        }

        /** "3/8", "three eighths", "3 8ths", "3 over 8", "a half". */
        fun fraction(i: Int): Amount? {
            val k = next(i) ?: return null
            if (k.kind == Kind.FRAC) return Amount(k.value, i + 1, true, false, false)
            if (k.kind == Kind.WORD && (k.text == "a" || k.text == "an")) {
                val d = denominator(i + 1) ?: return null
                return Amount(1.0 / d, i + 2, true, true, false)
            }
            val w = whole(i, first = false) ?: return null
            denominator(w.second)?.let { return Amount(w.first / it, w.second + 1, true, false, false) }
            if (word(w.second, "over")) {
                val d = whole(w.second + 1, first = false)
                if (d != null && d.first > 0) return Amount(w.first / d.first, d.second, true, false, false)
            }
            return null
        }

        fun amount(i: Int, first: Boolean): Amount? {
            val k = (if (first) at(i) else next(i)) ?: return null
            if (k.kind == Kind.FRAC) return Amount(k.value, i + 1, true, false, false)
            // "half an inch", "quarter inch"
            if (k.kind == Kind.WORD && k.text in setOf("half", "quarter")) {
                return Amount(1.0 / denomWords.getValue(k.text), i + 1, true, false, true)
            }
            if (k.kind == Kind.WORD && (k.text == "a" || k.text == "an")) {
                val d = denominator(i + 1) ?: return null
                return Amount(1.0 / d, i + 2, true, true, false)
            }
            val w = whole(i, first) ?: return null
            var value = w.first
            var end = w.second
            var fancy = w.third > 1
            // "three eighths" / "3 8ths" / "3 over 8": the whole number was a numerator
            denominator(end)?.let { return Amount(value / it, end + 1, true, false, false) }
            if (word(end, "over")) {
                val d = whole(end + 1, first = false)
                if (d != null && d.first > 0) return Amount(value / d.first, d.second, true, false, false)
            }
            if (word(end, "point")) {
                val n = next(end + 1)
                if (n != null && n.kind == Kind.NUM && n.text.all { it.isDigit() }) {
                    value += ("0." + n.text).toDouble(); end += 2; fancy = true
                } else {
                    val digits = StringBuilder()
                    var j = end + 1
                    while (true) {
                        val dw = next(j)?.takeIf { it.kind == Kind.WORD }?.text?.let { digitWords[it] } ?: break
                        digits.append(dw); j++
                    }
                    if (digits.isNotEmpty()) { value += ("0.$digits").toDouble(); end = j; fancy = true }
                }
            } else {
                // "42 and 3/8", "42 and a half", "42 3/8", "42 three eighths"
                val f = if (word(end, "and")) fraction(end + 1) else fraction(end)
                if (f != null) { value += f.value; end = f.end; fancy = true }
            }
            return Amount(value, end, fancy, false, false)
        }

        fun unit(i: Int): Pair<Unit, Int>? {
            var j = i
            // "half an inch", "a quarter of an inch"
            if (word(j, "of")) j++
            if (word(j, "a", "an")) j++
            val k = next(j) ?: return null
            return when {
                k.kind == Kind.FEET_MARK -> Unit.FEET to j + 1
                k.kind == Kind.INCH_MARK -> Unit.INCHES to j + 1
                k.kind == Kind.WORD && k.text in feetWords -> Unit.FEET to j + 1
                k.kind == Kind.WORD && k.text in inchWords -> Unit.INCHES to j + 1
                else -> null
            }
        }

        fun quantity(i: Int): Quantity? {
            val a = amount(i, first = true) ?: return null
            val u = unit(a.end)
            if (u == null && (a.aNumerator || a.bareDenominator)) return null
            if (u == null) {
                return Quantity(a.value, null, a.end, a.fancy)
            }
            if (u.first == Unit.INCHES) return Quantity(a.value, Unit.INCHES, u.second, true)
            // Feet, maybe followed by inches: "6 foot 4 and a half", "5'6\"", "6 feet and 2 inches"
            var j = u.second
            val b = amount(j, first = false) ?: (if (word(j, "and")) amount(j + 1, first = false) else null)
            if (b != null && !b.aNumerator) {
                val bu = unit(b.end)
                if (bu == null || bu.first == Unit.INCHES) {
                    j = bu?.second ?: b.end
                    return Quantity(a.value * 12 + b.value, Unit.FEET, j, true)
                }
            }
            return Quantity(a.value * 12, Unit.FEET, j, true)
        }
    }
}
