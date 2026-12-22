package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.platform.realCatalog
import io.github.chronosauros.contour.session.DeviceEditors
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.core.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ImporterTest {
    private val editors = DeviceEditors(realCatalog(), ReleaseChannel.RELEASE)
    @Test fun lastWalkPlayDeviceDoesNotRewriteSource() {
        val bands = List(12) { Band("b$it", FilterType.PEAK, 300.25 + it, -12.75, 0.671) } +
            Band("off", FilterType.NOTCH, 15.0, -0.75, 12.0, enabled = false)
        val source = ImportedEq(bands, -3.25)
        for (device in listOf(editors["crinear-protocol-micro"], editors["trn-black-pearl"], editors["moondrop-echo-a"]))
            assertEquals(source, Importer.fit(source, device).first)
    }

    @Test fun fileLimitGivesPriorityToActiveBands() {
        val silent = Band("off", FilterType.PEAK, 250.0, 1.0, 1.0, enabled = false)
        val active = silent.copy(id = "last", enabled = true)
        val source = ImportedEq(List(LibraryFile.MAX_BANDS) { silent.copy(id = "b$it") } + active, null)
        val bands = Importer.fit(source, editors["crinear-protocol-micro"]).first.bands
        assertEquals(LibraryFile.MAX_BANDS, bands.size)
        assertEquals(active, bands.last())
    }

    @Test fun everyFamilyPreservesUnsupportedNeutralAndOutOfRangeRows() {
        val source = ImportedEq(List(12) { Band("b$it", FilterType.PEAK, 300.25 + it, -15.0, 12.0) } +
            listOf(
                Band("low", FilterType.PEAK, 12.0, 0.0, 12.0),
                Band("notch", FilterType.NOTCH, 12.0, 0.0, 12.0),
                Band("all", FilterType.ALL_PASS, 12.0, 0.0, 12.0),
                Band("off", FilterType.NOTCH, 12.0, -15.0, 12.0, enabled = false),
            ), -3.25)
        for (device in listOf(editors["crinear-protocol-micro"], editors["trn-black-pearl"], editors["fiio-ka15"],
            editors["moondrop-chu-ii-dsp"], editors["moondrop-dawn-pro-2"], editors["moondrop-dusk"],
            editors["fosi-audio-ds3"])) {
            val (preserved, note) = Importer.fit(source, device)
            assertEquals(source, preserved, device.caps.name)
            assertNotNull(note, device.caps.name)
        }
    }
}
