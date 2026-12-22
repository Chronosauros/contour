package io.github.chronosauros.contour.core

import kotlin.test.*
import io.github.chronosauros.contour.core.UrlProfileCodec.Eq

class UrlProfileCodecTest {
    private val peak = Band("b0", FilterType.PEAK, 1000.0, -1.5, 0.707)

    @Test fun v1Vectors() {
        val ten = List(10) { i -> Band("b$i", FilterType.entries[i % 9], 100.0 * (i + 1), 0.0, 1.0, i != 3) }
        val vectors = listOf(
            Eq("Reference", -4.0, ShelfForm.SLOPE, ten) to
                "AQH_2AlSZWZlcmVuY2UKgABkAAAD6IEAyAAAA-iCASwAAAPoAwGQAAAD6IQB9AAAA-iFAlgAAAPohgK8AAAD6IcDIAAAA-iIA4QAAAPogAPoAAAD6A",
            Eq("低音🎧", null, ShelfForm.Q, listOf(peak)) to
                "AQIK5L2O6Z-z8J-OpwGAA-j_8QLD",
            Eq("", 12.0, ShelfForm.SLOPE, listOf(peak)) to
                "AQEAeAABgAPo__ECww",
            Eq("A", -30.0, ShelfForm.Q, listOf(peak)) to
                "AQP-1AFBAYAD6P_xAsM",
            Eq("B", 0.0, ShelfForm.SLOPE, listOf(peak)) to
                "AQEAAAFCAYAD6P_xAsM",
            Eq("C", -0.1, ShelfForm.Q, listOf(peak)) to
                "AQP__wFDAYAD6P_xAsM",
            Eq("D", 0.1, ShelfForm.SLOPE, listOf(peak)) to
                "AQEAAQFEAYAD6P_xAsM",
            Eq("E", 3.0, ShelfForm.Q, listOf(peak)) to
                "AQMAHgFFAYAD6P_xAsM",
            Eq("F", -1.1, ShelfForm.SLOPE, listOf(peak)) to
                "AQH_9QFGAYAD6P_xAsM",
            Eq("G", null, ShelfForm.Q, listOf(peak.copy(freqHz = 1.0, gainDb = -60.0, q = 0.001))) to
                "AQIBRwGAAAH9qAAB",
            Eq("H", null, ShelfForm.SLOPE, listOf(peak.copy(freqHz = 24000.0, gainDb = 60.0, q = 60.0))) to
                "AQABSAGAXcACWOpg",
        )
        for ((eq, text) in vectors) {
            val part = "#eq1.$text"
            assertEquals(SoundbloomsLinks.PROFILE + part, UrlProfileCodec.encode(eq))
            for (prefix in listOf("", "contour://p", SoundbloomsLinks.PROFILE))
                assertEquals(eq, UrlProfileCodec.decode(prefix + part))
        }
    }

    @Test fun rejectsMalformedBinaryAndNonCanonicalBase64() {
        val invalid = listOf(
            "AgAAAYAD6P_xAsM",
            "AQgAAYAD6P_xAsM",
            "AQAAAYAD6P_xAg",
            "AQAAAYAD6P_xAsMA",
            "AQAAQYAD6P_xAsM",
            "AQAAAY8D6P_xAsM",
            "AQAAAYAAAP_xAsM",
            "AQAAAYAD6H__AsM",
            "AQAAAYAD6P_xAAA",
            "AQAB_wGAA-j_8QLD",
            "AQAxYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYQGAA-gAAALD",
            "AQEAeQABgAPoAAACww",
            "AA!", "AA=", "AB", "A", "",
        )
        for (text in invalid) assertNull(UrlProfileCodec.decode("#eq1.$text"))
        val eq = Eq("a\u0000b" + "🎧".repeat(49), null, ShelfForm.Q, listOf(peak))
        val link = assertNotNull(UrlProfileCodec.encode(eq))
        assertEquals("ab" + "🎧".repeat(46), UrlProfileCodec.decode(link)?.name)
        assertNull(UrlProfileCodec.decode("https://example.test/#" + link.substringAfter('#')))
        for (x in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertNull(UrlProfileCodec.encode(eq.copy(preampDb = x)))
            assertNull(UrlProfileCodec.encode(eq.copy(bands = listOf(peak.copy(q = x)))))
        }
        assertNull(UrlProfileCodec.encode(eq.copy(bands = List(65) { peak })))
    }

    @Test fun sourceMarkerPrecedesFragment() {
        with(SoundbloomsLinks) {
            assertEquals("https://soundblooms.com/dacs/test?ref=contour-app", dac("test", "contour-app"))
            assertEquals(HOME, withRef(HOME, ""))
            assertEquals("$HOME?ref=contour-app", withRef(HOME, "contour-app"))
            assertEquals("$PROFILE?a=1&ref=x%20y#eq1.X", withRef("$PROFILE?a=1#eq1.X", "x y"))
        }
    }
}
