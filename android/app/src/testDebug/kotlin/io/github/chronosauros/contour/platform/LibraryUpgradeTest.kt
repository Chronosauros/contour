@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.storage.*
import io.github.chronosauros.contour.session.DeviceResolver
import io.github.chronosauros.contour.usb.AddedStore
import java.io.File
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

/** Profiles, state, history and backup were emitted by the 1.9.12 serializers (3f7771f3).
 * The extra two JSON files and preference values are synthetic examples of its Android stores. */
internal class LibraryUpgradeTest : AppSessionFixture() {
    private fun legacy(path: String) = checkNotNull(javaClass.getResource("/legacy-1912/$path")).readText()

    @Test fun twoColdStartsKeepTheProductionLibraryAndMigrateOnlyLocalLabels() = wiring {
        start(null, loaded = false)
        val paths = listOf("state.json", "history.json", "added-dacs.json", "test-watch.json",
            "profiles/last.json", "profiles/first.json", "profiles/mid.json")
        for (path in paths) root.resolve(path).apply { parentFile!!.mkdirs(); writeText(legacy(path)) }
        val raw = "0|0,2,1148846080,1060437492,0,-1073741824"
        val slots = mapOf("Fosi Audio DS3:7" to "$raw\nJazz", "uac1:Fosi Audio DS3:8" to "$raw\nArchive")
        val trims = mapOf("crinear-protocol-micro" to -9, "future" to -1)
        val copy = assertNotNull(ImportFile.libraryFromStream { legacy("backup.json").byteInputStream() }.first)
        val previous = AddedDacs.list()
        fun files() = root.walk().filter(File::isFile).associate { it.relativeTo(root).path to (it.readText() to it.lastModified()) }
        val before = files()
        val original = ProfileStore(root).loadHistory()
        assertTrue(original.values.all { it.undo.size == 1 && it.redo.size == 1 && it.sent != null })
        val migrated = copy.entries.associate { entry ->
            val profile = entry.profile
            val history = original.getValue(profile.id)
            val sent = assertNotNull(history.sent)
            assertNotEquals(EqState(profile), sent)
            profile.id to history.copy(undo = listOf(sent) + history.undo)
        }
        var after = before
        try {
            repeat(2) { pass ->
                val ledger = AndroidLedgerStore(root)
                val migration = DataMigration(root, catalog, ReleaseChannel.RELEASE, ledger)
                val data = migration.validate(trims)
                migration.migrateSlots(slots)
                assertEquals(mapOf(7 to "Jazz"), ledger.read("fosi-audio-ds3", "usb-hid")?.names)
                assertEquals(mapOf(8 to "Archive"), ledger.read("fosi-audio-ds3", "usb-hid-uac1")?.names)
                assertEquals(trims, data.trims)
                assertTrue(AddedStore.tryInit(root.resolve("added-dacs.json"), DeviceResolver(catalog), ReleaseChannel.RELEASE))
                assertEquals(listOf(AddedDac(AddedDac.Kind.KT_MICRO, 123, 456, "Test 1912", 5, 24000),
                    AddedDac(AddedDac.Kind.WALKPLAY_MAX, 123, 457, "Other 1912", 10)), data.added.entries)
                assertEquals(data.added.entries, AddedDacs.list())
                assertEquals(SavedState(listOf("last", "first", "mid"), "mid", 2, "last", true, setOf("removed"),
                    undoMigrated = pass == 1), data.state)
                assertEquals(if (pass == 0) original else migrated, data.history)
                assertEquals(copy.entries.map { it.profile }.toSet(), data.profiles.toSet())
                val dispatcher = StandardTestDispatcher(testScheduler)
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                try {
                    val reopened = AppModel(ProfileStore(root), scope, model.names, app.editors, dispatcher)
                    reopened.load()
                    flush()
                    assertFalse(reopened.loading || reopened.loadError || reopened.saveError)
                    assertEquals(copy.entries, reopened.libraryBackupSnapshot())
                    assertEquals("mid", reopened.currentId)
                    assertEquals("last", reopened.lastSentId)
                    assertEquals(2, reopened.selectedBand)
                    assertEquals(listOf("last", "mid"), reopened.active.map { it.id })
                    assertEquals(listOf("first"), reopened.archived.map { it.id })
                    assertEquals(migrated, reopened.history.toMap())
                    assertEquals(0, tx)
                } finally {
                    scope.cancel()
                }
                if (pass == 0) {
                    val rewritten = setOf("state.json", "history.json")
                    assertEquals(before - rewritten, files().filterKeys { it in paths } - rewritten)
                    assertEquals(setOf("slot-ledger.json"), files().keys - before.keys)
                    // Set a distinct old time so an identical rewrite cannot pass on a coarse file system.
                    root.walk().filter(File::isFile).forEach { assertTrue(it.setLastModified(1_600_000_000_000L)) }
                    after = files()
                } else assertEquals(after, files())
            }
        } finally {
            AddedDacs.set(previous)
        }
    }
}
