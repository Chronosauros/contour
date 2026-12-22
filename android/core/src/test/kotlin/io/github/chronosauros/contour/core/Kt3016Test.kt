package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import io.github.chronosauros.contour.core.native.FamilyDevices
import io.github.chronosauros.contour.core.native.FamilySettings
import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.KtFixtures
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.UnknownWriteTable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The KT units whose registers 0x24-0x2F hold text: the Kiwi Ears S-Link (31B2:3016, https://github.com/Chronosauros/contour/issues/28, chip KT_3016L: switch 0x34, bands out of order from 0x35) behind [UnknownProbe.kt3016Enabled], and the Tangzu HE-ZBSM
 * (3302:232D, issue 30) behind [UnknownProbe.ktTextReadEnabled]. The registers 0x24-0x2F, 0x01 are those of the reports (a reply ends at its last non-zero byte); the bands under the S-Link's map are made up, rising and plausible, as the registers of its switch.
 * The switches are given to the plan and to `forAdded` as parameters, so both of their values are tested whatever the build has.
 */
class Kt3016Test {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private val descriptor = unhex(
        "05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 06 01 ff 85 4b 75 08 95 0a 09 01 81 03 " +
            "95 0a 09 02 91 02 85 54 75 08 95 0a 09 03 81 03 95 0a 09 04 91 02 c0")
    private val tap = UnknownTest.Consent.fromTap()
    private val slinkName = "Kiwi Ears S-Link"
    private val peak = Profile("id", "t", bands = listOf(Band("a", FilterType.PEAK, 200.0, 2.0, 1.0), Band("b", FilterType.PEAK, 800.0, -3.0, 1.0), Band("c", FilterType.PEAK, 3000.0, 1.5, 2.0)), preampDb = 0.0, createdAt = 0, updatedAt = 0)

    private fun plan(vid: Int, pid: Int, kt3016: Boolean, textRead: Boolean) = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, descriptor)), false, pid, kt3016Tester = kt3016, ktTextReadTester = textRead))

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    /** A KT unit as a register store, for the check ([ProbePort]) and for the app's session ([NativePort]); it keeps every register it was written and every SAVE. */
    private class KtUnit(val regs: HashMap<Int, ByteArray>) : ProbePort, NativePort {
        override val deviceKey = "kt"
        val written = ArrayList<Int>()
        var saves = 0
        var killAfterWrites = Int.MAX_VALUE
        private fun answer(d: ByteArray, matches: (ByteArray) -> Boolean): ByteArray? {
            val reg = d[0].toInt() and 255
            val out = d.copyOf()
            if ((d[4].toInt() and 255) == KtMicroCodec.WRITE) {
                if (written.size >= killAfterWrites) throw java.io.IOException("USB device gone")
                written += reg; regs[reg] = d.copyOfRange(6, 10); byteArrayOf(3, 0, 0, 0).copyInto(out, 6)
            } else (regs[reg] ?: return null).copyInto(out, 6)
            return out.takeIf(matches)
        }
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? = answer(wire.copyOfRange(1, wire.size), match)
        override fun pause(ms: Long) {}
        override fun guard() {}
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray = answer(payload, matches) ?: throw java.io.IOException("no answer")
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) { if ((payload[4].toInt() and 255) == KtMicroCodec.SAVE) saves++ }
        fun snapshot() = regs.mapValues { it.value.copyOf() }
    }

    private fun regsOf(vararg pairs: Pair<Int, String>) = HashMap<Int, ByteArray>().also { m -> for ((r, v) in pairs) m[r] = unhex(v).copyOf(4) }

    /** The S-Link of issue 28: 0x24 "2026", 0x26 "0935", 0x2C-0x2F "Kiwi Ears S-Link", 0x01 = 00 03, 0x04 and 0x66 empty; the switch 0x34 and the bands under the map made up (100, 400, 1500, 4000 and 10000 Hz, Q 0.707); 0x3E holds a value nobody may change. */
    private fun sLink(switch: Int = 0) = KtUnit(regsOf(
        0x24 to "32 30 32 36", 0x26 to "30 39 33 35", 0x27 to "", 0x28 to "", 0x29 to "", 0x2A to "", 0x2B to "", 0x2C to "4B 69 77 69", 0x2D to "20 45 61 72", 0x2E to "73 20 53 2D", 0x2F to "4C 69 6E 6B",
        0x04 to "", 0x66 to "", 0x01 to "00 03",
        0x34 to "%02X".format(switch), 0x37 to "00 00 64 00", 0x38 to "C3 02", 0x3B to "00 00 90 01", 0x3C to "C3 02", 0x3D to "00 00 DC 05", 0x3F to "C3 02", 0x39 to "00 00 A0 0F", 0x3A to "C3 02", 0x35 to "00 00 10 27", 0x36 to "C3 02",
        0x3E to "AA BB CC DD",
    ))

    /** The HE-ZBSM of issue 30: "3302", "2605", "15", "HE-Z", "BSM" in 0x24-0x2F; what 0x34-0x3F hold is made up. */
    private fun heZbsm() = KtUnit(regsOf(
        0x24 to "33 33 30 32", 0x26 to "32 36 30 35", 0x27 to "31 35", 0x28 to "", 0x29 to "", 0x2A to "", 0x2B to "", 0x2C to "48 45 2D 5A", 0x2D to "42 53 4D", 0x2E to "", 0x2F to "",
        0x04 to "", 0x66 to "", 0x01 to "00 03",
    ).also { m -> for (r in 0x34..0x3F) m[r] = byteArrayOf(r.toByte(), 0, 0, 0) })

    private fun ops(read: UnknownRead.Result) = read.frames.map { it.op }

    @Test fun `the S-Link is read at the registers of its map, the text of 0x24-0x2F stays in the frames and is no band, and TEST EQ writes band 0 at 0x37 and 0x38 only and puts it back`() {
        val unit = sLink(); val original = unit.snapshot()
        val plan = plan(0x31B2, 0x3016, kt3016 = true, textRead = true)
        val read = UnknownRead.read(plan, unit)
        assertEquals(listOf(100L, 400L, 1500L, 4000L, 10000L), read.bands.map { it.f }); assertTrue(read.complete); assertEquals(5, read.bandCount)
        val asked = ops(read)
        for (r in listOf(0x24) + (0x26..0x2F) + (0x34..0x3D) + 0x3F) assertTrue("REG_%02X".format(r) in asked, "REG_%02X".format(r))
        assertFalse("REG_3E" in asked, "0x3E is never touched")
        assertEquals("4B 69 77 69", read.frames.single { it.op == "REG_2C" }.rxHex.removePrefix("2C 00 00 00 52 00 ").trim())
        assertTrue(unit.written.isEmpty())
        assertNull(UnknownTest.offer(read, plan, slinkName, 0x3016))
        val store = MemoryStore()
        val out = UnknownTest.run(tap, plan, unit, store, slinkName, 0x3016)
        assertTrue(out.passed, out.reason ?: out.status.name)
        assertTrue(unit.written.isNotEmpty() && unit.written.all { it == 0x37 || it == 0x38 }, "the test writes ${unit.written}")
        assertTrue(store.files.isEmpty())
        assertTrue(unit.snapshot().all { (r, v) -> v.contentEquals(original.getValue(r)) }, "every register is as it was")
        // a test cut short and put back later: the link dies after the two registers of band 0, the backup stays, restorePending puts it back
        val dying = sLink().also { it.killAfterWrites = 2 }; val kept = MemoryStore()
        val cut = UnknownTest.run(tap, plan, dying, kept, slinkName, 0x3016)
        assertTrue(cut.backupKept); assertEquals(1, kept.files.size)
        assertEquals(listOf(0xF6, 0xFF, 0xE8, 0x03), dying.regs.getValue(0x37).map { it.toInt() and 255 }, "the test band is on band 0 of the map")
        dying.killAfterWrites = Int.MAX_VALUE
        assertTrue(UnknownTest.restorePending(plan, dying, kept, slinkName, 0x3016))
        assertTrue(kept.files.isEmpty()); assertTrue(dying.written.all { it == 0x37 || it == 0x38 })
        assertTrue(dying.snapshot().all { (r, v) -> v.contentEquals(original.getValue(r)) }, "every register is as it was")
    }

    @Test fun `the S-Link is added with the KT_3016L map and takes a send, a switch change and the switch row on its own registers, no frame below 0x34 and none to 0x3E`() {
        val plan = plan(0x31B2, 0x3016, kt3016 = true, textRead = true)
        val read = UnknownRead.read(plan, sLink())
        // no rate is known for this product: report only without the tone probe, 24000 Hz assumed with it
        assertNull(AddedDacs.templateFor(read, plan, slinkName, 0x3016, ktRateTester = false))
        val added = assertNotNull(AddedDacs.templateFor(read, plan, slinkName, 0x3016, ktRateTester = true))
        assertEquals(24000, added.designRateHz); assertEquals(0x3016, added.pid)
        assertEquals("design rate 24000 Hz assumed for the tone probe: not known for this product", io.github.chronosauros.contour.core.native.KtDesignRates.note(0x31B2, 0x3016, slinkName, read.bands.map { it.f.toInt() }, ktRateTester = true, kt3016Tester = true))
        // without the probe the entry is a target with the map that is only read
        val readOnly = assertNotNull(TestDac.forAdded(added, ktRateTester = false, kt3016Tester = true))
        assertTrue(readOnly.readOnly); assertEquals(0x34, requireNotNull(readOnly.ktMicro).registers.enableRegister); assertEquals(KtRegisterMap.kt3016.bands, requireNotNull(readOnly.ktMicro).registers.bands)
        val target = assertNotNull(TestDac.forAdded(added, ktRateTester = true, kt3016Tester = true))
        val model = requireNotNull(target.ktMicro)
        assertFalse(target.readOnly); assertTrue(target.isTest); assertEquals(5, model.bandCount); assertEquals(0x34, model.registers.enableRegister)
        assertEquals(KtRegisterMap.kt3016.bands, model.registers.bands)
        // the switch row of the model is on 0x34
        assertEquals(0x34, FamilySettings.of(target).single().writeCommand)
        val allowed = setOf(0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x3B, 0x3C, 0x3D, 0x3F)
        Proven.asChannel(BuildChannel.RELEASE) {
            val unit = sLink(switch = 0)
            val snapshot = KtMicroSession(model, unit).read()
            assertFalse(snapshot.eqEnabled); assertNull(snapshot.writeBlocker, "0x01 = 00 03 and 0x66 empty: a single DAC at 0 dB, nothing in the way")
            assertTrue(FamilyDevices.stateIssues(target, FamilyState.Allegro(model, snapshot)).isEmpty())
            // a send with the switch OFF: it is turned ON at 0x34, the three bands go to the first three pairs of the map, SAVE ends it
            val session = KtMicroSession(model, unit)
            val outcome = session.write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled)
            assertTrue(outcome.pending); assertEquals(1, unit.saves)
            assertEquals(0x34, unit.written.first()); assertEquals(1, unit.regs.getValue(0x34)[0].toInt())
            assertTrue(unit.written.all { it in allowed }, "written ${unit.written.map { "%02X".format(it) }}")
            assertTrue(unit.written.none { it < 0x34 || it == 0x3E } && unit.written.containsAll(listOf(0x37, 0x38, 0x3B, 0x3C, 0x3D, 0x3F, 0x39, 0x3A, 0x35, 0x36)))
            // band 2 (3000 Hz at the assumed 24 kHz: register 1500) is at 0x3D and its Q at 0x3F, the phantom 0x3E is as it was
            assertEquals(1500, (unit.regs.getValue(0x3D)[2].toInt() and 255) or ((unit.regs.getValue(0x3D)[3].toInt() and 255) shl 8))
            assertEquals(2000, (unit.regs.getValue(0x3F)[0].toInt() and 255) or ((unit.regs.getValue(0x3F)[1].toInt() and 255) shl 8))
            assertEquals(listOf(0xAA, 0xBB, 0xCC, 0xDD), unit.regs.getValue(0x3E).map { it.toInt() and 255 })
            // the identity registers are untouched, and the read after SAVE equals the plan
            assertEquals("2026", String(unit.regs.getValue(0x24)))
            val back = KtMicroSession(model, unit).read()
            assertTrue(KtMicroCodec.mismatches(requireNotNull(session.lastPlan), back).isEmpty(), KtMicroCodec.mismatches(requireNotNull(session.lastPlan), back).joinToString())
            // the EQ switch row: OFF and ON, at 0x34 each time, never at 0x24
            val before = unit.written.size
            assertTrue(KtMicroSession(model, unit).writeSwitch(false, explicitHold = true).pending)
            assertTrue(KtMicroSession(model, unit).writeSwitch(true, explicitHold = true).pending)
            assertEquals(listOf(0x34, 0x34), unit.written.drop(before)); assertEquals(1, unit.regs.getValue(0x34)[0].toInt())
            assertEquals(3, unit.saves)
        }
    }

    @Test fun `with the S-Link switch off the unit is read as text, no band is made of it, TEST EQ and ADD are refused and an entry stored before is no target`() {
        val plan = plan(0x31B2, 0x3016, kt3016 = false, textRead = false)
        val unit = sLink()
        val read = UnknownRead.read(plan, unit)
        assertTrue(read.answered); assertTrue(read.bands.isEmpty()); assertFalse(read.complete); assertNull(read.bandCount)
        assertTrue(ops(read).none { it in setOf("REG_34", "REG_35", "REG_3F") }, "no register above 0x2F is asked: ${ops(read)}")
        assertTrue(read.notes.any { it.contains("hold text") }, read.notes.toString())
        assertEquals("4C 69 6E 6B", read.frames.single { it.op == "REG_2F" }.rxHex.removePrefix("2F 00 00 00 52 00 ").trim(), "the text stays in the frames of the report")
        assertEquals(UnknownTest.KT_OTHER_LAYOUT, UnknownTest.offer(read, plan, slinkName, 0x3016))
        assertNull(AddedDacs.templateFor(read, plan, slinkName, 0x3016, ktRateTester = true))
        val store = MemoryStore()
        val out = UnknownTest.run(tap, plan, unit, store, slinkName, 0x3016)
        assertEquals(UnknownTest.Status.SKIPPED, out.status); assertTrue(unit.written.isEmpty()); assertTrue(store.files.isEmpty())
        val entry = AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x3016, slinkName, 5, 24000)
        for (probe in listOf(false, true)) assertNull(TestDac.forAdded(entry, ktRateTester = probe, kt3016Tester = false), "never a target from 0x26: probe $probe")
        // the same unit with the map but no rate: a target with the map, read only
        assertTrue(assertNotNull(TestDac.forAdded(entry, ktRateTester = false, kt3016Tester = true)).readOnly)
        // another product of that layout group keeps its refusal with the S-Link's switch on
        for (pid in listOf(0x1132, 0x3006, 0x3001, 0x3030)) assertNull(TestDac.forAdded(entry.copy(pid = pid), ktRateTester = true, kt3016Tester = true), "%04X".format(pid))
        assertNull(TestDac.forAdded(entry.copy(vid = 0x3302), ktRateTester = true, kt3016Tester = true))
    }

    @Test fun `the HE-ZBSM holds text, so no band is shown, and 0x34-0x3F are asked, as reads only, while the text read is on`() {
        for (textRead in listOf(true, false)) {
            val unit = heZbsm(); val plan = plan(0x3302, 0x232D, kt3016 = false, textRead = textRead)
            val read = UnknownRead.read(plan, unit)
            assertTrue(read.answered); assertTrue(read.bands.isEmpty(), "no false band"); assertFalse(read.complete); assertNull(read.bandCount)
            val asked = ops(read)
            for (r in 0x34..0x3F) assertEquals(textRead, "REG_%02X".format(r) in asked, "REG_%02X with the text read $textRead".format(r))
            assertEquals(textRead, read.frames.any { it.op == "REG_3F" && it.rxHex.isNotEmpty() })
            // report only: no test, no ADD, the sheet's button is SEND REPORT (the read is not complete), nothing written
            assertEquals(UnknownTest.INCOMPLETE_BACKUP, UnknownTest.offer(read, plan, "HE-ZBSM", 0x232D))
            assertNull(AddedDacs.templateFor(read, plan, "HE-ZBSM", 0x232D, ktRateTester = true))
            val out = UnknownTest.run(tap, plan, unit, MemoryStore(), "HE-ZBSM", 0x232D)
            assertEquals(UnknownTest.Status.SKIPPED, out.status); assertTrue(unit.written.isEmpty())
        }
    }

    @Test fun `registers that hold bands are never text, so the units of issues 12, 32, 37, 39 and 50 and the proven logs keep their bands`() {
        val factory = listOf("00 00 E8 03", "C3 02", "00 00 D0 07", "C3 02", "00 00 88 13", "C3 02", "00 00 40 1F", "C3 02", "00 00 10 27", "C3 02")
        val plan = plan(0x31B2, 0x0111, kt3016 = true, textRead = true)
        val units = mapOf(
            "39" to KtUnit(regsOf(0x24 to "02", 0x04 to "31 2E 30 2E", 0x66 to "00 02", 0x01 to "00 02").also { m -> factory.forEachIndexed { i, v -> m[0x26 + i] = unhex(v).copyOf(4) } }),
            "50" to KtUnit(regsOf(0x24 to "03", 0x04 to "43 44 53 56", 0x66 to "00 02", 0x01 to "00 02").also { m -> factory.forEachIndexed { i, v -> m[0x26 + i] = unhex(v).copyOf(4) } }),
            "37" to KtUnit(regsOf(0x24 to "", 0x04 to "31 2E 30 2E", 0x66 to "00 02", 0x01 to "00 02").also { m -> factory.forEachIndexed { i, v -> m[0x26 + i] = unhex(v).copyOf(4) } }),
            "32" to KtUnit(regsOf(0x24 to "03", 0x04 to "56 30 31 2E", 0x66 to "00 02", 0x01 to "00 02", 0x26 to "00 00 27", 0x27 to "C3 02", 0x28 to "FD FF 9E", 0x29 to "4C 04", 0x2A to "FF FF 32 0D", 0x2B to "DC 05", 0x2C to "04 00 92 1F", 0x2D to "C3 02", 0x2E to "FD FF 27 3D", 0x2F to "C3 02")),
            "12" to AddedAd1ProTest.Ad1Pro(1).let { u -> KtUnit(HashMap(u.regs)) },
        )
        for ((issue, unit) in units) {
            assertFalse(UnknownRead.ktRegistersAreText(unit.regs.mapValues { it.value.map { b -> b.toInt() and 255 } }), "issue $issue")
            val read = UnknownRead.read(plan, unit)
            assertEquals(5, read.bands.size, "issue $issue"); assertTrue(read.complete, "issue $issue")
            assertTrue(ops(read).none { it == "REG_34" }, "a unit with bands is asked nothing above 0x2F: issue $issue")
        }
        // every KT log of the repo (the first read of each)
        val logs = listOf("allegro-mini-read-232520.log", "jm12-read-constructed.log") + listOf(
            "ad1/eq-type-pk", "ad1/eq-type-hs", "ad1/eq-type-ls", "ad1/eq-edge-pk-f-max-gain-min-q-max", "chu2-dsp/eq-five-bands", "chu2-dsp/eq-type-pk", "chu2-dsp/eq-edge-pk-f-min-gain-max-q-min",
            "allegro-mini/eq-full", "jm12/eq-flat-off", "jm12/eq-pk", "jm12/eq-pk-edge",
        ).map { "proven/$it.log" }
        var checked = 0
        for (name in logs) {
            val text = requireNotNull(javaClass.getResourceAsStream("/bench/$name"), { name }).bufferedReader().readText()
            val first = HashMap<Int, List<Int>>()
            for (line in text.lines().map { it.substringBefore('#').trim() }.filter { it.startsWith("RX 4b") }) {
                val b = line.split(Regex("\\s+")).drop(2).map { it.toInt(16) }
                if (b.size >= 10 && b[4] == 0x52 && (b[0] == 0x24 || b[0] in 0x26..0x2F)) first.putIfAbsent(b[0], b.subList(6, 10))
            }
            if (first.size < 11) continue
            assertFalse(UnknownRead.ktRegistersAreText(first), name); checked++
        }
        assertTrue(checked >= 8, "checked $checked")
    }

    @Test fun `the read allow-list opens 0x34-0x3F only for a plan of the S-Link or of the text read, and the write table opens 0x37 and 0x38 only for the S-Link's band 0`() {
        fun frame(reg: Int, op: Int) = byteArrayOf(0x4B) + byteArrayOf(reg.toByte(), 0, 0, 0, op.toByte(), 0, 0, 0, 0, 0).copyOf(63)
        val plain = plan(0x31B2, 0x0111, kt3016 = false, textRead = false)
        val slink = plan(0x31B2, 0x3016, kt3016 = true, textRead = false)
        val text = plan(0x3302, 0x232D, kt3016 = false, textRead = true)
        for (reg in listOf(0x34, 0x37, 0x3F)) {
            assertFailsWith<IllegalArgumentException> { plain.gate(frame(reg, KtMicroCodec.READ).copyOf(plain.outputRawBytes)) }
            slink.gate(frame(reg, KtMicroCodec.READ).copyOf(slink.outputRawBytes)); text.gate(frame(reg, KtMicroCodec.READ).copyOf(text.outputRawBytes))
        }
        // a write is never a read frame, on any plan
        for (p in listOf(plain, slink, text)) assertFailsWith<IllegalArgumentException> { p.gate(frame(0x37, KtMicroCodec.WRITE).copyOf(p.outputRawBytes)) }
        val band0 = UnknownWriteTable.Context(0x31B2, 0, emptySet(), 0x37 to 0x38)
        fun ok(ctx: UnknownWriteTable.Context, reg: Int) = runCatching { UnknownWriteTable.validate(slink.row, frame(reg, KtMicroCodec.WRITE).copyOf(slink.outputRawBytes), ctx) }.isSuccess
        assertTrue(ok(band0, 0x37) && ok(band0, 0x38))
        for (reg in listOf(0x24, 0x26, 0x27, 0x34, 0x35, 0x39, 0x3B, 0x3D, 0x3E, 0x3F, 0x66, 0x3B)) assertFalse(ok(band0, reg), "%02X".format(reg))
        val ordinary = UnknownWriteTable.Context(0x31B2, 0)
        assertTrue(ok(ordinary, 0x26) && ok(ordinary, 0x27)); assertFalse(ok(ordinary, 0x37)); assertFalse(ok(ordinary, 0x34))
    }

    @Test fun `a real S-Link whose 0x34 answers text or does not answer ends at SEND REPORT, with the frames 0x24-0x2F and 0x35-0x3F in the report and nothing written`() {
        val variants = listOf<Pair<String, (KtUnit) -> Unit>>(
            "0x34 answers text" to { u -> u.regs[0x34] = unhex("41 42 43 44") },
            "0x34 does not answer" to { u -> u.regs.remove(0x34) },
        )
        for ((label, patch) in variants) {
            val unit = sLink().also(patch)
            val plan = plan(0x31B2, 0x3016, kt3016 = true, textRead = true)
            val read = UnknownRead.read(plan, unit)
            // the read goes on past 0x34: the bands of the map are read and the frames are all there
            assertTrue(read.answered, label); assertEquals(listOf(100L, 400L, 1500L, 4000L, 10000L), read.bands.map { it.f }, label)
            // the sheet: TEST EQ is not offered (the button is SEND REPORT), whatever the reason
            val why = UnknownTest.offer(read, plan, slinkName, 0x3016)
            assertEquals(if (unit.regs.containsKey(0x34)) UnknownTest.KT_SWITCH_IMPLAUSIBLE else UnknownTest.INCOMPLETE_BACKUP, why, label)
            assertNull(AddedDacs.templateFor(read, plan, slinkName, 0x3016, ktRateTester = true).takeIf { why != null && !read.complete }, label)
            val out = UnknownTest.run(tap, plan, unit, MemoryStore(), slinkName, 0x3016)
            assertEquals(UnknownTest.Status.SKIPPED, out.status, label); assertEquals(why, out.reason, label)
            assertTrue(unit.written.isEmpty() && unit.saves == 0, "nothing is written: $label")
            // the report carries the text frames of 0x24-0x2F and every frame above them that answered
            val skipped = UnknownTest.Outcome(UnknownTest.Status.SKIPPED, null, null, why, false)
            val usb = UnknownReport.Usb(0x31B2, 0x3016, slinkName, "RYDZ Technology", "1.00", "HID", emptyList())
            val env = UnknownReport.Env("test phone", "16", 36, "1.9.2", "perf")
            val payload = UnknownReport.payload(usb, env, UnknownProbe.Outcome(emptyList(), plan, read), 80, skipped).toString()
            val frames = Json.parseToJsonElement(payload).jsonObject.getValue("probe").jsonObject.getValue("frames").jsonArray.map { it.jsonObject }
            val byOp = frames.associate { it.getValue("op").jsonPrimitive.content to it.getValue("rx").jsonPrimitive.content }
            assertEquals("2C 00 00 00 52 00 4B 69 77 69", byOp["REG_2C"], label); assertEquals("2F 00 00 00 52 00 4C 69 6E 6B", byOp["REG_2F"], label)
            assertEquals("24 00 00 00 52 00 32 30 32 36", byOp["REG_24"], label)
            for (r in (0x35..0x3D) + 0x3F) assertTrue(!byOp["REG_%02X".format(r)].isNullOrEmpty(), "REG_%02X in the report: $label".format(r))
            assertFalse("REG_3E" in byOp, label)
            assertEquals(if (unit.regs.containsKey(0x34)) "34 00 00 00 52 00 41 42 43 44" else "", byOp["REG_34"], label)
            assertTrue(Json.parseToJsonElement(payload).jsonObject.getValue("probe").jsonObject.getValue("notes").jsonArray.any { it.jsonPrimitive.content.startsWith("write test not run") }, label)
        }
    }
}
