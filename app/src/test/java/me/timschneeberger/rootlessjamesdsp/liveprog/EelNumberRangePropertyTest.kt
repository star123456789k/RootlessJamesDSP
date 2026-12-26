package me.timschneeberger.rootlessjamesdsp.liveprog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EelNumberRangePropertyTest {

    private val ashScriptHeader = """
        desc:ASH 7.1.4 Pure Reference 4-Bus Turbo PAE v5
        slider1:0.90<0.0,1.0,0.01>1. PAE Separation Strength
        slider2:3.0<-6.0,9.0,0.5>2. Ambient Bus Trim (dB)
        slider3:420<150,600,10>3. Bass Anchor Center (Hz)
        slider4:30<10,80,5>4. Coherence Smooth (ms)
        slider5:0.45<0.0,1.0,0.05>5. Vocal Guard (Quadratic)

        @init
        slider1 = 0.90;
        slider2 = 3.0;
        slider3 = 420;
        slider4 = 30;
        slider5 = 0.45;

        @sample
        spl0 = pL;
        spl1 = pR;
        spl2 = aL;
        spl3 = aR;
    """.trimIndent()

    @Test
    fun `parses all five ash 714 PAE sliders with expected types and steps`() {
        val lines = ashScriptHeader.lines()
        val p1 = EelNumberRangeProperty.parse(lines[1], ashScriptHeader) as? EelNumberRangeProperty<*>
        val p2 = EelNumberRangeProperty.parse(lines[2], ashScriptHeader) as? EelNumberRangeProperty<*>
        val p3 = EelNumberRangeProperty.parse(lines[3], ashScriptHeader) as? EelNumberRangeProperty<*>
        val p4 = EelNumberRangeProperty.parse(lines[4], ashScriptHeader) as? EelNumberRangeProperty<*>
        val p5 = EelNumberRangeProperty.parse(lines[5], ashScriptHeader) as? EelNumberRangeProperty<*>

        assertNotNull(p1)
        assertNotNull(p2)
        assertNotNull(p3)
        assertNotNull(p4)
        assertNotNull(p5)

        assertFalse(p1!!.handleAsInt())
        assertEquals(0.01f, p1.step.toFloat(), 1e-6f)
        assertEquals("0.90", p1.valueAsString())

        assertFalse(p2!!.handleAsInt())
        assertEquals(-6.0f, p2.minimum.toFloat(), 1e-6f)
        assertEquals(9.0f, p2.maximum.toFloat(), 1e-6f)
        assertEquals(0.5f, p2.step.toFloat(), 1e-6f)
        assertEquals("3.00", p2.valueAsString())

        assertTrue(p3!!.handleAsInt())
        assertEquals(150.0f, p3.minimum.toFloat(), 1e-6f)
        assertEquals(600.0f, p3.maximum.toFloat(), 1e-6f)
        assertEquals(10.0f, p3.step.toFloat(), 1e-6f)
        assertEquals("420", p3.valueAsString())

        assertTrue(p4!!.handleAsInt())
        assertEquals(10.0f, p4.minimum.toFloat(), 1e-6f)
        assertEquals(80.0f, p4.maximum.toFloat(), 1e-6f)
        assertEquals(5.0f, p4.step.toFloat(), 1e-6f)
        assertEquals("30", p4.valueAsString())

        assertFalse(p5!!.handleAsInt())
        assertEquals(0.05f, p5.step.toFloat(), 1e-6f)
        assertEquals("0.45", p5.valueAsString())
    }

    @Test
    fun `integer valueAsString rounds instead of truncating float drift`() {
        val prop = EelNumberRangeProperty(
            key = "slider3",
            description = "Bass Anchor Center (Hz)",
            default = 420f,
            value = 419.99997f,
            minimum = 150f,
            maximum = 600f,
            step = 10f,
        )
        assertTrue(prop.handleAsInt())
        assertEquals("420", prop.valueAsString())
    }

    @Test
    fun `default omitted step infers Float cleanly`() {
        val contents = "slider1 = 0.5;\n"
        val line = "slider1:0.5<0.0,1.0>Gain"
        val parsed = EelNumberRangeProperty.parse(line, contents) as? EelNumberRangeProperty<*>
        assertNotNull(parsed)
        assertTrue(parsed!!.step is Float)
        assertEquals(0.1f, parsed.step.toFloat(), 1e-6f)
    }

    @Test
    fun `hasAuxBusSymbols detects spl2 and spl3 without false positives`() {
        assertTrue(EelParser.hasAuxBusSymbols(ashScriptHeader))
        assertTrue(EelParser.hasAuxBusSymbols("spl2 = spl0;"))
        assertTrue(EelParser.hasAuxBusSymbols("spl3 = spl1;"))
        assertFalse(EelParser.hasAuxBusSymbols("spl0 = spl0; spl1 = spl1;"))
        assertFalse(EelParser.hasAuxBusSymbols("my_spl2_var = 1; spl20 = 2;"))
        assertFalse(EelParser.hasAuxBusSymbols(null))
    }
}
