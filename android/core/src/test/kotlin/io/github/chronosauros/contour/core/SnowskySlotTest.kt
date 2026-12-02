package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.UnknownWriteTable
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The SnowSky Tiny A and B answer the slot query (0x16) wrongly on a USER slot: the first reply after a plug-in is a boot value (00 or 09), after any count, preamp or band query it is the last band index (09), and it is
 * right only straight after a select. Stock presets and Close EQ always answer correctly (research/protocol/PROTOCOL.md "SnowSky Melody and Tiny A"; the owner's Tiny A, run 2026-12-02-dac-check-01-phone). A simulated
 * unit that behaves like that log: [FakeTiny]. The test finds the slot by reading the banks, never trusts the query after a band read, selects only the slots of the row's list (never 7, 8 or 9), and leaves the slot and
 * every bank as they were.
 */
class SnowskySlotTest {
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private val fiioDescriptor = unhex("06 00 ff 09 01 a1 01 85 07 15 00 26 ff 00 75 08 95 3f 09 01 81 02 09 02 91 02 c0")
    private fun plan() = assertNotNull(UnknownProbe.plan(0x2972, listOf(UnknownProbe.Hid(3, fiioDescriptor)), false))
    private val tap = UnknownTest.Consent.fromTap()

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    /** A Tiny with ten bands in every bank (stock 0-6, Close EQ 240, USER 160-162) playing [playing]; [coldPlug]: nothing was asked since it was plugged in (the first slot reply is [boot]). */
    private class FakeTiny(var playing: Int, val boot: Int = 0, val unsaved: Boolean = false, val qDrift: Boolean = false) : ProbePort {
        val slots = (0..6).toList() + 240 + listOf(160, 161, 162)
        // USER2 holds what stock preset 0 holds, as on the owner's unit (baseline.txt); the others differ
        val banks: MutableMap<Int, Array<IntArray>> = slots.associateWith { s -> Array(10) { i -> intArrayOf(if (i < 3) (s % 7) - 3 else 0, if (i < 3) 1000 * (i + 1) + (if (s == 161) 0 else s) else 100, 100 + i, 0) } }.toMutableMap()
        val original = banks.mapValues { e -> e.value.map { it.copyOf() } }
        val sent = ArrayList<ByteArray>()
        var gone = false
        var goneAfterSelect = false
        var settles = 0
        private var fresh = false
        private var stale = boot
        /** What plays is not what any slot holds (an unsaved edit) until the first select. */
        private var temp: Array<IntArray>? = if (unsaved) Array(10) { i -> intArrayOf(7, 7777 + i, 100, 0) } else null
        private fun bank() = temp ?: banks.getValue(playing)
        private fun user(s: Int) = s in 160..162
        fun crc8(b: IntArray): Int { var crc = 0; for (x in b) { crc = crc xor x; repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 } }; return crc }
        private fun reply(seq: Int, cmd: Int, data: List<Int>): ByteArray {
            val f = intArrayOf(0xBB, 0x0B, 0, seq, cmd, data.size) + data.toIntArray()
            return ByteArray(63).also { r -> (f + crc8(f) + 0xEE).forEachIndexed { i, v -> r[i] = v.toByte() } }
        }
        override fun settle(quietMs: Long) { settles++ }
        override fun pause(ms: Long) {}
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            if (gone) throw IOException("USB device gone")
            val d = wire.copyOfRange(1, wire.size)
            sent += d
            val seq = d[3].toInt() and 255; val cmd = d[4].toInt() and 255
            val r: ByteArray? = if (d[0] == 0xAA.toByte()) {
                when (cmd) {
                    0x16 -> { val s = d[6].toInt() and 255; if (s in slots) { playing = s; fresh = true; temp = null }; if (goneAfterSelect) gone = true; d.copyOf(63) }
                    0x15 -> {
                        val i = d[6].toInt(); val g = ((d[7].toInt() and 255) shl 8) or (d[8].toInt() and 255)
                        bank()[i] = intArrayOf(if (g > 32767) g - 65536 else g, ((d[9].toInt() and 255) shl 8) or (d[10].toInt() and 255), (((d[11].toInt() and 255) shl 8) or (d[12].toInt() and 255)) + (if (qDrift) 1 else 0), d[13].toInt() and 255)
                        fresh = false
                        d.copyOf(63)
                    }
                    else -> null
                }
            } else when (cmd) {
                // right on a stock preset and Close EQ; on a USER slot right only straight after a select, else the boot value / the last band index
                0x16 -> reply(seq, 0x16, listOf(if (!user(playing) || fresh) playing else stale))
                0x18 -> { fresh = false; reply(seq, 0x18, listOf(10)) }
                0x17 -> { fresh = false; reply(seq, 0x17, listOf(0xFF, 0xE2)) }
                0x15 -> { fresh = false; val i = d[6].toInt(); stale = i; bank()[i].let { b -> reply(seq, 0x15, listOf(i and 255, (b[0] shr 8) and 255, b[0] and 255, (b[1] shr 8) and 255, b[1] and 255, (b[2] shr 8) and 255, b[2] and 255, b[3])) } }
                else -> null
            }
            return r?.takeIf(match)
        }
        fun equalsOriginal() = banks.all { (s, bs) -> bs.indices.all { bs[it].contentEquals(original.getValue(s)[it]) } }
        val selects: List<Int> get() = sent.filter { it[0] == 0xAA.toByte() && it[4] == 0x16.toByte() }.map { it[6].toInt() and 255 }
        val bandWrites: Int get() = sent.count { it[0] == 0xAA.toByte() && it[4] == 0x15.toByte() }
    }

    private fun run(unit: FakeTiny, store: MemoryStore = MemoryStore()) = UnknownTest.run(tap, plan(), unit, store, "SNOWSKY TINY B", 0x0120)

    @Test fun `USER2 playing at a cold plug is found by its bank, tested on USER1 and left on USER2 with every bank as it was`() {
        val unit = FakeTiny(playing = 161, boot = 0)
        val store = MemoryStore()
        val out = run(unit, store)
        assertEquals(UnknownTest.Status.PASSED, out.status, out.reason)
        assertEquals(161, out.foundSlot)
        assertEquals(161, unit.playing); assertTrue(unit.equalsOriginal()); assertTrue(store.files.isEmpty())
        assertEquals(listOf(160, 161, 160, 161), unit.selects, "the scan (USER1 differs, USER2 is equal), then USER1 for the test, then back")
        assertTrue(unit.selects.none { it in 7..9 }, "never a slot that does not exist")
        assertEquals(2, unit.bandWrites, "the test band and its restore, on USER1 only")
        assertEquals(1, unit.settles, "the SnowSky exchange rules: quiet input before the first request")
    }

    @Test fun `the slot query after a band read is never trusted - the same query says 0 at the cold plug and 9 after the bands`() {
        val unit = FakeTiny(playing = 161, boot = 0)
        val read = UnknownRead.read(plan(), unit, fiioSnowsky = true)
        assertTrue(read.answered && read.slotStale)
        assertNull(read.slot, "left out of the report")
        assertTrue(read.notes.any { it.contains("active slot is not known") })
        assertNull(UnknownTest.offer(read, plan(), "SNOWSKY TINY B", 0x0120), "offered: the bank is whole")
        assertEquals(161, read.withSlot(161).slot); assertEquals("USER2", read.withSlot(161).slotLabel)
        // the JavaScript's way (a model that is not a SnowSky row) is unchanged: not complete, slot 0
        val js = UnknownRead.read(plan(), FakeTiny(playing = 161, boot = 0))
        assertFalse(js.complete); assertEquals(0, js.slot)
        // a stock preset and Close EQ answer correctly: the number is the slot
        val stock = UnknownRead.read(plan(), FakeTiny(playing = 3), fiioSnowsky = true)
        assertEquals(3, stock.slot); assertFalse(stock.slotStale)
        assertEquals(240, UnknownRead.read(plan(), FakeTiny(playing = 240), fiioSnowsky = true).slot)
    }

    @Test fun `stock preset 3 and Close EQ playing are left as they were`() {
        for (slot in listOf(3, 240, 0, 6)) {
            val unit = FakeTiny(playing = slot)
            val out = run(unit)
            assertEquals(UnknownTest.Status.PASSED, out.status, "slot $slot: ${out.reason}")
            assertEquals(slot, out.foundSlot)
            assertEquals(listOf(160, slot), unit.selects, "USER1 for the test, then back to $slot, no scan")
            assertEquals(slot, unit.playing); assertTrue(unit.equalsOriginal())
        }
    }

    @Test fun `USER1 and USER3 playing are found and left`() {
        for ((slot, scan) in listOf(160 to listOf(160), 162 to listOf(160, 161, 162))) {
            val unit = FakeTiny(playing = slot, boot = 9)
            val out = run(unit)
            assertEquals(UnknownTest.Status.PASSED, out.status, out.reason)
            assertEquals(slot, out.foundSlot)
            assertEquals(scan + listOf(160, slot), unit.selects)
            assertEquals(slot, unit.playing); assertTrue(unit.equalsOriginal())
            assertTrue(unit.selects.none { it in 7..9 })
        }
    }

    @Test fun `a bank that no USER slot holds is report only - the slot is not found, nothing is written, and it says so`() {
        val unit = FakeTiny(playing = 162, boot = 0, unsaved = true)
        val out = run(unit)
        assertEquals(UnknownTest.Status.SKIPPED, out.status)
        assertEquals(UnknownTest.FIIO_SLOT_UNKNOWN, out.reason)
        assertNull(out.foundSlot)
        assertEquals(0, unit.bandWrites)
        assertTrue(unit.selects.all { it in 160..162 })
    }

    @Test fun `the port going away after the move to USER1 leaves the backup, and the next attach restores the band and the slot`() {
        val unit = FakeTiny(playing = 161, boot = 0)
        val store = MemoryStore()
        // goes away after the select that names USER1 for the test (the scan's own selects come first)
        val gate = object : ProbePort by unit {
            var n = 0
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                val isSelect = wire[1] == 0xAA.toByte() && wire[5] == 0x16.toByte()
                val r = unit.exchange(wire, timeoutMs, match)
                if (isSelect && ++n == 3) unit.gone = true
                return r
            }
        }
        val out = UnknownTest.run(tap, plan(), gate, store, "SNOWSKY TINY B", 0x0120)
        assertEquals(UnknownTest.Status.ERROR, out.status)
        assertTrue(out.backupKept)
        assertEquals(160, unit.playing)
        // power-cycled: cold again, the slot query is stale; the restore never trusts it
        unit.gone = false
        val cold = FakeTiny(playing = unit.playing, boot = 9).also { c -> unit.banks.forEach { (s, b) -> c.banks[s] = b } }
        assertTrue(UnknownTest.restorePending(plan(), cold, store, "SNOWSKY TINY B", 0x0120))
        assertEquals(161, cold.playing)
        assertTrue(store.files.isEmpty())
        assertTrue(cold.banks.all { (s, bs) -> bs.indices.all { bs[it].contentEquals(unit.original.getValue(s)[it]) } }, "every bank is as it was")
        assertTrue(cold.selects.none { it in 7..9 })
    }

    @Test fun `a Tiny that raises the stored Q by 0_01 on every write - the restore is written once more with the difference taken off and ends equal to the backup`() {
        val unit = FakeTiny(playing = 161, boot = 0, qDrift = true)
        val out = run(unit)
        assertEquals(UnknownTest.Status.PASSED, out.status, out.reason)
        assertEquals(true, out.restoredMatch)
        assertTrue(unit.equalsOriginal(), "every bank, the Q of band 0 included, is exactly as it was")
        assertEquals(3, unit.bandWrites, "the test band, the restore, and one corrective restore write")
        assertEquals(161, unit.playing)
    }

    @Test fun `the write table refuses a select of 7, 8 or 9 whatever the context says, and a slot outside the row's list`() {
        val p = plan()
        fun crc8(b: IntArray): Int { var crc = 0; for (x in b) { crc = crc xor x; repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 } }; return crc }
        fun select(slot: Int): ByteArray {
            val f = intArrayOf(0xAA, 0x0A, 0, 0, 0x16, 1, slot)
            val all = f + crc8(f.copyOfRange(0, f.size)) + 0xEE
            return byteArrayOf(0x07) + ByteArray(63).also { r -> all.forEachIndexed { i, v -> r[i] = v.toByte() } }
        }
        // the CRC covers the bytes before it: aa 0a 00 seq 16 01 slot
        val ctx = UnknownWriteTable.Context(0x2972, 160, setOf(7, 8, 9, 3, 160, 161, 162, 240, 77))
        fun ok(slot: Int) = runCatching { UnknownWriteTable.validate(p.row, select(slot), ctx) }.isSuccess
        for (slot in listOf(7, 8, 9)) assertFalse(ok(slot), "slot $slot")
        for (slot in listOf(3, 160, 161, 162, 240)) assertTrue(ok(slot), "slot $slot")
        assertFalse(UnknownWriteTable.Context(0x2972, 160, setOf(160)).let { c -> runCatching { UnknownWriteTable.validate(p.row, select(3), c) }.isSuccess }, "not in the context's list")
    }
}
