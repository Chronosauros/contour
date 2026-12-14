package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FamilyDevices
import io.github.chronosauros.contour.core.native.FamilySettings
import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.core.native.KtMicroCatalog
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
import java.io.File
import java.util.Base64
import java.util.zip.Inflater
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The JCALLY PJ3 (31B2:1132, USB name "KT0231H HIFI Audio", https://github.com/Chronosauros/contour/issues/96, chip KT0231H: switch 0x34, six bands as consecutive pairs 0x35-0x40, write acknowledgement 0x4F) behind
 * [KtMicroCatalog.KT1132_TESTER], and its send behind [KtMicroCatalog.KT1132_SAVE]. The unit is the reporter's: the text of 0x24-0x2F and 0x01 = 00 03 are the frames of the report from 1.9.7, 0x34 = 1 and the twelve band registers
 * are his read (61, 122, 184, 248, 316 and 392 Hz, 0 dB, PEAK, Q 0.7). The tests look at the frames, not only at the result. The switches are given to the plan and to `forAdded` as parameters, so both of their values are tested whatever the build has.
 */
class Kt0231hTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private val descriptor = unhex(
        "05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 06 01 ff 85 4b 75 08 95 0a 09 01 81 03 " +
            "95 0a 09 02 91 02 85 54 75 08 95 0a 09 03 81 03 95 0a 09 04 91 02 c0")
    private val tap = UnknownTest.Consent.fromTap()
    private val name = "KT0231H HIFI Audio"
    private val peak = Profile("id", "t", bands = listOf(Band("a", FilterType.PEAK, 200.0, 2.0, 1.0), Band("b", FilterType.PEAK, 800.0, -3.0, 1.0), Band("c", FilterType.PEAK, 3000.0, 1.5, 2.0)), preampDb = 0.0, createdAt = 0, updatedAt = 0)

    private fun plan(pid: Int = 0x1132, kt1132: Boolean = true, textRead: Boolean = true) =
        assertNotNull(UnknownProbe.plan(0x31B2, listOf(UnknownProbe.Hid(3, descriptor)), false, pid, kt3016Tester = true, ktTextReadTester = textRead, kt1132Tester = kt1132))

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    /** A KT unit as a register store, for the check ([ProbePort]) and for the app's session ([NativePort]): every frame it is sent is kept (the payload after the report id), every register it was written, every SAVE. */
    private class KtUnit(val regs: HashMap<Int, ByteArray>, val ack: Int = 0x4F) : ProbePort, NativePort {
        override val deviceKey = "kt"
        val frames = ArrayList<ByteArray>()
        val written = ArrayList<Int>()
        var saves = 0
        var killAfterWrites = Int.MAX_VALUE
        private fun answer(d: ByteArray, matches: (ByteArray) -> Boolean): ByteArray? {
            frames += d.copyOf()
            val reg = d[0].toInt() and 255
            val out = d.copyOf()
            if ((d[4].toInt() and 255) == KtMicroCodec.WRITE) {
                if (written.size >= killAfterWrites) throw java.io.IOException("USB device gone")
                written += reg; regs[reg] = d.copyOfRange(6, 10); byteArrayOf(ack.toByte(), 0, 0, 0).copyInto(out, 6)
            } else (regs[reg] ?: return null).copyInto(out, 6)
            return out.takeIf(matches)
        }
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? = answer(wire.copyOfRange(1, wire.size), match)
        override fun pause(ms: Long) {}
        override fun guard() {}
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray = answer(payload, matches) ?: throw java.io.IOException("no answer")
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) { frames += payload.copyOf(); if ((payload[4].toInt() and 255) == KtMicroCodec.SAVE) saves++ }
        fun snapshot() = regs.mapValues { it.value.copyOf() }
        fun op(i: Int) = frames[i][4].toInt() and 255
        fun reg(i: Int) = frames[i][0].toInt() and 255
    }

    private fun regsOf(vararg pairs: Pair<Int, String>) = HashMap<Int, ByteArray>().also { m -> for ((r, v) in pairs) m[r] = unhex(v).copyOf(4) }

    /** The PJ3 of issue 96: the text of 0x24-0x2F ("2024", "21-0", "000-", "0000", "-000", "0", "KT02", "31H ", "HIFI", " Aud"), 0x04 and 0x66 empty, 0x01 = 00 03, 0x34 = [switch], and the reporter's six pairs 0x35-0x40. */
    private fun pj3(switch: Int = 1, ack: Int = 0x4F) = KtUnit(regsOf(
        0x24 to "32 30 32 34", 0x26 to "32 31 2D 30", 0x27 to "30 30 30 2D", 0x28 to "30 30 30 30", 0x29 to "2D 30 30 30", 0x2A to "30", 0x2B to "",
        0x2C to "4B 54 30 32", 0x2D to "33 31 48 20", 0x2E to "48 49 46 49", 0x2F to "20 41 75 64",
        0x04 to "", 0x66 to "", 0x01 to "00 03",
        0x34 to "%02X".format(switch),
        0x35 to "00 00 3D 00", 0x36 to "BC 02", 0x37 to "00 00 7A 00", 0x38 to "BC 02", 0x39 to "00 00 B8 00", 0x3A to "BC 02",
        0x3B to "00 00 F8 00", 0x3C to "BC 02", 0x3D to "00 00 3C 01", 0x3E to "BC 02", 0x3F to "00 00 88 01", 0x40 to "BC 02",
    ), ack)

    /** The Kiwi Ears Chorus under the same product id (devicePEQ's KT_1132L: five bands, Q of band 4 at 0x3F, 0x3E phantom): 0x3E and 0x3F hold 0x000002BC, and 0x40 [answers] zeros or is silent. */
    private fun chorus(answers40: Boolean) = pj3().also { u -> u.regs[0x3F] = unhex("BC 02 00 00"); if (answers40) u.regs[0x40] = ByteArray(4) else u.regs.remove(0x40) }

    private val factoryHz = listOf(61L, 122L, 184L, 248L, 316L, 392L)
    private val readRegisters = setOf(0x24, 0x04, 0x66, 0x01) + (0x26..0x2F) + (0x34..0x40)
    private fun ops(read: UnknownRead.Result) = read.frames.map { it.op }
    private fun value(unit: KtUnit, reg: Int) = unit.regs.getValue(reg).map { it.toInt() and 255 }

    /** The added entry of [pj3] and its target (the rate is the assumed 24 000 Hz of the tone probe); [save] is the send switch. */
    private fun added() = AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x1132, name, 6, 24000)
    private fun target(save: Boolean = true, rate: Boolean = true) = assertNotNull(DeviceTarget.forAdded(added(), ktRateTester = rate, kt3016Tester = true, kt1132Tester = true, kt1132Save = save))

    @Test fun `the PJ3 is read at the registers of its map, the text of 0x24-0x2F stays in the frames and is no band, and only reads leave`() {
        val unit = pj3(); val plan = plan()
        val read = UnknownRead.read(plan, unit)
        assertEquals(factoryHz, read.bands.map { it.f }); assertTrue(read.bands.all { it.type == "PEAK" && it.g == 0.0 && it.q == 0.7 })
        assertTrue(read.complete); assertEquals(6, read.bandCount); assertEquals(6, read.bands.size)
        assertTrue(read.notes.contains("bands read at the KT0231H registers: switch 0x34, bands 0x35-0x40"), read.notes.toString())
        // every frame is a read (0x52), of the registers of the report and of the map and of nothing else: no 0x25, no 0x41, nothing above 0x40
        assertTrue(unit.frames.all { (it[4].toInt() and 255) == KtMicroCodec.READ }, "ops ${unit.frames.map { it[4].toInt() and 255 }.toSet()}")
        assertEquals(readRegisters, unit.frames.indices.map { unit.reg(it) }.toSet())
        assertEquals(readRegisters, read.frames.map { it.op.removePrefix("REG_").toInt(16) }.toSet())
        assertEquals("4B 54 30 32", read.frames.single { it.op == "REG_2C" }.rxHex.removePrefix("2C 00 00 00 52 00 ").trim())
        assertTrue(unit.written.isEmpty() && unit.saves == 0)
        assertNull(UnknownTest.offer(read, plan, name, 0x1132))
    }

    @Test fun `TEST EQ writes band 0 at 0x35 and 0x36 only, takes the acknowledgement 0x4F, and puts both registers back`() {
        val unit = pj3(); val original = unit.snapshot(); val plan = plan()
        val store = MemoryStore()
        val out = UnknownTest.run(tap, plan, unit, store, name, 0x1132)
        assertTrue(out.passed, out.reason ?: out.status.name)
        assertEquals(listOf(0x35, 0x36, 0x35, 0x36), unit.written, "the test band, then the put-back, both registers each time")
        // nothing but reads and the 0x57 band writes left: no SAVE, no 0x43, no 0x24, no 0x34, no bank of the ADC EQ
        assertTrue(unit.frames.all { (it[4].toInt() and 255) in setOf(KtMicroCodec.READ, KtMicroCodec.WRITE) }); assertEquals(0, unit.saves)
        assertTrue(unit.frames.filter { (it[4].toInt() and 255) == KtMicroCodec.WRITE }.all { (it[0].toInt() and 255) in setOf(0x35, 0x36) })
        assertTrue(store.files.isEmpty())
        assertTrue(unit.snapshot().all { (r, v) -> v.contentEquals(original.getValue(r)) }, "every register is as it was")
        // a test cut short after the two registers of band 0 and put back later: the backup stays, restorePending puts it back
        val dying = pj3().also { it.killAfterWrites = 2 }; val kept = MemoryStore()
        val cut = UnknownTest.run(tap, plan, dying, kept, name, 0x1132)
        assertTrue(cut.backupKept); assertEquals(1, kept.files.size)
        assertEquals(listOf(0xF6, 0xFF, 0xE8, 0x03), value(dying, 0x35), "the test band is on band 0 of the map")
        dying.killAfterWrites = Int.MAX_VALUE
        assertTrue(UnknownTest.restorePending(plan, dying, kept, name, 0x1132))
        assertTrue(kept.files.isEmpty()); assertTrue(dying.written.all { it == 0x35 || it == 0x36 })
        assertTrue(dying.snapshot().all { (r, v) -> v.contentEquals(original.getValue(r)) }, "every register is as it was")
    }

    @Test fun `ADD makes an entry of six bands at 24000 Hz with the PJ3 map and the 0x4F acknowledgement, the rate 48000 when a band says so, and read only without the tone probe`() {
        val plan = plan(); val read = UnknownRead.read(plan, pj3())
        assertNull(AddedDacs.templateFor(read, plan, name, 0x1132, ktRateTester = false), "no rate is known for this product: report only")
        val entry = assertNotNull(AddedDacs.templateFor(read, plan, name, 0x1132, ktRateTester = true))
        assertEquals(added(), entry); assertEquals(6, entry.bands); assertEquals(24000, entry.designRateHz)
        assertEquals("design rate 24000 Hz assumed for the tone probe: not known for this product", KtDesignRates.note(0x31B2, 0x1132, name, read.bands.map { it.f.toInt() }, ktRateTester = true, kt3016Tester = true, kt1132Tester = true))
        assertEquals(48000, KtDesignRates.rateFor(0x31B2, 0x1132, name, listOf(61, 15655), ktRateTester = true, kt1132Tester = true)?.hz)
        // without the probe the entry is a target with the map that is only read
        val readOnly = assertNotNull(DeviceTarget.forAdded(entry, ktRateTester = false, kt3016Tester = true, kt1132Tester = true))
        assertTrue(readOnly.readOnly); assertEquals(KtMicroCatalog.kt1132Map.bands, requireNotNull(readOnly.ktMicro).registers.bands)
        val t = target(); val model = requireNotNull(t.ktMicro)
        assertFalse(t.readOnly); assertTrue(t.isTest); assertEquals(6, model.bandCount); assertEquals(6, t.caps.bands)
        assertEquals(0x34, model.registers.enableRegister); assertEquals(0x4F, model.registers.writeAck); assertEquals(0x66, model.registers.digitalGainRegister)
        assertEquals(KtMicroCatalog.kt1132Map.bands, model.registers.bands)
        assertEquals((0x35..0x40).toList(), model.registers.bands.flatMap { listOf(it.gainFrequency, it.qType) })
        assertEquals("KT0231H", KtMicroCatalog.kt1132Map.name); assertTrue(model.saveOnSend); assertFalse(model.resetOffered)
        assertEquals(0x34, FamilySettings.of(t).single().writeCommand, "the switch row is on 0x34")
        // the entry of five bands (a map of six) is no target
        assertNull(DeviceTarget.forAdded(entry.copy(bands = 5), ktRateTester = true, kt3016Tester = true, kt1132Tester = true))
    }

    @Test fun `a send is the switch when it reads OFF, the six pairs and SAVE, every frame in 0x34-0x40, and the read after it equals the plan`() {
        val t = target(); val model = requireNotNull(t.ktMicro); val original = pj3().snapshot()
        Proven.asChannel(BuildChannel.RELEASE) {
            val unit = pj3(switch = 0)
            val snapshot = KtMicroSession(model, unit).read()
            assertFalse(snapshot.eqEnabled); assertNull(snapshot.writeBlocker, "0x01 = 00 03 and 0x66 empty: a single DAC at 0 dB, nothing in the way")
            assertTrue(FamilyDevices.stateIssues(t, FamilyState.Allegro(model, snapshot)).isEmpty())
            unit.frames.clear()
            val session = KtMicroSession(model, unit)
            val outcome = session.write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled)
            assertTrue(outcome.pending); assertEquals(1, unit.saves)
            assertEquals(0x34, unit.written.first()); assertEquals(1, value(unit, 0x34)[0])
            assertEquals(listOf(0x34) + (0x35..0x40).toList(), unit.written, "the switch, then the six pairs in the order of the map")
            // every frame: a read (0x52), a write (0x57) in 0x34-0x40, and the last one SAVE; never 0x24, 0x41 and up, 0x43, 0x66
            assertEquals(KtMicroCodec.SAVE, unit.op(unit.frames.lastIndex)); assertEquals(1, unit.frames.count { (it[4].toInt() and 255) == KtMicroCodec.SAVE })
            assertTrue(unit.frames.indices.all { unit.op(it) in setOf(KtMicroCodec.READ, KtMicroCodec.WRITE, KtMicroCodec.SAVE) })
            assertTrue(unit.frames.indices.filter { unit.op(it) == KtMicroCodec.WRITE }.all { unit.reg(it) in 0x34..0x40 })
            assertTrue(unit.frames.indices.none { unit.op(it) == 0x43 || (unit.op(it) != KtMicroCodec.SAVE && (unit.reg(it) == 0x24 || unit.reg(it) in 0x41..0x4D)) })
            // 0x3B is the gain and frequency of band 3 (the spare band: 0 dB at register 100), 0x3A the Q of band 2: not a Global Gain step
            assertEquals(listOf(0x00, 0x00, 0x64, 0x00), value(unit, 0x3B)); assertEquals(listOf(0xD0, 0x07, 0x00, 0x00), value(unit, 0x3A))
            // band 0 (200 Hz, +2 dB, Q 1 at the assumed 24 kHz: register 100) at 0x35 and 0x36, band 2 (3000 Hz: register 1500, Q 2) at 0x39 and 0x3A
            assertEquals(listOf(0x14, 0x00, 0x64, 0x00), value(unit, 0x35)); assertEquals(listOf(0xE8, 0x03, 0x00, 0x00), value(unit, 0x36))
            assertEquals(listOf(0x0F, 0x00, 0xDC, 0x05), value(unit, 0x39))
            // the identity registers and the digital gain are untouched
            assertTrue(unit.snapshot().filterKeys { it !in 0x34..0x40 }.all { (r, v) -> v.contentEquals(original.getValue(r)) })
            val back = KtMicroSession(model, unit).read()
            assertTrue(KtMicroCodec.mismatches(requireNotNull(session.lastPlan), back).isEmpty(), KtMicroCodec.mismatches(requireNotNull(session.lastPlan), back).joinToString())
            // a switch that reads ON is left alone: the first frame is the first pair
            val on = pj3(switch = 1)
            KtMicroSession(model, on).write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled)
            assertEquals((0x35..0x40).toList(), on.written)
            // the EQ switch row: OFF at 0x34 and SAVE, never at 0x24
            val sw = pj3(switch = 1)
            assertTrue(KtMicroSession(model, sw).writeSwitch(false, explicitHold = true).pending)
            assertEquals(listOf(0x34), sw.written); assertEquals(0, value(sw, 0x34)[0]); assertEquals(1, sw.saves)
            // an acknowledgement of 0x03 is not the one of this chip: the send stops at the first write
            val wrong = pj3(switch = 0, ack = 3)
            assertFailsWith<IllegalArgumentException> { KtMicroSession(model, wrong).write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled) }
            assertEquals(listOf(0x34), wrong.written); assertEquals(0, wrong.saves)
        }
    }

    @Test fun `with KT1132_SAVE false the send is the same frames without SAVE, read back in the same session, and nothing else changes`() {
        val t = target(save = false); val model = requireNotNull(t.ktMicro)
        assertFalse(model.saveOnSend)
        Proven.asChannel(BuildChannel.RELEASE) {
            val unit = pj3(switch = 0)
            unit.frames.clear()
            val session = KtMicroSession(model, unit)
            val outcome = session.write(peak, explicitHold = true, eqEnabled = model.sendEqEnabled)
            assertTrue(outcome.verified, outcome.reason ?: "not verified"); assertFalse(outcome.pending); assertNotNull(outcome.readback)
            assertEquals(0, unit.saves); assertEquals(0, unit.frames.count { (it[4].toInt() and 255) == KtMicroCodec.SAVE })
            assertEquals(listOf(0x34) + (0x35..0x40).toList(), unit.written)
            assertTrue(unit.frames.indices.filter { unit.op(it) == KtMicroCodec.WRITE }.all { unit.reg(it) in 0x34..0x40 })
            // the read in the same session comes after the last write: the six pairs and the switch are asked again
            val lastWrite = unit.frames.indices.last { unit.op(it) == KtMicroCodec.WRITE }
            val after = unit.frames.indices.filter { it > lastWrite }
            assertTrue(after.isNotEmpty() && after.all { unit.op(it) == KtMicroCodec.READ })
            assertTrue((0x34..0x40).all { r -> after.any { unit.reg(it) == r } })
            assertTrue(KtMicroCodec.mismatches(requireNotNull(session.lastPlan), requireNotNull(outcome.readback)).isEmpty())
            assertEquals(listOf(0x14, 0x00, 0x64, 0x00), value(unit, 0x35))
            // the switch row too: no SAVE
            val sw = pj3(switch = 1)
            val swOut = KtMicroSession(model, sw).writeSwitch(false, explicitHold = true)
            assertTrue(swOut.verified && !swOut.pending); assertEquals(listOf(0x34), sw.written); assertEquals(0, sw.saves)
        }
        // the default is the constant
        assertEquals(KtMicroCatalog.KT1132_SAVE, requireNotNull(assertNotNull(DeviceTarget.forAdded(added(), ktRateTester = true, kt1132Tester = true)).ktMicro).saveOnSend)
    }

    @Test fun `a unit of the Kiwi Ears Chorus layout under the same product id fails the six-band gate, so no test, no ADD and nothing written`() {
        for (answers40 in listOf(true, false)) {
            val unit = chorus(answers40); val plan = plan()
            val read = UnknownRead.read(plan, unit)
            assertTrue(read.answered)
            if (answers40) { assertEquals(6, read.bands.size); assertEquals(0L, read.bands[5].f); assertTrue(read.complete) } else { assertEquals(5, read.bands.size); assertFalse(read.complete) }
            val why = UnknownTest.offer(read, plan, name, 0x1132)
            assertEquals(if (answers40) UnknownTest.KT_BANDS_IMPLAUSIBLE else UnknownTest.INCOMPLETE_BACKUP, why, "answers 0x40: $answers40")
            assertNull(AddedDacs.templateFor(read, plan, name, 0x1132, ktRateTester = true), "no ADD: $answers40")
            val out = UnknownTest.run(tap, plan, unit, MemoryStore(), name, 0x1132)
            assertEquals(UnknownTest.Status.SKIPPED, out.status); assertEquals(why, out.reason)
            assertTrue(unit.written.isEmpty() && unit.saves == 0)
        }
        // the plausibility of six bands: one bad band is enough, the rule is the one of the five
        val read = UnknownRead.read(plan(), pj3())
        assertTrue(UnknownTest.ktBandsPlausible(read, 6)); assertFalse(UnknownTest.ktBandsPlausible(read, 5)); assertFalse(UnknownTest.ktBandsPlausible(read))
        val bad = pj3().also { it.regs[0x37] = unhex("00 00 00 00") }
        assertFalse(UnknownTest.ktBandsPlausible(UnknownRead.read(plan(), bad), 6), "a band at 0 Hz")
        // the switch must read 0-3
        val text = pj3().also { it.regs[0x34] = unhex("41 42 43 44") }
        val textRead = UnknownRead.read(plan(), text)
        assertEquals(UnknownTest.KT_SWITCH_IMPLAUSIBLE, UnknownTest.offer(textRead, plan(), name, 0x1132))
        assertNull(AddedDacs.templateFor(textRead, plan(), name, 0x1132, ktRateTester = true))
    }

    @Test fun `with KT1132_TESTER off the PJ3 is as in 1_9_8, and the other product ids of the group keep their refusal`() {
        // the switch off: read as text, no band, no register above 0x2F asked (the text read off too), TEST EQ and ADD refused, an entry stored before is no target
        val off = plan(kt1132 = false, textRead = false); val unit = pj3()
        val read = UnknownRead.read(off, unit)
        assertTrue(read.answered); assertTrue(read.bands.isEmpty()); assertFalse(read.complete); assertNull(read.bandCount)
        assertTrue(unit.frames.indices.none { unit.reg(it) in 0x34..0x40 }, "no register of 0x34-0x40 is asked")
        assertTrue(read.notes.any { it.contains("hold text") }, read.notes.toString())
        assertEquals(UnknownTest.KT_OTHER_LAYOUT, UnknownTest.offer(read, off, name, 0x1132))
        assertNull(AddedDacs.templateFor(read, off, name, 0x1132, ktRateTester = true))
        val out = UnknownTest.run(tap, off, unit, MemoryStore(), name, 0x1132)
        assertEquals(UnknownTest.Status.SKIPPED, out.status); assertTrue(unit.written.isEmpty())
        for (probe in listOf(false, true)) assertNull(DeviceTarget.forAdded(added(), ktRateTester = probe, kt3016Tester = true, kt1132Tester = false), "never a target: probe $probe")
        assertNull(KtDesignRates.rateFor(0x31B2, 0x1132, name, emptyList(), ktRateTester = true, kt3016Tester = true, kt1132Tester = false))
        // 31B2:3006 and the others of the group, with the PJ3's switch on: as today, even with the text read on 0x40 is never asked
        for (pid in listOf(0x3006, 0x3001, 0x3030)) {
            val p = plan(pid = pid, kt1132 = true, textRead = true); val u = pj3()
            val r = UnknownRead.read(p, u)
            assertTrue(r.bands.isEmpty() && !r.complete, "%04X".format(pid))
            assertTrue(u.frames.indices.none { u.reg(it) in 0x40..0x65 }, "%04X: nothing above 0x3F".format(pid))
            assertEquals(UnknownTest.KT_OTHER_LAYOUT, UnknownTest.offer(r, p, name, pid), "%04X".format(pid))
            assertNull(AddedDacs.templateFor(r, p, name, pid, ktRateTester = true), "%04X".format(pid))
            assertNull(DeviceTarget.forAdded(added().copy(pid = pid), ktRateTester = true, kt3016Tester = true, kt1132Tester = true), "%04X".format(pid))
        }
        // the S-Link's map is not the PJ3's: 31B2:3016 with the PJ3 switch only is still the S-Link's plan
        assertEquals(KtMicroCatalog.kt3016Map, plan(pid = 0x3016, kt1132 = false).ktMap)
        assertEquals(KtMicroCatalog.kt1132Map, plan().ktMap); assertNull(plan(pid = 0x0111).ktMap)
    }

    @Test fun `the read allow-list opens 0x40 for the PJ3 and 0x35-0x36 only for the write of its band 0, no 0x43, no 0x24, no 0x34`() {
        fun frame(reg: Int, op: Int) = byteArrayOf(0x4B) + byteArrayOf(reg.toByte(), 0, 0, 0, op.toByte(), 0, 0, 0, 0, 0).copyOf(63)
        val pj = plan(textRead = false); val plain = plan(pid = 0x0111, kt1132 = false, textRead = false)
        for (reg in listOf(0x34, 0x35, 0x40)) {
            pj.gate(frame(reg, KtMicroCodec.READ).copyOf(pj.outputRawBytes))
            assertFailsWith<IllegalArgumentException> { plain.gate(frame(reg, KtMicroCodec.READ).copyOf(plain.outputRawBytes)) }
        }
        for (reg in listOf(0x41, 0x4D, 0x25, 0x43, 0x53)) assertFailsWith<IllegalArgumentException>("%02X".format(reg)) { pj.gate(frame(reg, KtMicroCodec.READ).copyOf(pj.outputRawBytes)) }
        // a write is never a read frame; 0x43 and 0x53 are no frames of the check at all
        for (op in listOf(KtMicroCodec.WRITE, KtMicroCodec.SAVE, 0x43)) assertFailsWith<IllegalArgumentException> { pj.gate(frame(0x35, op).copyOf(pj.outputRawBytes)) }
        assertEquals(0x35 to 0x36, pj.ktBand0)
        val band0 = UnknownWriteTable.Context(0x31B2, 0, emptySet(), pj.ktBand0)
        fun ok(reg: Int, op: Int = KtMicroCodec.WRITE) = runCatching { UnknownWriteTable.validate(pj.row, frame(reg, op).copyOf(pj.outputRawBytes), band0) }.isSuccess
        assertTrue(ok(0x35) && ok(0x36))
        for (reg in listOf(0x24, 0x26, 0x27, 0x34, 0x37, 0x38, 0x3A, 0x3B, 0x3F, 0x40, 0x41, 0x4D, 0x43, 0x66)) assertFalse(ok(reg), "%02X".format(reg))
        for (op in listOf(KtMicroCodec.SAVE, 0x43)) assertFalse(ok(0x35, op), "op %02X".format(op))
    }

    @Test fun `the report of a six-band KT read is a link the page accepts, with its six bands and its frames`() {
        val plan = plan(); val read = UnknownRead.read(plan, pj3())
        val usb = UnknownReport.Usb(0x31B2, 0x1132, name, "KT Micro", "1.00", "HID · 10-byte reports", emptyList())
        val env = UnknownReport.Env("test phone", "16", 36, "1.9.9", "perf")
        val base = "https://contoureq.app/add/"
        val link = UnknownReport.link(base, usb, env, UnknownProbe.Outcome(listOf(UnknownProbe.Hid(plan.interfaceId, descriptor)), plan, read))
        assertTrue(link.length <= UnknownReport.LINK_MAX, "link is ${link.length}")
        val raw = Base64.getUrlDecoder().decode(link.substring(base.length).substringAfter("&d="))
        val inflater = Inflater(true); inflater.setInput(raw); val buf = ByteArray(1 shl 16); val n = inflater.inflate(buf); inflater.end()
        val probe = Json.parseToJsonElement(String(buf, 0, n, Charsets.UTF_8)).jsonObject.getValue("probe").jsonObject
        assertEquals(6, probe.getValue("bands").jsonArray.size); assertEquals(6, probe.getValue("bandCount").jsonPrimitive.content.toInt())
        assertEquals(read.frames.size, probe.getValue("frames").jsonArray.size)
        // for the page's own code, in Node: node android/tools/catalog/gen_probe_golden.mjs --check-link <file>
        System.getProperty("contour.probeLinkOut")?.let { path -> File(path).resolveSibling("link-kt0231h.txt").also { it.parentFile.mkdirs() }.writeText(link + "\n") }
    }
}
