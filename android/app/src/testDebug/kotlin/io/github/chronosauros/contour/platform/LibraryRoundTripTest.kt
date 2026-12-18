@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.DocumentWriter
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.model.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlin.test.*
import kotlinx.coroutines.test.*

internal class LibraryRoundTripTest : AppSessionFixture() {
    // Normalize generated ids only. The same id in working and SAVED must stay linked,
    // including after reordering or removing bands. All other fields compare exactly.
    private fun LibraryEntry.normalized(): LibraryEntry {
        val ids = mutableMapOf<String, String>()
        fun bands(list: List<Band>) = list.map { b -> b.copy(id = ids.getOrPut(b.id) { "b${ids.size}" }) }
        val s = assertNotNull(saved)
        return LibraryEntry(profile.copy(id = "", bands = bands(profile.bands)), s.copy(bands = bands(s.bands)))
    }

    private fun backup(): ByteArray {
        val stream = ByteArrayOutputStream()
        val writer = DocumentWriter({ stream }, { stream.size() == 0 }, { fail("unexpected delete") })
        val snapshot = assertNotNull(model.libraryBackupSnapshot())
        assertTrue(writer.write(LibraryFile.encodeBackup(snapshot, "2.0.0", 123)))
        return stream.toByteArray()
    }

    private fun restore(bytes: ByteArray) {
        val (read, error) = ImportFile.libraryFromStream { bytes.inputStream() }
        assertNull(error)
        model.restoreLibrary(assertNotNull(read))
    }

    private fun roundTrip(dac: String?) = wiring {
        start(dac)
        model.flush()
        flush()
        if (dac != null) {
            assertNotNull(device.snapshot)
            assertTrue(tx > 0)
        } else assertEquals(0, tx)
        val before = tx
        val from1912 = checkNotNull(javaClass.getResource("/legacy-1912/backup.json")).readBytes()
        val expected = assertIs<LibraryRead.Library>(LibraryFile.decode(from1912.decodeToString())).entries
        val original = assertNotNull(model.libraryBackupSnapshot())
        val selected = model.currentId
        val lastSent = model.lastSentId
        val revision = device.state.readRevision
        val touches = model.touches
        restore(from1912)
        flush()
        val snapshot = assertNotNull(model.libraryBackupSnapshot())
        assertEquals(original, snapshot.take(original.size))
        assertEquals(expected.map { it.normalized() }, snapshot.drop(original.size).map { it.normalized() })
        assertTrue(snapshot.none { row -> expected.any { it.profile.id == row.profile.id } })
        assertEquals(selected, model.currentId)
        assertEquals(lastSent, model.lastSentId)
        assertEquals(touches, model.touches)
        assertEquals(before, tx)
        val bytes = backup()
        assertEquals(LibraryRead.Library(snapshot, 0), LibraryFile.decodeBackup(bytes.decodeToString()))
        assertEquals(before, tx)
        restore(bytes)
        advanceTimeBy(1000)
        flush()
        assertEquals(snapshot, model.libraryBackupSnapshot())
        assertEquals(revision, device.state.readRevision)
        assertEquals(before, tx)
        println("DAC=$dac BACKUP + RESTORE (1.9.12 and v2) TX=${tx - before}")

        // A second empty library has no seeds to hide an ordering or archive error.
        app.dispose()
        start(null, loaded = false)
        store.saveState(SavedState(seeded = true))
        model.load()
        flush()
        assertTrue(model.profiles.isEmpty())
        restore(bytes)
        flush()
        val fresh = ProfileStore(root)
        assertEquals(model.profiles.map { it.id }, fresh.loadState()?.order)
        assertEquals(model.profiles.toSet(), fresh.loadProfiles().toSet())
        assertEquals(model.history.toMap(), fresh.loadHistory())
        assertEquals(snapshot.map { it.normalized() }, model.libraryBackupSnapshot()!!.map { it.normalized() })
        assertEquals(model.active.first().id, model.currentId)
        assertNull(model.lastSentId)
        assertEquals(before, tx)
    }

    @Test fun backupAndRestoreOffline() = roundTrip(null)
    @Test fun backupAndRestoreWhileConnected() = roundTrip("micro")

    @Test fun anInterruptedDocumentWriteDoesNotChangeTheLibrary() = wiring {
        start(null)
        val original = model.libraryBackupSnapshot()
        val data = backup()
        var deleted = false
        val half = object : OutputStream() {
            var n = 0
            override fun write(b: Int) {
                if (++n > data.size / 2) throw IOException("ENOSPC")
            }
        }
        assertFalse(DocumentWriter({ half }, { false }, { deleted = true }).write(data))
        assertTrue(deleted)
        assertEquals(original, model.libraryBackupSnapshot())
        assertEquals(0, tx)
    }

    @Test fun importedDisplayTextIsNotShortenedByTheRenameEditorLimits() = wiring {
        start(null)
        val name = "Studio – an extended name"
        val subtitle = "Imported headphones with a deliberately long subtitle"
        val p = model.create(listOf(model.flatBand()), null, name, subtitle)
        val bytes = backup()
        restore(bytes)
        flush()
        assertEquals(4, model.profiles.size)
        assertEquals(p, model.profiles.last())
    }
}
