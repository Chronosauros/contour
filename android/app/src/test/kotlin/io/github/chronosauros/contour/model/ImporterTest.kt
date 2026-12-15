package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.core.*
import kotlin.test.Test
import kotlin.test.assertEquals

class ImporterTest {
    @Test fun lastWalkPlayDeviceDoesNotRewriteSource() {
        val bands = List(12) { Band("b$it", FilterType.PEAK, 300.25 + it, -12.75, 0.671) } +
            Band("off", FilterType.NOTCH, 15.0, -0.75, 12.0, enabled = false)
        val source = ImportedEq(bands, -3.25)
        for (device in listOf(DeviceTarget.MICRO, DeviceTarget.TRN, DeviceTarget.ECHO_A))
            assertEquals(source, Importer.fit(source, device).first)
    }

    @Test fun fileLimitGivesPriorityToActiveBands() {
        val silent = Band("off", FilterType.PEAK, 250.0, 1.0, 1.0, enabled = false)
        val active = silent.copy(id = "last", enabled = true)
        val source = ImportedEq(List(LibraryFile.MAX_BANDS) { silent.copy(id = "b$it") } + active, null)
        val bands = Importer.fit(source, DeviceTarget.MICRO).first.bands
        assertEquals(LibraryFile.MAX_BANDS, bands.size)
        assertEquals(active, bands.last())
    }
}
