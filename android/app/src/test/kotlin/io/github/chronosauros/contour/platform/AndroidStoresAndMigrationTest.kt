package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.storage.*
import io.github.chronosauros.contour.session.*
import java.io.File
import java.nio.file.Files
import kotlin.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

internal const val SERIAL = "SECRET-SN-99"
internal const val HANDLE = "android-usb-handle-7"

internal fun privateFiles(root: File) {
    for (file in root.walk().filter { it.isFile }) {
        assertFalse(file.name.endsWith(".tmp"))
        val data = file.readBytes().decodeToString()
        assertFalse(SERIAL in data || HANDLE in data)
    }
}

class AndroidStoresAndMigrationTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root
    private val ds3 = "fosi-audio-ds3"

    @Test fun upgradeReadsExistingStateFiltersHistoryAndTrimsWithoutRewritingFiles() {
        val bands = listOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF,
            FilterType.LOW_PASS, FilterType.HIGH_PASS).mapIndexed { i, type ->
            Band("b$i", type, 18.0 + 1000 * i, if (i < 3) -2.0 else 0.0, 0.707, i % 2 == 0)
        }
        val profile = Profile("p", "Jazz", bands = bands, preampDb = -3.0, createdAt = 123, updatedAt = 456)
        val archived = profile.copy(id = "a", archived = true)
        val state = SavedState(listOf("p", "a"), "p", 2, "a", true, setOf("deleted"))
        val history = mapOf("p" to ProfileHistory(listOf(EqState(bands.reversed())),
            listOf(EqState(bands.drop(1))), EqState(profile)))
        val store = ProfileStore(root)
        store.save(profile)
        store.save(archived)
        store.saveState(state)
        store.loadHistory()
        store.saveHistory(history)
        root.resolve("test-watch.json").writeText("""[{"vid":11,"pid":12,"payload":"unchanged"}]""")
        val before = root.walk().filter { it.isFile }.associateWith { it.readText() }
        val trims = mapOf("crinear-protocol-micro" to -12, "future" to -3)
        val validated = DataMigration(root, realCatalog(), ReleaseChannel.BETA, AndroidLedgerStore(root)).validate(trims)
        assertEquals(state, validated.state)
        assertEquals(setOf(profile, archived), validated.profiles.toSet())
        assertEquals(history, validated.history)
        assertEquals(trims, validated.trims)
        before.forEach { (file, contents) -> assertEquals(contents, file.readText()) }
    }

    @Test fun addedStorePreservesUnknownRowsAndOnlyHidesSupportedIdentitiesForThisChannel() {
        val file = root.resolve("added-dacs.json")
        val future = """{"kind":"FUTURE","new":[1,true]}"""
        val original = """[
            {"kind":"WALKPLAY_MAX","vid":123,"pid":456,"name":"Custom","bands":10},
            {"kind":"KT_MICRO","vid":12722,"pid":4402,"name":"Other","bands":6,"rate":24000},
            {"kind":"KT_MICRO","vid":12722,"pid":4402,"name":"KT0231H HIFI Audio","bands":6},
            $future
        ]"""
        file.writeText(original)
        fun load(channel: ReleaseChannel) = DataMigration(root, realCatalog(), channel,
            AndroidLedgerStore(root)).validate(emptyMap<String, Int>()).added
        assertEquals(3, load(ReleaseChannel.RELEASE).entries.size)
        val beta = load(ReleaseChannel.BETA)
        assertEquals(listOf(AddedDac(AddedDac.Kind.WALKPLAY_MAX, 123, 456, "Custom", 10),
            AddedDac(AddedDac.Kind.KT_MICRO, 12722, 4402, "Other", 6, 24000)), beta.entries)
        assertEquals(future, beta.skipped.single().toString())
        assertEquals(original, file.readText())
    }

    @Test fun ds3BothModesMigrateOnceWithoutRevivingDeletedLabelsOrSimulatorData() {
        val raw = "-3|0,2,1148846080,1060437492,0,-1073741824"
        val prefs = mapOf("Fosi Audio DS3:7" to "$raw\nJazz", "Fosi Audio DS3:9" to "$raw\nŁąka",
            "uac1:Fosi Audio DS3:7" to "$raw\nOther", "sim:Fosi Audio DS3:8" to "$raw\nSimulator",
            "Fosi Audio DS3:0" to "$raw\nFactory", "Fosi Audio DS3:8" to "broken")
        fun migrate() = DataMigration(root, realCatalog(), ReleaseChannel.RELEASE, AndroidLedgerStore(root))
            .migrateSlots(prefs)
        migrate()
        val ledger = AndroidLedgerStore(root)
        val first = assertNotNull(ledger.read(ds3, "usb-hid"))
        assertEquals(mapOf(7 to "Jazz", 9 to "Łąka"), first.names)
        assertEquals("v1:$raw", first.fingerprints[7])
        assertEquals(mapOf(7 to "Other"), ledger.read(ds3, "usb-hid-uac1")?.names)
        val changed = first.copy(names = mapOf(7 to "New"), fingerprints = mapOf(9 to "updated"))
        ledger.write(changed)
        migrate()
        assertEquals(changed, ledger.read(ds3, "usb-hid"))
        assertEquals("$raw\nJazz", prefs["Fosi Audio DS3:7"])
        privateFiles(root)
    }

    @Test fun journalSurvivesProcessAndReconcilesOnlyOnce() {
        val key = LocalUnitKeys(root).digest(SERIAL)
        val endpoint = AttachedEndpoint(PhysicalEndpointId(HANDLE), TransportKind.USB_HID, true,
            1, 2, serial = SERIAL, localUnitKey = key)
        val state = DacState(UnitIdentity(ds3, "usb-hid", SERIAL), SlotRef(7, SlotKind.USER),
            emptyList(), 0.0, fingerprint = "readback")
        val record = PendingWriteRecord(ds3, "usb-hid", 7, state.fingerprint, PendingKind.PROFILE,
            100, 1000, localUnitKey = key, requiresKey = true)
        AndroidJournalStore(root).write(record)
        privateFiles(root)
        assertEquals(key, LocalUnitKeys(root).digest(SERIAL))
        assertEquals(record, AndroidJournalStore(root).read())
        val journal = PendingWriteJournal(AndroidJournalStore(root), Clock { 120 })
        assertIs<VerificationResult.Verified>(journal.reconcileOnColdRead(state, endpoint))
        assertNull(journal.reconcileOnColdRead(state, endpoint))
    }

    @Test fun unconfirmedResetCopyStaysSeparateAcrossReopenAndNextConfirmedSave() {
        val id = "fiio-ka15"
        val store = AndroidBackupStore(root)
        val good = asset("catalog/families/fiio.json").encodeToByteArray()
        val other = asset("catalog/index.json").encodeToByteArray()
        store.save(id, good)
        store.saveUnconfirmed(id, other)
        val reopened = AndroidBackupStore(root)
        assertContentEquals(good, reopened.read(id))
        assertContentEquals(other, reopened.readUnconfirmed(id))
        reopened.saveUnconfirmed("snowsky-melody", other)
        assertNull(AndroidBackupStore(root).read("snowsky-melody"))
        val next = asset("catalog/features.json").encodeToByteArray()
        reopened.saveKeepingPrevious(id, next)
        val after = AndroidBackupStore(root)
        assertContentEquals(next, after.read(id))
        assertContentEquals(other, after.readUnconfirmed(id))
        assertTrue(root.resolve("reset-backups").listFiles()!!.any {
            it.name.startsWith("$id.") && it.readBytes().contentEquals(good)
        })
    }

    @Test fun backupAndOptInReplaceAtomicallyAndRejectEscapingPaths() {
        val backup = AndroidBackupStore(root)
        backup.save(ds3, byteArrayOf(1))
        backup.save(ds3, byteArrayOf(2, 0, -1))
        assertContentEquals(byteArrayOf(2, 0, -1), AndroidBackupStore(root).read(ds3))
        val consent = AndroidAbOptInStore(root)
        consent.set(ds3, true)
        consent.set("other", true)
        consent.set("other", false)
        assertTrue(AndroidAbOptInStore(root).enabled(ds3))
        assertFalse(consent.enabled("other"))
        privateFiles(root)
        assertFailsWith<IllegalArgumentException> { backup.save("../escape", byteArrayOf()) }
        val link = root.resolve("reset-backups/other.bin")
        Files.createSymbolicLink(link.toPath(), root.resolve("ab-opt-in.json").toPath())
        assertFailsWith<IllegalArgumentException> { backup.save("other", byteArrayOf()) }
        assertTrue(consent.enabled(ds3))
    }
}
