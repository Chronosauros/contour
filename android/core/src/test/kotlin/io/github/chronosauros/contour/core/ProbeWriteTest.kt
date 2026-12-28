package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.UnknownWriteTable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The write test of a DAC Contour does not support ([UnknownTest], the Kotlin twin of `createVerifySession` in `docs/shared/webhid-probe.js`): the JS golden vectors, the restore after a lost reply and after
 * the port going away, the write table, and the FiiO slot that goes away and comes back. The golden sessions are written by `android/tools/catalog/gen_probe_golden.mjs` (`runSafeWriteTest` against simulated devices
 * that take writes): every report the JS driver sent, in order, what the device answered, and the verdict. The devices of the other tests here are small simulations of a WalkPlay and a FiiO.
 */
class ProbeWriteTest {
    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private fun u(b: Byte) = b.toInt() and 255

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    private val tap = UnknownTest.Consent.fromTap()

    // ---- the JS golden sessions ----------------------------------------------------------------------------------------------------------------------------

    @Test fun `the Kotlin write test sends the same reports in the same order as the JS createVerifySession for WalkPlay, Moondrop, KT Micro and FiiO, also after a failed read-back and a lost reply`() {
        val text = requireNotNull(javaClass.getResourceAsStream("/probe/golden-read.json")).bufferedReader().readText()
        val sessions = Json.parseToJsonElement(text).jsonObject.getValue("sessions").jsonArray.map { it.jsonObject }
        assertTrue(sessions.size >= 7)
        var compared = 0
        val differences = ArrayList<String>()
        val families = LinkedHashSet<String>()
        for (sc in sessions) {
            val name = sc.getValue("name").jsonPrimitive.content
            val vid = sc.getValue("vid").jsonPrimitive.int
            val plan = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, unhex(sc.getValue("descriptor").jsonPrimitive.content))), false, audioProtocols = listOf(0x20)), name)
            families += plan.family.label
            val exchanges = sc.getValue("exchanges").jsonArray.map { e -> unhex(e.jsonObject.getValue("tx").jsonPrimitive.content) to e.jsonObject.getValue("rx").takeIf { it !is JsonNull }?.jsonPrimitive?.content?.let(::unhex) }
            var next = 0
            val port = object : ProbePort {
                override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                    val data = wire.copyOfRange(1, wire.size)
                    val expected = exchanges.getOrNull(next)
                    next++
                    if (expected == null || !expected.first.contentEquals(data)) {
                        differences += "$name #${next - 1}: sent ${UnknownRead.hex(data)}, the JS sent ${expected?.let { UnknownRead.hex(it.first) } ?: "nothing"}"
                        return null
                    }
                    compared++
                    return expected.second?.takeIf(match)
                }
                override fun pause(ms: Long) {}
            }
            val store = MemoryStore()
            val outcome = UnknownTest.run(tap, plan, port, store, sc.getValue("productName").jsonPrimitive.content, sc.getValue("pid").jsonPrimitive.int)
            if (next != exchanges.size) differences += "$name: sent $next reports, the JS sent ${exchanges.size}"
            val verify = sc.getValue("verify").jsonObject
            assertEquals(verify.getValue("status").jsonPrimitive.content, outcome.status.word, "$name status")
            assertEquals(verify.getValue("readbackMatch").takeIf { it !is JsonNull }?.jsonPrimitive?.boolean, outcome.readbackMatch, "$name read-back")
            assertEquals(verify.getValue("restoredMatch").takeIf { it !is JsonNull }?.jsonPrimitive?.boolean, outcome.restoredMatch, "$name restored")
            // a confirmed restore leaves no backup on disk; one that is not confirmed leaves it for the next attach
            assertEquals(!outcome.passed && outcome.restoredMatch != true, outcome.backupKept, "$name backup kept")
            assertEquals(outcome.backupKept, store.files.isNotEmpty(), "$name saved backup")
        }
        println("probe write golden: ${families.size} families (${families.joinToString()}), ${sessions.size} sessions, $compared reports compared byte for byte, ${differences.size} differences")
        assertTrue(differences.isEmpty(), differences.joinToString("\n"))
        assertEquals(setOf("WalkPlay", "KT Micro", "FiiO"), families)
    }

    // ---- small simulated devices ---------------------------------------------------------------------------------------------------------------------------

    private val walkPlayDescriptor = unhex(
        "05 0c 09 01 a1 01 85 03 09 e9 09 ea 09 cd 09 cf 15 00 25 01 75 01 95 04 81 02 75 04 95 01 81 03 85 4b 06 01 ff 09 01 15 00 25 03 75 08 95 3f 81 03 " +
            "85 54 09 03 15 00 25 03 75 08 95 3f 81 03 85 4b 09 02 15 00 25 03 75 08 95 3f 91 02 85 54 09 04 15 00 25 03 75 08 95 3f 91 02 c0")
    private val fiioDescriptor = unhex("06 00 ff 09 01 a1 01 85 07 15 00 26 ff 00 75 08 95 3f 09 01 81 02 09 02 91 02 c0")
    private val ktDescriptor = unhex(
        "05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 06 01 ff 85 4b 75 08 95 0a 09 01 81 03 " +
            "95 0a 09 02 91 02 85 54 75 08 95 0a 09 03 81 03 95 0a 09 04 91 02 c0")

    /** A WalkPlay (the Protocol Micro's frames) with 5 bands. [lostAfterWrite]: after a band write it stops answering the band reads; [goneAfterWrite]: after it the port throws on everything. */
    private class FakeWalkPlay(var lostAfterWrite: Boolean = false, var goneAfterWrite: Boolean = false) : ProbePort {
        val bands = Array(5) { i ->
            ByteArray(63).also { r ->
                byteArrayOf(0x80.toByte(), 9, 0x18, 0, i.toByte(), 0, 0).copyInto(r)
                for (k in 0 until 20) r[7 + k] = (i * 7 + k * 3 + 1).toByte()
                val f = 100 * (i + 1); r[27] = f.toByte(); r[28] = (f shr 8).toByte(); r[29] = 0xB6.toByte(); r[31] = (i * 64).toByte(); r[33] = 2
            }
        }
        val original = bands.map { it.copyOf() }
        val sent = ArrayList<ByteArray>()
        var dead = false
        var gone = false
        val bandWrites: Int get() = sent.count { it[0] == 1.toByte() && it[1] == 9.toByte() }

        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            if (gone) throw IOException("USB device gone")
            val d = wire.copyOfRange(1, wire.size)
            sent += d
            if (d[0] == 1.toByte()) {
                if (d[1] == 9.toByte()) {
                    d.copyOfRange(7, 37).copyInto(bands[d[4].toInt()], 7)
                    if (lostAfterWrite) dead = true
                    if (goneAfterWrite) gone = true
                }
                return null
            }
            val r = when (d[1].toInt()) {
                0x0C -> ByteArray(63).also { byteArrayOf(0x80.toByte(), 0x0C, 0, 0x30, 0x2E, 0x32).copyInto(it) }
                0x03 -> ByteArray(63).also { byteArrayOf(0x80.toByte(), 3, 0, 0, 0xFD.toByte()).copyInto(it) }
                0x09 -> if (dead || d[4] !in 0..4) null else bands[d[4].toInt()].copyOf()
                else -> null
            }
            return r?.takeIf(match)
        }
        override fun pause(ms: Long) {}
        fun bandsEqualOriginal() = bands.indices.all { bands[it].contentEquals(original[it]) }
    }

    private fun walkPlayPlan() = assertNotNull(UnknownProbe.plan(0x3302, listOf(UnknownProbe.Hid(3, walkPlayDescriptor)), false, audioProtocols = listOf(0x20)))

    @Test fun `a lost reply after the test write and the port going away both end in a restore or in a saved backup that the next attach restores`() {
        val plan = walkPlayPlan()

        // 1. the DAC stops answering the band reads after the test write: the restore is tried twice, cannot be confirmed, the backup stays saved
        val lost = FakeWalkPlay(lostAfterWrite = true)
        val store = MemoryStore()
        val steps = ArrayList<UnknownTest.Step>()
        val a = UnknownTest.run(tap, plan, lost, store, "Test WalkPlay", 0x4362) { steps += it }
        assertEquals(UnknownTest.Status.RESTORE_MISMATCH, a.status)
        assertTrue(a.backupKept)
        assertEquals(1 + 2, lost.bandWrites, "the test write and two tries of the restore")
        assertEquals(1, store.files.size)
        assertEquals(listOf(UnknownTest.Step.BACKUP_SAVED, UnknownTest.Step.TEST_SENT), steps, "YOUR EQ IS BACK is not claimed")
        // the DAC is attached again and answers: the restore runs first, the backup is deleted, band 0 is the original
        lost.dead = false; lost.lostAfterWrite = false
        // UAC 1.0 or no class-1 interface: a read is still possible, neither test nor restore may send a frame.
        for (protocols in listOf(listOf(0), emptyList())) {
            val blocked = assertNotNull(UnknownProbe.plan(0x3302, listOf(UnknownProbe.Hid(3, walkPlayDescriptor)), false, audioProtocols = protocols))
            val read = UnknownRead.read(blocked, lost)
            assertTrue(read.answered)
            assertEquals("WalkPlay requires UAC 2.0", UnknownTest.offer(read, blocked, "Test WalkPlay", 0x4362))
            val before = lost.sent.size
            val skipped = UnknownTest.run(tap, blocked, lost, store, "Test WalkPlay", 0x4362)
            assertEquals(UnknownTest.Status.SKIPPED, skipped.status)
            val usb = UnknownReport.Usb(0x3302, 0x4362, "Test WalkPlay", null, null, "HID", emptyList())
            val report = UnknownReport.payload(usb, UnknownReport.Env("Phone", "16", 36, "1.9.8", "beta"),
                UnknownProbe.Outcome(emptyList(), blocked, read), test = skipped)
            val notes = report.getValue("probe").jsonObject.getValue("notes").jsonArray
            assertEquals(1, notes.count { it.jsonPrimitive.content.contains("UAC 2.0") })
            assertFalse(UnknownTest.restorePending(blocked, lost, store, "Test WalkPlay", 0x4362))
            assertEquals(before, lost.sent.size)
            assertEquals(1, store.files.size)
        }
        assertTrue(UnknownTest.restorePending(plan, lost, store, "Test WalkPlay", 0x4362))
        assertTrue(store.files.isEmpty())
        assertTrue(lost.bandsEqualOriginal())

        // 2. the port goes away in the middle (after the test write): everything throws, nothing can be confirmed, the backup stays saved
        val gone = FakeWalkPlay(goneAfterWrite = true)
        val store2 = MemoryStore()
        val b = UnknownTest.run(tap, plan, gone, store2, "Test WalkPlay", 0x4362)
        assertEquals(UnknownTest.Status.ERROR, b.status)
        assertTrue(b.backupKept)
        assertEquals(1, store2.files.size)
        assertFalse(gone.bandsEqualOriginal(), "the DAC still holds the test band")
        // it is attached again: restore first
        gone.gone = false; gone.goneAfterWrite = false
        assertTrue(UnknownTest.restorePending(plan, gone, store2, "Test WalkPlay", 0x4362))
        assertTrue(store2.files.isEmpty())
        assertTrue(gone.bandsEqualOriginal())
        // nothing is owed for a DAC with no saved backup, and another DAC's backup is not touched
        assertTrue(UnknownTest.restorePending(plan, gone, store2, "Test WalkPlay", 0x4362))
        assertTrue(UnknownTest.pending(store2, UnknownTest.keyOf(0x3302, 0x1111, "Another DAC")) == null)
    }

    @Test fun `restorePending leaves a band that someone else changed alone`() {
        val plan = walkPlayPlan()
        val dac = FakeWalkPlay(lostAfterWrite = true)
        val store = MemoryStore()
        UnknownTest.run(tap, plan, dac, store, "Test WalkPlay", 0x4362)
        assertEquals(1, store.files.size)
        // the DAC was power-cycled and the person set band 0 with another tool: it holds neither the test band nor the original
        dac.dead = false; dac.lostAfterWrite = false
        dac.bands[0][27] = 0x55; dac.bands[0][28] = 0x01
        val before = dac.bands[0].copyOf()
        val writesBefore = dac.bandWrites
        assertTrue(UnknownTest.restorePending(plan, dac, store, "Test WalkPlay", 0x4362))
        assertTrue(store.files.isEmpty(), "nothing is owed, the backup is dropped")
        assertEquals(writesBefore, dac.bandWrites, "no write frame was sent")
        assertTrue(dac.bands[0].contentEquals(before), "band 0 is as the person left it")
    }

    // ---- the write table -----------------------------------------------------------------------------------------------------------------------------------

    @Test fun `a frame outside the write table is refused`() {
        fun crc8(b: IntArray): Int { var crc = 0; for (x in b) { crc = crc xor x; repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 } }; return crc }
        fun frame(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        fun ok(p: UnknownProbe.Plan, data: ByteArray, ctx: UnknownWriteTable.Context): Boolean =
            runCatching { UnknownWriteTable.validate(p.row, byteArrayOf(p.row.reportId.toByte()) + data.copyOf(p.outputRawBytes - 1), ctx) }.isSuccess

        // WalkPlay and Moondrop: only the band-0 write (the slot of the backup, the right length byte, a type 1-5) and the RAM apply
        for (vid in listOf(0x3302, 0x35D8)) {
            val p = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, walkPlayDescriptor)), false, audioProtocols = listOf(0x20)))
            val moondrop = vid == 0x35D8
            val ctx = UnknownWriteTable.Context(vid, 7)
            fun band(index: Int = 0, len: Int = if (moondrop) 0x21 else 0x18, type: Int = 2, slot: Int = 7): ByteArray = ByteArray(37).also { it[0] = 1; it[1] = 9; it[2] = len.toByte(); it[4] = index.toByte(); it[33] = type.toByte(); it[35] = slot.toByte() }
            assertTrue(ok(p, band(), ctx))
            assertTrue(ok(p, frame(1, 0x0A, 4, 0, 0, 0xFF, 0xFF, 0), ctx))
            assertFalse(ok(p, band(index = 1), ctx), "band 1")
            assertFalse(ok(p, band(slot = 8), ctx), "another slot than the backup's")
            assertFalse(ok(p, band(type = 0), ctx)); assertFalse(ok(p, band(type = 6), ctx))
            assertFalse(ok(p, band(len = if (moondrop) 0x18 else 0x21), ctx), "the other length byte")
            assertFalse(ok(p, frame(1, 0x0A, 4, 0, 0, 0xFF, 0xFF, 1), ctx), "an apply with another byte")
            for (cmd in 0..255) if (cmd != 9 && cmd != 0x0A) assertFalse(ok(p, frame(1, cmd, 0, 0, 0, 0), ctx), "01 %02X".format(cmd))
            for (op in 0..255) if (op != 1) assertFalse(ok(p, band().also { it[0] = op.toByte() }, ctx), "op %02X".format(op))
            // a Moondrop never writes a slot below 7 (factory presets), another WalkPlay does
            assertEquals(!moondrop, ok(p, band(slot = 3), UnknownWriteTable.Context(vid, 3)))
            assertEquals(!moondrop, ok(p, frame(1, 0x0A, 4, 0, 0, 0xFF, 0xFF, 0), UnknownWriteTable.Context(vid, 3)))
            // report 0x54 is never sent, whatever the data
            assertFailsWith<IllegalArgumentException> { UnknownWriteTable.validate(p.row, byteArrayOf(0x54) + band().copyOf(63), ctx) }
        }

        // KT Micro: op 0x57 on registers 0x26 and 0x27 only (never the save 0x53, the clear 0x43, the switch 0x24, the gains 0x66 and 0x3B)
        val kt = assertNotNull(UnknownProbe.plan(0x31B2, listOf(UnknownProbe.Hid(3, ktDescriptor)), false))
        val kctx = UnknownWriteTable.Context(0x31B2, 0)
        assertEquals(listOf(0x26, 0x27), (0..255).filter { r -> ok(kt, frame(r, 0, 0, 0, 0x57, 0, 1, 2, 3, 4), kctx) })
        assertEquals(listOf(0x57), (0..255).filter { op -> ok(kt, frame(0x26, 0, 0, 0, op, 0, 1, 2, 3, 4), kctx) })

        // FiiO: the band-0 write on a USER slot and the select of a slot the test may select; never 0x21, never a stock preset, never Close EQ
        val fiio = assertNotNull(UnknownProbe.plan(0x2972, listOf(UnknownProbe.Hid(3, fiioDescriptor)), false))
        fun fiioFrame(cmd: Int, data: List<Int>, header: Int = 0xAA, bump: Int = 0): ByteArray {
            val body = intArrayOf(header, if (header == 0xAA) 0x0A else 0x0B, 0, 9, cmd, data.size) + data.toIntArray()
            return (body + ((crc8(body) + bump) and 255) + 0xEE).map { it.toByte() }.toByteArray()
        }
        val bandData = listOf(0, 0xFF, 0xF6, 3, 0xE8, 0, 100, 0)
        val fctx = UnknownWriteTable.Context(0x2972, 160, setOf(160, 3))
        assertEquals(listOf(0x15), (0..255).filter { cmd -> cmd != 0x16 && (ok(fiio, fiioFrame(cmd, bandData), fctx) || ok(fiio, fiioFrame(cmd, listOf(160)), fctx) || ok(fiio, fiioFrame(cmd, emptyList()), fctx)) })
        assertTrue(ok(fiio, fiioFrame(0x16, listOf(160)), fctx)); assertTrue(ok(fiio, fiioFrame(0x16, listOf(3)), fctx))
        assertEquals(listOf(3, 160), (0..255).filter { s -> ok(fiio, fiioFrame(0x16, listOf(s)), fctx) })
        assertFalse(ok(fiio, fiioFrame(0x21, listOf(1, 0)), fctx), "factory reset")
        assertFalse(ok(fiio, fiioFrame(0x15, bandData, bump = 1), fctx), "a bad CRC")
        assertFalse(ok(fiio, fiioFrame(0x15, listOf(1) + bandData.drop(1)), fctx), "band 1")
        assertFalse(ok(fiio, fiioFrame(0x15, bandData, header = 0xBB), fctx), "a read header")
        for (slot in listOf(0, 3, 6, 8, 9, 10, 11, 240, 170)) assertFalse(ok(fiio, fiioFrame(0x15, bandData), UnknownWriteTable.Context(0x2972, slot, setOf(160))), "a band write to slot $slot")
        assertTrue(ok(fiio, fiioFrame(0x15, bandData), UnknownWriteTable.Context(0x2972, 7)) && ok(fiio, fiioFrame(0x15, bandData), UnknownWriteTable.Context(0x2972, 169)))

        // Moondrop gen 1 has no write at all
        val gen1 = assertNotNull(UnknownProbe.plan(0x35D8, listOf(UnknownProbe.Hid(3, unhex("05 0c 09 01 a1 01 85 01 15 00 26 ff 00 09 00 75 08 95 3d 91 02 09 00 81 02 c0 05 0c 09 01 a1 01 85 02 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 c0"))), false))
        assertFalse(ok(gen1, frame(0, 0x0D, 0, 0x5A, 0, 0, 0x23, 0x2D, 0xB3, 0x5A, 0, 0, 0), UnknownWriteTable.Context(0x35D8, 0)))
        assertFalse(ok(gen1, frame(0, 0x0D, 0, 0xDC, 0, 0, 0x23, 0x2D, 0xB3, 0xFF, 0, 0, 0), UnknownWriteTable.Context(0x35D8, 0)))

        // the port's gate: a write frame passes only while the test runs (the plan carries its context), a read frame always, and a write never reaches the device through the read path
        val p = walkPlayPlan()
        val wf = p.wireWrite(frame(1, 0x0A, 4, 0, 0, 0xFF, 0xFF, 0), UnknownWriteTable.Context(0x3302, 0))
        assertFailsWith<IllegalArgumentException> { p.gate(wf) }
        p.writeContext = UnknownWriteTable.Context(0x3302, 0)
        p.gate(wf)
        p.writeContext = null
        assertFailsWith<IllegalArgumentException> { p.wire(frame(1, 0x0A, 4, 0, 0, 0xFF, 0xFF, 0)) }
        assertFailsWith<IllegalArgumentException> { p.wireWrite(frame(0x80, 0x0C, 0), UnknownWriteTable.Context(0x3302, 0)) }
    }

    // ---- FiiO: the slot goes away and comes back ----------------------------------------------------------------------------------------------------------

    /** A FiiO with 5 bands in each of its banks (stock preset 3 and USER 160-162 as a SnowSky Tiny B), on bank [slot]. A select moves [slot]; writes go to the bank it is on. */
    private class FakeFiio(var slot: Int = 3, var ignoreSelect: Boolean = false, var goneAfterSelect: Boolean = false) : ProbePort {
        val banks = (listOf(3, 160, 161, 162)).associateWith { s -> Array(5) { i -> intArrayOf(0, 100 * (i + 1) + s, 100, 0) } }.toMutableMap()
        val original = banks.mapValues { e -> e.value.map { it.copyOf() } }
        val sent = ArrayList<ByteArray>()
        var gone = false
        fun crc8(b: IntArray): Int { var crc = 0; for (x in b) { crc = crc xor x; repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 } }; return crc }
        private fun reply(seq: Int, cmd: Int, data: List<Int>): ByteArray {
            val f = intArrayOf(0xBB, 0x0B, 0, seq, cmd, data.size) + data.toIntArray()
            return ByteArray(63).also { r -> (f + crc8(f) + 0xEE).forEachIndexed { i, v -> r[i] = v.toByte() } }
        }
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            if (gone) throw IOException("USB device gone")
            val d = wire.copyOfRange(1, wire.size)
            sent += d
            val seq = d[3].toInt() and 255; val cmd = d[4].toInt() and 255
            val r: ByteArray? = if (d[0] == 0xAA.toByte()) {
                when (cmd) {
                    0x16 -> { if (!ignoreSelect) slot = d[6].toInt() and 255; if (goneAfterSelect) gone = true; d.copyOf(63) }
                    0x15 -> {
                        val i = d[6].toInt(); val g = ((d[7].toInt() and 255) shl 8) or (d[8].toInt() and 255)
                        banks.getValue(slot)[i] = intArrayOf(if (g > 32767) g - 65536 else g, ((d[9].toInt() and 255) shl 8) or (d[10].toInt() and 255), ((d[11].toInt() and 255) shl 8) or (d[12].toInt() and 255), d[13].toInt() and 255)
                        d.copyOf(63)
                    }
                    else -> null
                }
            } else when (cmd) {
                0x16 -> reply(seq, 0x16, listOf(slot))
                0x18 -> reply(seq, 0x18, listOf(5))
                0x17 -> reply(seq, 0x17, listOf(0xFF, 0xE2))
                0x15 -> banks.getValue(slot)[d[6].toInt()].let { b -> reply(seq, 0x15, listOf(d[6].toInt() and 255, (b[0] shr 8) and 255, b[0] and 255, (b[1] shr 8) and 255, b[1] and 255, (b[2] shr 8) and 255, b[2] and 255, b[3])) }
                else -> null
            }
            return r?.takeIf(match)
        }
        override fun pause(ms: Long) {}
        fun equalsOriginal() = banks.all { (s, bs) -> bs.indices.all { bs[it].contentEquals(original.getValue(s)[it]) } }
        val writes: Int get() = sent.count { it[0] == 0xAA.toByte() }
        val bandWrites: Int get() = sent.count { it[0] == 0xAA.toByte() && it[4] == 0x15.toByte() }
    }

    private fun fiioPlan() = assertNotNull(UnknownProbe.plan(0x2972, listOf(UnknownProbe.Hid(3, fiioDescriptor)), false))

    @Test fun `FiiO on a stock preset goes to USER1, tests there, restores, and comes back to the original slot, for a model in the table only`() {
        val plan = fiioPlan()
        // a model in the table: stock preset 3 -> USER1 (160) -> test -> restore -> 3
        val dac = FakeFiio(slot = 3)
        val store = MemoryStore()
        val steps = ArrayList<UnknownTest.Step>()
        val out = UnknownTest.run(tap, plan, dac, store, "SNOWSKY TINY B", 0x0120) { steps += it }
        assertEquals(UnknownTest.Status.PASSED, out.status)
        assertEquals(3, dac.slot, "back on the slot it was found on")
        assertTrue(dac.equalsOriginal(), "every bank is as it was")
        assertTrue(store.files.isEmpty())
        val selects = dac.sent.filter { it[0] == 0xAA.toByte() && it[4] == 0x16.toByte() }.map { it[6].toInt() and 255 }
        assertEquals(listOf(160, 3), selects, "USER1, then the original slot")
        assertEquals(listOf(UnknownTest.Step.BACKUP_SAVED, UnknownTest.Step.TEST_SENT, UnknownTest.Step.RESTORED), steps)
        assertEquals(2, dac.bandWrites, "the test band and its restore, on USER1 only")
        // a model that is not in the table stays report only: nothing is written, the slot is not moved
        val other = FakeFiio(slot = 3)
        val o2 = UnknownTest.run(tap, plan, other, MemoryStore(), "FIIO NEW MODEL", 0x0121)
        assertEquals(UnknownTest.Status.SKIPPED, o2.status)
        assertEquals(UnknownTest.FIIO_MODEL_UNKNOWN, o2.reason)
        assertEquals(0, other.writes)
        // a USER slot number the query gives is not trusted either (the SnowSky rule: only a stock preset or Close EQ is taken from it): the banks are read to find the slot, then it is tested and left as it was
        val onUser = FakeFiio(slot = 161)
        val o3 = UnknownTest.run(tap, plan, onUser, MemoryStore(), "SNOWSKY TINY B", 0x0120)
        assertEquals(UnknownTest.Status.PASSED, o3.status)
        assertEquals(listOf(160, 161, 160, 161), onUser.sent.filter { it[0] == 0xAA.toByte() && it[4] == 0x16.toByte() }.map { it[6].toInt() and 255 }, "the scan (USER1 differs, USER2 is equal), USER1 for the test, back to USER2")
        assertEquals(161, onUser.slot)
        assertTrue(onUser.equalsOriginal())
        // the port goes away right after the DAC was moved to USER1: the backup (and the slot it was on) stays saved; attached again, it comes back to the slot it was on
        val away = FakeFiio(slot = 3, goneAfterSelect = true)
        val store2 = MemoryStore()
        val o4 = UnknownTest.run(tap, plan, away, store2, "SNOWSKY TINY B", 0x0120)
        assertEquals(UnknownTest.Status.ERROR, o4.status)
        assertTrue(o4.backupKept)
        assertEquals(160, away.slot, "left on USER1")
        away.gone = false; away.goneAfterSelect = false
        assertTrue(UnknownTest.restorePending(plan, away, store2, "SNOWSKY TINY B", 0x0120))
        assertEquals(3, away.slot)
        assertTrue(store2.files.isEmpty())
        assertTrue(away.equalsOriginal())
        // a DAC that does not switch back: not confirmed, the backup stays
        val stuck = FakeFiio(slot = 3)
        val store3 = MemoryStore()
        val sp = object : ProbePort by stuck {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                if (wire[1] == 0xAA.toByte() && wire[5] == 0x16.toByte() && wire[7] == 3.toByte()) stuck.ignoreSelect = true
                return stuck.exchange(wire, timeoutMs, match)
            }
        }
        val o5 = UnknownTest.run(tap, plan, sp, store3, "SNOWSKY TINY B", 0x0120)
        assertTrue(o5.backupKept)
        assertEquals(1, store3.files.size)
    }

    // ---- the compared bytes of the report -------------------------------------------------------------------------------------------------------------------

    /** A KT Micro register store. [silentAfterRestore]: the reads after the restore get no answer. */
    private class FakeKt(first: Int, second: Int, enable: Int, private val silentAfterRestore: Boolean = false) : ProbePort {
        private val regs = HashMap<Int, ByteArray>()
        private var writes = 0
        init {
            for (r in 0x24..0x40) regs[r] = byteArrayOf(0, 0, 0xE8.toByte(), 3)
            for (r in listOf(0x27, 0x29, 0x2B, 0x2D, 0x2F, 0x36, 0x38, 0x3A, 0x3C, 0x3F)) regs[r] = byteArrayOf(0xC6.toByte(), 2, 0, 0)
            regs[first] = byteArrayOf(0x14, 0, 0x2C, 1)
            regs[second] = byteArrayOf(0xC6.toByte(), 2, 0, 0)
            regs[enable] = byteArrayOf(3, 0, 0, 0)
            regs[4] = "V01.".encodeToByteArray()
            regs[0x66] = ByteArray(4)
            regs[1] = ByteArray(4)
        }
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            val d = wire.copyOfRange(1, 11)
            val reg = d[0].toInt()
            if (d[4] == 0x57.toByte()) {
                writes++
                regs[reg] = d.copyOfRange(6, 10)
                byteArrayOf(3, 0, 0, 0).copyInto(d, 6)
            } else {
                if (silentAfterRestore && writes > 2) return null
                regs.getValue(reg).copyInto(d, 6)
            }
            // Bytes after the ten documented ones must not reach the report.
            return d.copyOf(63).also { it[40] = 0x55 }.takeIf(match)
        }
        override fun pause(ms: Long) {}
    }

    @Test fun `the test keeps the compared band frames of KT Micro and FiiO, and those of WalkPlay stay as they were`() {
        for ((pid, name, layout) in listOf(
            Triple(0x0117, "Allegro Nano", Triple(0x26, 0x27, 0x24)),
            Triple(0x3016, "Kiwi Ears S-Link", Triple(0x37, 0x38, 0x34)),
        )) {
            val (a, b, enable) = layout
            val plan = assertNotNull(UnknownProbe.plan(0x31B2, listOf(UnknownProbe.Hid(3, ktDescriptor)), false, pid, kt3016Tester = true, productName = name))
            val out = UnknownTest.run(tap, plan, FakeKt(a, b, enable), MemoryStore(), name, pid)
            assertEquals(UnknownTest.Status.PASSED, out.status, "$name ${out.reason}")
            fun step(op: Int, first: String, second: String) = "%02x000000%02x00%s%02x000000%02x00%s".format(a, op, first, b, op, second)
            val original = step(0x52, "14002c01", "c6020000")
            assertEquals(mapOf(
                "before" to original, "test" to step(0x57, "f6ffe803", "e8030000"), "back" to step(0x52, "f6ffe803", "e8030000"),
                "restore" to step(0x57, "14002c01", "c6020000"), "restored" to original,
            ), out.comparison, name)
            // a read without an answer is left out, never filled in
            val silent = UnknownTest.run(tap, plan, FakeKt(a, b, enable, silentAfterRestore = true), MemoryStore(), name, pid)
            assertFalse(silent.passed)
            assertEquals(setOf("before", "test", "back", "restore"), silent.comparison.keys, name)
        }

        val tiny = FakeFiio(slot = 161)
        val fiio = UnknownTest.run(tap, fiioPlan(), tiny, MemoryStore(), "SNOWSKY TINY B", 0x0120)
        assertTrue(fiio.passed)
        val writes = tiny.sent.filter { it[0] == 0xAA.toByte() && it[4] == 0x15.toByte() }.map { it.copyOf(16).toHexString() }
        assertEquals(writes, listOf(fiio.comparison["test"], fiio.comparison["restore"]))
        fun registers(key: String) = fiio.comparison.getValue(key).also { assertEquals(32, it.length) }.substring(12, 28)
        // band 0 of USER1, where the test ran: 0.0 dB, 260 Hz, Q 1.00, PEAK
        assertEquals("0000000104006400", registers("before"))
        assertEquals("00fff603e8006400", registers("test"))
        assertEquals(registers("test"), registers("back"))
        assertEquals(registers("before"), registers("restore"))
        assertEquals(registers("before"), registers("restored"))

        val wp = FakeWalkPlay()
        val old = UnknownTest.run(tap, walkPlayPlan(), wp, MemoryStore(), "Test WalkPlay", 0x4362)
        val sent = wp.sent.filter { it[0] == 1.toByte() && it[1] == 9.toByte() }.map { it.copyOf(37).toHexString() }
        val before = wp.original[0].copyOf(36).toHexString()
        assertEquals(listOf("before", "test", "back", "restore", "restored"), old.comparison.keys.toList())
        assertEquals(listOf(before, sent[0], before.take(14) + sent[0].substring(14, 72), sent[1], before), old.comparison.values.toList())

        // nothing written, nothing compared
        assertTrue(UnknownTest.run(tap, fiioPlan(), FakeFiio(slot = 3), MemoryStore(), "FIIO NEW MODEL", 0x0121).comparison.isEmpty())
    }
}
