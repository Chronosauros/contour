package io.github.chronosauros.contour.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CoreModelBoundaryTest {
    @Test
    fun restoredProfileKeepsAutoPreampAndRoundsPeakBoostUpForHeadroom() {
        val bands = listOf(Band("peak", FilterType.PEAK, 1000.0, 3.5, 1.0))
        val profile = Profile("p", "Peak", bands = bands, createdAt = 1, updatedAt = 2)
        val text = LibraryFile.encode(listOf(LibraryEntry(profile)), app = "Contour", exportedAt = 3)

        val library = assertIs<LibraryRead.Library>(LibraryFile.decode(text))
        val restored = library.entries.single().profile
        assertEquals(profile, restored)
        assertEquals(-4.0, restored.effectivePreampDb(DacDsp(ShelfForm.SLOPE)))
    }
}
