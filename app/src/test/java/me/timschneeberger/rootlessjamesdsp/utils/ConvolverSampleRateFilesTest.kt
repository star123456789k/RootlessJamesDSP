package me.timschneeberger.rootlessjamesdsp.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ConvolverSampleRateFilesTest {

    @Test
    fun `sample rates are formatted accurately in kilohertz`() {
        assertEquals("11.025", ConvolverSampleRateFiles.formatKilohertz(11_025))
        assertEquals("44.1", ConvolverSampleRateFiles.formatKilohertz(44_100))
        assertEquals("192", ConvolverSampleRateFiles.formatKilohertz(192_000))
        assertEquals("192", ConvolverSampleRateFiles.formatKilohertz(192_000))
    }

    @Test
    fun `assignments through 384 kHz are retained and higher rates are rejected`() {
        val encoded = ConvolverSampleRateFiles.encode(
            mapOf(
                192_000 to "Convolver/192.wav",
                384_000 to "Convolver/384.wav",
                768_000 to "Convolver/768.wav",
            )
        )

        assertEquals(
            mapOf(
                192_000 to "Convolver/192.wav",
                384_000 to "Convolver/384.wav",
            ),
            ConvolverSampleRateFiles.decode(encoded),
        )
        assertEquals(
            "Convolver/384.wav",
            ConvolverSampleRateFiles.resolve(
                encoded,
                384_000,
                "Convolver/default.wav",
            ),
        )
        assertEquals(
            "Convolver/default.wav",
            ConvolverSampleRateFiles.resolve(
                "{\"768000\":\"Convolver/768.wav\"}",
                768_000,
                "Convolver/default.wav",
            ),
        )
    }

    @Test
    fun `unassigned lower sample rate falls back to nearest higher rate before default`() {
        val encoded = ConvolverSampleRateFiles.encode(
            mapOf(96_000 to "Convolver/96.wav", 192_000 to "Convolver/192.wav")
        )

        val res48 = ConvolverSampleRateFiles.resolveDetailed(encoded, 48_000, "Convolver/default.wav")
        assertEquals("Convolver/96.wav", res48.file)
        assertEquals(false, res48.isNativeRate)
        assertEquals(96_000, res48.matchedRate)

        val res192 = ConvolverSampleRateFiles.resolveDetailed(encoded, 192_000, "Convolver/default.wav")
        assertEquals("Convolver/192.wav", res192.file)
        assertEquals(true, res192.isNativeRate)
        assertEquals(192_000, res192.matchedRate)

        val res384 = ConvolverSampleRateFiles.resolveDetailed(encoded, 384_000, "Convolver/default.wav")
        assertEquals("Convolver/default.wav", res384.file)
        assertEquals(false, res384.isNativeRate)
        assertEquals(null, res384.matchedRate)
    }

    @Test
    fun `assignments survive serialization`() {
        val assignments = mapOf(
            44_100 to "Convolver/room 44.wav",
            48_000 to "Convolver/room 48.wav",
            96_000 to "Convolver/room 96.wav",
        )

        assertEquals(
            assignments,
            ConvolverSampleRateFiles.decode(ConvolverSampleRateFiles.encode(assignments)),
        )
    }

    @Test
    fun `exact sample rate selects its assigned file`() {
        val encoded = ConvolverSampleRateFiles.encode(
            mapOf(44_100 to "Convolver/44.wav", 48_000 to "Convolver/48.wav")
        )

        assertEquals(
            "Convolver/44.wav",
            ConvolverSampleRateFiles.resolve(encoded, 44_100, "Convolver/default.wav"),
        )
        assertEquals(
            "Convolver/48.wav",
            ConvolverSampleRateFiles.resolve(encoded, 48_000, "Convolver/default.wav"),
        )
    }

    @Test
    fun `unassigned sample rate uses default file`() {
        val encoded = ConvolverSampleRateFiles.encode(
            mapOf(48_000 to "Convolver/48.wav")
        )

        assertEquals(
            "Convolver/default.wav",
            ConvolverSampleRateFiles.resolve(encoded, 96_000, "Convolver/default.wav"),
        )
    }
}
