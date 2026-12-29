@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.storage.*
import io.github.chronosauros.contour.ui.UiText
import java.io.File
import kotlin.test.*
import kotlinx.coroutines.test.*

/** One damaged or missing file must not close the whole library, nor stop the DAC side from starting (#156). */
internal class LibraryRecoveryTest : AppSessionFixture() {
    private fun lost() = (model.notice?.text as? UiText.Plural)?.takeIf { it.id == R.plurals.library_profiles_unreadable }?.count
    private fun file(id: String) = root.resolve("profiles/$id.json")

    private suspend fun TestScope.library(): List<String> {
        start(null)
        model.update(model.profiles[1].id) { it.copy(preampDb = -3.0) }
        model.flush()
        flush()
        return model.profiles.map { it.id }.also { app.dispose() }
    }

    /** What the DAC side does before it looks for devices. */
    private fun migrationReads() =
        DataMigration(root, catalog, ReleaseChannel.RELEASE, AndroidLedgerStore(root)).validate(emptyMap<String, Any>()).profiles.size

    private suspend fun TestScope.reopen(): List<String> {
        start(null, kept = root)
        assertFalse(model.loading || model.loadError || model.saveError)
        return model.profiles.map { it.id }.also { app.dispose() }
    }

    @Test fun aMissingProfileFileCostsOnlyThatProfile() = wiring {
        val ids = library()
        assertTrue(file(ids[1]).delete())
        assertEquals(2, migrationReads())
        assertEquals(listOf(ids[0], ids[2]), reopen())
        assertEquals(1, lost())
        assertEquals(listOf(ids[0], ids[2]), ProfileStore(root).loadState()?.order)
        assertEquals(listOf(ids[0], ids[2]), reopen())
        assertNull(lost())
    }

    @Test fun aDamagedProfileFileStaysInPlaceAndComesBackWhenReadable() = wiring {
        val ids = library()
        val good = file(ids[1]).readText()
        val history = ProfileStore(root).loadHistory().getValue(ids[1])
        for (damage in listOf("", good.dropLast(20), good.replace(ids[1], "other"), good.replace("LOW_SHELF", "FUTURE").replace("PEAK", "FUTURE"))) {
            file(ids[1]).writeText(damage)
            assertEquals(2, migrationReads())
            assertEquals(setOf(ids[0], ids[2]), reopen().toSet())
            assertEquals(1, lost(), damage)
            assertEquals(damage, file(ids[1]).readText())
            assertEquals(setOf(ids[0], ids[2]), reopen().toSet())
            assertNull(lost())
            file(ids[1]).writeText(good)
            assertEquals(ids.toSet(), reopen().toSet())
            assertNull(lost())
            assertEquals(history, model.history[ids[1]])
        }
    }

    @Test fun editsAfterARecoveryAreSavedAndADamagedFileIsNotTouched() = wiring {
        val ids = library()
        file(ids[1]).writeText("{")
        start(null, kept = root)
        model.clearEq(ids[0])
        val made = model.create(listOf(model.flatBand()), null, "NEW")
        model.flush()
        flush()
        assertFalse(model.saveError)
        app.dispose()
        assertEquals(listOf(ids[0], ids[2], made.id), reopen())
        assertTrue(model.isClear(model.byId(ids[0])!!))
        assertEquals("{", file(ids[1]).readText())
    }

    @Test fun aDamagedStateCostsTheOrderOnlyAndIsKept() = wiring {
        val ids = library()
        val state = root.resolve("state.json")
        val good = state.readText()
        for (damage in listOf("", good.dropLast(10), good.replace(ids[1], ids[0]), good.replace(ids[1], "../x"))) {
            state.writeText(damage)
            assertEquals(3, migrationReads())
            assertEquals(ids.toSet(), reopen().toSet())
            assertNull(lost())
            assertEquals(damage, root.resolve("state.unreadable.json").readText())
            assertEquals(ids.toSet(), ProfileStore(root).loadState()!!.order.toSet())
        }
    }

    @Test fun everythingLostStillOpensAnEmptyLibrary() = wiring {
        library()
        root.resolve("profiles").listFiles()!!.forEach(File::delete)
        assertEquals(emptyList(), reopen())
        assertEquals(3, lost())
        assertEquals(emptyList(), reopen())
        assertNull(lost())
    }
}
