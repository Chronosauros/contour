package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.model.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

internal class LibraryTransactionTest {
    @get:Rule val folder = TemporaryFolder()

    // Bypass the IOException rollback, just as a killed process would.
    private class Interrupted : Error()

    private val one = Profile("state", "One", bands = listOf(Band("b", FilterType.PEAK, 321.5, 1.0, 0.9)),
        preampDb = -1.0, createdAt = 123, updatedAt = 124)
    private val old = listOf(one, one.copy(id = "history", name = "Two"))
    private val next = listOf(one.copy(id = "a", archived = true), one.copy(preampDb = null),
        one.copy(id = "b", name = "Three"))

    private fun snapshot(root: File): Map<String, String> {
        val store = ProfileStore(root)
        val state = assertNotNull(store.loadState())
        val profiles = store.loadProfiles(state.deletedIds)
        assertEquals(state.order.toSet(), profiles.map { it.id }.toSet())
        assertEquals(state.order.toSet(), store.loadHistory().keys)
        return root.walk().filter { it.isFile }.associate { it.relativeTo(root).path to it.readText() }
    }

    private fun write(root: File, rows: List<Profile>, stop: (String) -> Unit = {}) {
        val store = ProfileStore(root)
        store.loadState()
        store.loadHistory()
        store.checkpoint = stop
        val removed = old.map { it.id }.toSet() - rows.map { it.id }.toSet()
        store.commit(SavedState(rows.map { it.id }, rows.last().id, seeded = true, deletedIds = removed),
            rows.associateBy { it.id } + removed.associateWith { null },
            rows.associate { it.id to ProfileHistory(sent = EqState(it), undo = listOf(EqState(one))) })
    }

    private fun initial() = folder.newFolder().also { write(it, old) }

    @Test fun everyStorageBoundaryReopensToExactlyOneGeneration() {
        val base = initial()
        val before = snapshot(base)
        val steps = mutableListOf<String>()
        write(base, next) { steps.add(it) }
        val after = snapshot(base)
        assertNotEquals(before, after)
        val commit = steps.indexOf("committed")
        assertTrue(commit > 0 && commit < steps.lastIndex)
        for (i in steps.indices) {
            val root = initial()
            var index = 0
            assertFailsWith<Interrupted> { write(root, next) { if (index++ == i) throw Interrupted() } }
            val expected = if (i < commit) before else after
            repeat(2) { assertEquals(expected, snapshot(root), "cut at ${steps[i]}") }
            if (i >= commit) continue

            val full = initial()
            index = 0
            assertFailsWith<IOException> {
                write(full, next) { step ->
                    if (index++ == i) {
                        if (step.startsWith("open "))
                            full.resolve(".library-pending/new-${step.removePrefix("open ")}").writeText("{")
                        throw IOException("ENOSPC")
                    }
                }
            }
            assertEquals(before, snapshot(full), "full at ${steps[i]}")
        }
        println("process cuts=${steps.size}, ENOSPC=$commit, every reopen byte-exact")
    }

    @Test fun rollbackCanItselfBeInterruptedAtEveryStep() {
        fun pending(): File = initial().also { root ->
            assertFailsWith<Interrupted> {
                write(root, next) { if (it == "published history.json" && !root.resolve(".library-pending/new-history.json").exists()) throw Interrupted() }
            }
        }
        val before = snapshot(initial())
        val steps = mutableListOf<String>()
        ProfileStore(pending()).apply { checkpoint = { steps.add(it) } }.loadState()
        assertTrue(steps.any { it.startsWith("rollback") })
        for (i in steps.indices) {
            val root = pending()
            var index = 0
            val store = ProfileStore(root).apply { checkpoint = { if (index++ == i) throw Interrupted() } }
            assertFailsWith<Interrupted> { store.loadState() }
            assertEquals(before, snapshot(root))
        }
        println("rollback cuts=${steps.size}")
    }

    @Test fun recoveryNeverFollowsASymlink() {
        val root = initial()
        val outside = folder.newFolder()
        val sentinel = outside.resolve("absent-state.json").apply { writeText("keep") }
        Files.createSymbolicLink(root.resolve(".library-pending").toPath(), outside.toPath())
        assertFailsWith<IllegalArgumentException> { ProfileStore(root).loadState() }
        assertEquals("keep", sentinel.readText())
        assertTrue(root.resolve("state.json").exists())
    }
}
