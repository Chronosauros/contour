package io.github.chronosauros.contour.core

import kotlin.math.roundToInt
import kotlin.test.*

class PortableCodecTest {
    private val text = "Preamp: -3.0 dB\r\nFilter 1: ON PK Fc 105 Hz Gain 2.5 dB Q 0.70\r\n"
    private val profile = ApoText.parseImport(text).let {
        Profile("p", "EQ", bands = it.bands, preampDb = it.preampDb, createdAt = 12, updatedAt = 34)
    }

    @Test fun decimalAndApo() {
        assertEquals("105", Decimal.plain(105.0, 0))
        assertEquals("105.0", Decimal.key(105.0))
        assertEquals("-0.0", Decimal.key(-0.0))
        assertEquals("-1.25E-5", Decimal.key(-0.0000125))
        assertEquals("0.00000012", Decimal.plain(1.2e-7, 0))
        assertEquals("-1.01", Decimal.fixed(-1.005, 2))
        assertEquals("10.00", Decimal.fixed(9.995, 2))
        assertEquals(text, ApoText.fileText(profile, DacDsp(ShelfForm.Q)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hash("abc"))
        assertEquals("8a1dfad054e63ece4f20d5248bbdf4386a54fc20a36a9228a87b2283c93bda12", DeviceFit.contentKey(profile))
    }

    @Test fun backup() {
        val encoded = LibraryFile.encode(listOf(LibraryEntry(profile)), "web", 123L)
        val library = assertIs<LibraryRead.Library>(LibraryFile.decode(encoded))
        assertEquals(0, library.skipped)
        assertEquals(profile, library.entries.single().profile)
        assertEquals(LibrarySaved(profile.bands, -3.0), library.entries.single().saved)
        assertEquals("728edf91e097420171dca503ecf281e91cfdf6469f36a6702d4e353228a31b37", hash(encoded))
        assertTrue("\"freqHz\": 105.0" in encoded)
    }

    @Test fun response() {
        assertEquals(-3, Preamp.auto(profile.bands, DacDsp(ShelfForm.Q)))
        val bands = profile.bands + profile.bands.single().copy(id = "s", type = FilterType.HIGH_SHELF, freqHz = 4000.0)
        for (form in ShelfForm.entries) {
            val curve = Dsp.responseDb(bands, DacDsp(form))
            assertEquals(512, curve.size)
            val signature = hash(curve.joinToString(",") { (it * 100000).roundToInt().toString() })
            assertEquals(when (form) {
                ShelfForm.SLOPE -> "1019d69f8146248cc56078f95c67e95f5da6ffe0c2f5ab4a71dbea3efae27c17"
                ShelfForm.Q -> "96148cf2d49fad1f4fd1bf596615a795d49dcf811d0056e5fb8aae733576ce9e"
            }, signature)
        }
    }

    private fun hash(text: String) = sha256(text.encodeToByteArray())
}
