package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.native.NativeHidReports.Kind
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.usb.HidLayout
import io.github.chronosauros.contour.session.Families
import kotlin.test.*

class AndroidHidLayoutTest {
    private val catalog = realCatalog()
    private fun parse(id: String, hex: String): HidLayout {
        val record = catalog.record(id)
        val hints = Families.hidHints(catalog.bind(id, ReleaseChannel.BETA))
        return HidLayout.parse(hex.hexToByteArray(), record, hints.collectionInputs)
    }

    @Test fun k13UsesFirstConfigurationAndUndefinedDesktopPage() {
        val first = "090200000000000000090403000003000000092100000001221200"
        val bytes = (first + first.replace("221200", "224000")).hexToByteArray()
        assertEquals(18, HidLayout.descriptorLength(bytes, 3, 0))
        assertFails { HidLayout.descriptorLength(bytes, 2, 0) }
        val layout = parse("fiio-k13-r2r", "05010900a10185077508952081029102c0")
        assertEquals(32, layout.capabilities.payloadSize(7, ReportKind.INPUT))
        assertEquals(32, layout.capabilities.payloadSize(7, ReportKind.OUTPUT))
        assertNull(layout.capabilities.payloadSize(7, ReportKind.FEATURE))
    }

    @Test fun airLinkOnlyAcceptsInputFromTheOutputCollection() {
        val descriptor = "0600ffa1018507750895109102850895208102850995408102c0a101850a8102c0"
        val layout = parse("fiio-air-link", descriptor)
        assertEquals(setOf(8, 9), layout.inputs)
        assertEquals(65, layout.input)
        assertNull(layout.capabilities.payloadSize(7, ReportKind.INPUT))
        assertFails { parse("fiio-ka15", descriptor) }
        assertFails { parse("fiio-air-link", "0600ffa1018507750895109102c0a10185088102c0") }
    }

    @Test fun controlMailboxesRequireTheirOwnPageKindAndExactSize() {
        val ds3 = "0683ffa10185017508953f9102b102c0"
        val gen1 = "050ca10185017508953d91028102c0"
        val feature = parse("fosi-audio-ds3", ds3)
        assertEquals(Kind.FEATURE, feature.control)
        assertEquals(20, feature.waitMs)
        assertEquals(63, feature.capabilities.payloadSize(1, ReportKind.FEATURE))
        // Only the C1 needs seconds for one write; everybody else keeps the short wait.
        assertEquals(listOf(1000, 15_000), listOf(feature.outputWaitMs, parse("fosi-audio-c1", ds3).outputWaitMs))
        for (cable in listOf("moondrop-dusk", "moondrop-may")) {
            val input = parse(cable, gen1)
            assertEquals(Kind.INPUT, input.control)
            assertTrue(input.capabilities.supportsGetInputReport)
            assertEquals(12, input.waitMs)
            assertFails { parse(cable, ds3) }
        }
        assertFails { parse("fosi-audio-ds3", ds3.replace("953f", "953e")) }
        assertFails { parse("fosi-audio-ds3", ds3.replace("b102", "8102")) }
    }

    @Test fun nativeFloorsAndWalkPlayRulesStayDistinct() {
        val kt = parse("jcally-pj3", "0600ffa101854b7508950a91028102c0")
        assertEquals(10, kt.capabilities.payloadSize(75, ReportKind.OUTPUT))
        assertFails { parse("jcally-pj3", "0600ffa101854b7508950991028102c0") }
        val fixed = HidLayout.walkPlay(75)
        assertTrue(fixed.capabilities.supportsUacClassRequest)
        assertEquals(64, fixed.output)
        fun hints(id: String) = Families.hidHints(catalog.bind(id, ReleaseChannel.BETA))
        assertTrue(hints("crinear-protocol-micro").fixedWalkPlay)
        assertFalse(hints("moondrop-echo-a").fixedWalkPlay)
        assertTrue(hints("crinear-protocol-max").strictInterrupt)
        assertTrue(hints("fiio-ka15").audioStream)
        assertTrue(hints("fiio-air-link").audioStream)
    }
}
