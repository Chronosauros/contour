@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import java.io.IOException
import kotlin.test.*
import kotlinx.coroutines.test.*

internal class LibraryBackupTest : AppSessionFixture() {
    private val backup get() = checkNotNull(javaClass.getResource("/legacy-1912/backup.json")).readText()
    private fun read(text: String) = ImportFile.libraryFromStream { text.byteInputStream() }
    private fun entries() = assertNotNull(read(backup).first)

    @Test fun invalidDocumentsNeverReachRestore() = wiring {
        start(null)
        val before = model.libraryBackupSnapshot()
        val text = backup
        val cases = mapOf(
            "truncated" to text.dropLast(2),
            "empty" to "",
            "wrong kind" to text.replace("contour-library", "other"),
            "trailing" to "$text garbage",
            "future" to text.replace("\"version\": 1", "\"version\": 2"),
            "missing list" to text.replace("\"profiles\"", "\"missing\""),
            "duplicate profile" to text.replace("\"id\": \"last\"", "\"id\": \"mid\""),
            "duplicate band" to text.replaceFirst("\"b1\"", "\"b0\""),
            "bad saved" to text.replaceFirst("\"extra\"", "\"b0\""),
            "bad entry" to text.replaceFirst("\"PEAK\"", "\"UNKNOWN\""),
            "oversize" to text.padEnd(LibraryFile.MAX_BACKUP_BYTES + 1),
        )
        val accepted = cases.filter { (_, bad) ->
            val (lib, error) = read(bad)
            lib != null || error == null
        }
        assertEquals(emptySet(), accepted.keys)
        assertEquals(ImportFile.BACKUP_TOO_BIG, read(cases.getValue("oversize")).second)
        assertEquals(before, model.libraryBackupSnapshot())
        assertEquals(0, tx)
    }

    @Test fun undoReachesTheSavedVersionOfARestoredProfileAndOnlyWhenItDiffers() = wiring {
        start(null)
        val own = model.profiles.map { it.id }.toSet()
        fun plain(s: EqState) = s.copy(bands = s.bands.map { it.copy(id = "") })
        val read = entries()
        model.restoreLibrary(read)
        flush()
        val added = model.profiles.filter { it.id !in own }
        var differing = 0
        for (p in added) {
            val saved = EqState(model.savedProfile(p))
            val differs = plain(saved) != plain(EqState(p))
            assertEquals(differs, model.canUndo(p), p.name)
            if (!differs || p.archived) continue
            differing++
            model.choose(p.id)
            model.undo()
            assertEquals(saved, EqState(assertNotNull(model.byId(p.id))), p.name)
            assertFalse(model.canUndo(model.byId(p.id)), p.name)
            model.redo()
            assertEquals(EqState(p), EqState(assertNotNull(model.byId(p.id))), p.name)
        }
        assertTrue(differing > 0)
        // The steps are on disk with the profiles, and the same file still adds nothing.
        model.flush()
        flush()
        assertEquals(model.history.toMap(), ProfileStore(root).loadHistory())
        val n = model.profiles.size
        model.restoreLibrary(read)
        flush()
        assertEquals(n, model.profiles.size)
    }

    @Test fun distinctProfilesWithIdenticalContentSurviveOneRestoreAndRepeatedImport() = wiring {
        start(null)
        val one = entries().entries.first()
        val two = one.copy(profile = one.profile.copy(id = "another"))
        val read = LibraryRead.Library(listOf(one, two), 0)
        repeat(2) {
            model.restoreLibrary(read)
            flush()
            assertEquals(2, model.profiles.count { it.name == one.profile.name })
        }
    }

    @Test fun restartDuringPublicationNeverExposesPartOfARestore() = wiring {
        start(null)
        val n = model.profiles.size
        val cut = folder.newFolder()
        var copied = false
        store.checkpoint = { step ->
            if (!copied && step.startsWith("published ") && step != "published history.json" && step != "published state.json") {
                root.copyRecursively(cut)
                copied = true
            }
        }
        model.restoreLibrary(entries())
        flush()
        assertTrue(copied)
        val restart = ProfileStore(cut)
        val count = restart.loadProfiles(restart.loadState()!!.deletedIds).size
        assertTrue(count == n || count == n + 3, "Expected $n or ${n + 3}, found $count")
    }

    @Test fun outOfSpaceNeverAnnouncesOrRetriesUncommittedRows() = wiring {
        start("micro")
        model.flush() // settle the profile from the initial connection
        flush()
        val n = tx
        val before = model.libraryBackupSnapshot()
        val disk = root.walk().filter { it.isFile }.associateWith { it.readText() }
        var injected = false
        store.checkpoint = {
            if (it.startsWith("published ") && !injected) {
                injected = true
                throw IOException("ENOSPC")
            }
        }
        model.restoreLibrary(entries())
        assertEquals(before, model.libraryBackupSnapshot())
        model.flush()
        flush()
        assertTrue(injected)
        assertEquals(UiText.res(R.string.app_not_saved), model.notice?.text)
        assertEquals(before, model.libraryBackupSnapshot())
        assertEquals(disk, root.walk().filter { it.isFile }.associateWith { it.readText() })
        assertEquals(n, tx)
    }

    @Test fun editsAndFlushDuringRestoreSurviveTheWriterQueue() = wiring {
        start(null)
        val id = assertNotNull(model.currentId)
        model.restoreLibrary(entries())
        model.rename(id, "Meanwhile")
        model.flush()
        flush()
        val fresh = ProfileStore(root)
        assertEquals(model.profiles.map { it.id }, fresh.loadState()?.order)
        assertEquals(model.profiles.toSet(), fresh.loadProfiles().toSet())
        assertEquals(model.history.toMap(), fresh.loadHistory())
        assertEquals("Meanwhile", model.byId(id)?.name)
        assertEquals(6, model.profiles.size)
    }
}
