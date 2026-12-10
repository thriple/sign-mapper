package com.signmapper.app.measure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MeasureTest {

    private fun inches(s: String) = Measure.parseInches(s)

    private fun assertInches(expected: Double, s: String) {
        val v = inches(s)
        if (v == null) throw AssertionError("no measurement in \"$s\"")
        assertEquals("\"$s\"", expected, v, 0.0005)
    }

    @Test fun spokenWords() {
        assertInches(42.375, "forty two and three eighths")
        assertInches(42.375, "forty-two and three-eighths")
        assertInches(42.5, "forty two and a half")
        assertInches(0.375, "three eighths")
        assertInches(0.0625, "one sixteenth")
        assertInches(0.75, "three quarters of an inch")
        assertInches(0.5, "half an inch")
        assertInches(162.0, "one hundred sixty two")
        assertInches(12.0, "twelve")
        assertInches(30.25, "thirty and a quarter")
        assertInches(10.15625, "ten and five thirty seconds")
        assertInches(42.5, "forty two point five")
        assertInches(3.375, "three point three seven five")
    }

    @Test fun recognizerDigits() {
        assertInches(42.375, "42 and 3/8")
        assertInches(42.375, "42 3/8")
        assertInches(42.375, "42 and 3 8ths")
        assertInches(42.375, "42.375")
        assertInches(0.3125, "5/16")
        assertInches(0.3125, "5 16ths")
        assertInches(1200.0, "1,200")
        assertInches(17.75, "17 and 3 over 4")
    }

    @Test fun feetAndInches() {
        assertInches(76.5, "six foot four and a half")
        assertInches(76.5, "6 ft 4 1/2")
        assertInches(76.5, "6 feet 4 and a half inches")
        assertInches(66.0, "5'6\"")
        assertInches(66.0, "5’ 6”")
        assertInches(78.0, "six and a half feet")
        assertInches(120.0, "10 feet")
        assertInches(74.0, "6 feet and 2 inches")
    }

    @Test fun findsNumberInSentence() {
        assertInches(42.375, "it's 42 and 3/8")
        assertInches(20.0, "that one is twenty inches")
    }

    @Test fun noNumber() {
        assertNull(inches("hello there"))
        assertNull(inches("half wall"))
        assertNull(inches(""))
    }

    @Test fun alternatives() {
        val r = Measure.parseInches(listOf("for tea to", "forty two"))
        assertEquals("forty two", r!!.first)
        assertEquals(42.0, r.second, 0.0)
    }

    @Test fun formatting() {
        assertEquals("42.375\"", Measure.formatInches(42.375))
        assertEquals("76.5\"", Measure.formatInches(76.5))
        assertEquals("12\"", Measure.formatInches(12.0))
        assertEquals("0.333\"", Measure.formatInches(1.0 / 3))
        assertEquals("0.063\"", Measure.formatInches(0.0625))
        assertEquals("6' 4.5\"", Measure.formatFeetInches(76.5))
        assertEquals("10'", Measure.formatFeetInches(120.0))
        assertEquals("1'", Measure.formatFeetInches(12.0))
        assertNull(Measure.formatFeetInches(11.5))
        assertEquals("3' 6.375\"", Measure.formatFeetInches(42.375))
    }

    @Test fun notes() {
        assertEquals("20.5 in from bumper", Measure.convertNote("twenty and a half inches from bumper"))
        assertEquals("20 in from bumper", Measure.convertNote("20 inches from bumper"))
        assertEquals("162 in tall", Measure.convertNote("one hundred sixty two inches tall"))
        assertEquals("162in tall", Measure.convertNote("162in tall"))
        assertEquals("this one is 42.375 wide", Measure.convertNote("this one is 42 and 3/8 wide"))
        assertEquals("ceiling 120 in (10') up", Measure.convertNote("ceiling 10 feet up"))
        assertEquals("outlet 76.5 in (6' 4.5\") from floor", Measure.convertNote("outlet six foot four and a half from floor"))
        assertEquals("half wall, a third of the way", Measure.convertNote("half wall, a third of the way"))
        assertEquals("Window 2 of 3", Measure.convertNote("Window 2 of 3"))
        assertEquals("0.375 in gap", Measure.convertNote("three eighths inch gap"))
    }
}
