package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.ktmicro.KtModelSpec
import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.core.native.KtFixtures
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.UnknownWriteTable
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A KT Micro DAC added after TEST EQ ([AddedDac] kind KT_MICRO, the design rate from [KtDesignRates]): the register written for 1000 Hz at 24 000 and at 48 000 Hz, the frames of a PEAK profile equal to the
 * relative's with the same design rate, the VERIFIED read-back, a refused shelf; the KT report-only rules; and a test band left on the DAC (restorePending). The design-rate table has its own test below. */
class AddedKtTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()); AddedDacs.setReviewRealHardware(false) }

    private val allegroName = requireNotNull(Discovery.usb("kiwi-ears-allegro-mini").productName)

    private val profile = Profile("id", "t", bands = listOf(Band("a", FilterType.PEAK, 1000.0, 3.0, 1.0), Band("b", FilterType.PEAK, 4000.0, -2.5, 2.0)), preampDb = 0.0, createdAt = 0, updatedAt = 0)

    /** A KT unit as a register store: every register is zero except the EQ switch (off) and five neutral bands. */
    private class Kt(model: KtModelSpec) : NativePort {
        override val deviceKey = "k"
        val regs = HashMap<Int, ByteArray>()
        init {
            regs[model.registers.enableRegister] = byteArrayOf(2, 0, 0, 0)
            model.registers.bands.forEachIndexed { i, _ ->
                KtMicroCodec.encodeRawBand(model.registers, KtMicroCodec.RawBand(i, 0, 1000 * (i + 1), 707, 0)).forEach { regs[it.register] = it.value.map { v -> v.toByte() }.toByteArray() }
            }
        }
        override fun guard() {}
        override fun pause(ms: Long) {}
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {}
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            val reg = payload[0].toInt() and 255
            val out = payload.copyOf()
            if ((payload[4].toInt() and 255) == KtMicroCodec.WRITE) { regs[reg] = payload.copyOfRange(6, 10); byteArrayOf(3, 0, 0, 0).copyInto(out, 6) }
            else (regs[reg] ?: ByteArray(4)).copyInto(out, 6)
            check(matches(out))
            return out
        }
    }

    private fun bandRegister(plan: KtMicroCodec.Plan, band: Int): Int {
        val f = plan.frames.first { (it.payload[0].toInt() and 255) == 0x26 + 2 * band && (it.payload[4].toInt() and 255) == KtMicroCodec.WRITE }
        return (f.payload[8].toInt() and 255) or ((f.payload[9].toInt() and 255) shl 8)
    }

    private fun planOn(model: KtModelSpec, p: Profile = profile) = KtMicroCodec.compile(p, KtMicroSession(model, Kt(model)).read(), model.sendEqEnabled)

    @Test fun `the register written for 1000 Hz is the intended frequency at 48000 Hz and half of it at 24000 Hz`() {
        val a24 = AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0117, "Test KT Twenty Four", 5, 24000)
        val a48 = AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0113, "Test KT Forty Eight", 5, 48000)
        val m24 = requireNotNull(TestDac.forAdded(a24)?.ktMicro)
        val m48 = requireNotNull(TestDac.forAdded(a48)?.ktMicro)
        assertEquals(500, bandRegister(planOn(m24), 0), "a design rate of 24000 Hz: the register for 1000 Hz is 500")
        assertEquals(1000, bandRegister(planOn(m48), 0), "a design rate of 48000 Hz: the register for 1000 Hz is 1000")
        assertEquals(2000, bandRegister(planOn(m24), 1), "4000 Hz is 2000 at 24000")
        assertEquals(4000, bandRegister(planOn(m48), 1))
        // no design rate, or one that is neither: nothing is built
        assertNull(TestDac.forAdded(a24.copy(designRateHz = null)))
        assertNull(TestDac.forAdded(a24.copy(designRateHz = 44100)))
    }

    @Test fun `a KT Micro of 24000 Hz sends the JM12's frames and one of 48000 Hz the CHU II DSP's, the EQ switch turned ON, VERIFIED, PEAK and both shelves`() {
        val t24 = requireNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0117, "Test KT Twenty Four", 5, 24000)))
        val t48 = requireNotNull(TestDac.forAdded(AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0113, "Test KT Forty Eight", 5, 48000)))
        assertTrue(t24.isTest); assertFalse(t24.readOnly); assertTrue(t24.settings.isEmpty())
        assertEquals("Test KT Twenty Four", t24.caps.name); assertEquals(AddedDac.OFFERED_TYPES, t24.caps.types); assertEquals(5, t24.caps.bands)
        fun frames(p: KtMicroCodec.Plan) = p.frames.map { it.payload.toList() }
        assertEquals(frames(planOn(requireNotNull(TestDac.JCALLY_JM12.ktMicro))), frames(planOn(requireNotNull(t24.ktMicro))), "the JM12's frames (24000 Hz, EQ switch ON when it reads OFF) for the same profile")
        assertTrue(planOn(requireNotNull(t24.ktMicro)).frames.any { (it.payload[0].toInt() and 255) == 0x24 && (it.payload[6].toInt() and 255) == KtMicroCodec.EQ_ON }, "the switch write is in the plan")
        assertEquals(frames(planOn(requireNotNull(TestDac.MOONDROP_CHU_II_DSP.ktMicro))), frames(planOn(requireNotNull(t48.ktMicro))), "the CHU II DSP's frames for the same profile")
        // VERIFIED: the unit after SAVE holds the planned registers, and a new read compares equal
        val model = requireNotNull(t24.ktMicro)
        val unit = Kt(model)
        val plan = KtMicroCodec.compile(profile, KtMicroSession(model, unit).read(), null)
        plan.frames.filter { (it.payload[4].toInt() and 255) == KtMicroCodec.WRITE }.forEach { unit.regs[it.payload[0].toInt() and 255] = it.payload.copyOfRange(6, 10) }
        val back = KtMicroSession(model, unit).read()
        assertTrue(KtMicroCodec.mismatches(plan, back, null).isEmpty(), KtMicroCodec.mismatches(plan, back, null).joinToString())
        // a pass filter is refused before anything is sent
        val pass = profile.copy(bands = profile.bands + Band("s", FilterType.LOW_PASS, 5000.0, 0.0, 0.7))
        assertTrue(t24.issues(profile).isEmpty())
        assertTrue(t24.issues(pass).single().contains("type unsupported"))
    }

    @Test fun `BASS BOOST and TREBLE BOOST go to an added KT Micro with the frames of the JM12 and the CHU II DSP, VERIFIED, and a shelf outside the JM12's limits is refused as it is there`() {
        fun seed(name: String, type: FilterType, f: Double, g: Double) = Profile(name, name, bands = listOf(Band("a", type, f, g, 0.7)), preampDb = 0.0, createdAt = 0, updatedAt = 0)
        val seeds = listOf(seed("BASS BOOST", FilterType.LOW_SHELF, 105.0, 5.0), seed("TREBLE BOOST", FilterType.HIGH_SHELF, 7000.0, 4.0))
        fun frames(p: KtMicroCodec.Plan) = p.frames.map { it.payload.toList() }
        for ((added, relative) in listOf(
            AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0117, "Test KT Twenty Four", 5, 24000) to TestDac.JCALLY_JM12,
            AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0113, "Test KT Forty Eight", 5, 48000) to TestDac.MOONDROP_CHU_II_DSP,
        )) {
            val t = requireNotNull(TestDac.forAdded(added))
            val model = requireNotNull(t.ktMicro); val rel = requireNotNull(relative.ktMicro)
            // addedModel uses the JM12 limits at both rates. Check both template limits independently of the USB identities.
            assertEquals(ShelfLimits(-6.0, 6.0, 0.7, 1.0), model.shelfLimits)
            assertEquals(if (added.designRateHz == 24000) 40.0 else 20.0, t.caps.freqMinHz)
            for (p in seeds) {
                assertTrue(t.issues(p).isEmpty(), "${p.name}: ${t.issues(p)}")
                assertEquals(frames(planOn(rel, p)), frames(planOn(model, p)), "${p.name}: the frames of ${rel.name}, for the same profile")
                val unit = Kt(model)
                val plan = KtMicroCodec.compile(p, KtMicroSession(model, unit).read(), model.sendEqEnabled)
                plan.frames.filter { (it.payload[4].toInt() and 255) == KtMicroCodec.WRITE }.forEach { unit.regs[it.payload[0].toInt() and 255] = it.payload.copyOfRange(6, 10) }
                val back = KtMicroSession(model, unit).read()
                assertTrue(KtMicroCodec.mismatches(plan, back, null).isEmpty(), "${p.name}: " + KtMicroCodec.mismatches(plan, back, null).joinToString())
            }
            // Both added models must still reject the same gain and Q as the JM12, even at the CHU II DSP design rate.
            val tooMuch = seed("loud", FilterType.LOW_SHELF, 105.0, 8.0)
            val tooSharp = seed("sharp", FilterType.HIGH_SHELF, 7000.0, 3.0).let { it.copy(bands = it.bands.map { b -> b.copy(q = 1.5) }) }
            for (p in listOf(tooMuch, tooSharp)) {
                val refused = KtMicroCodec.issues(requireNotNull(TestDac.JCALLY_JM12.ktMicro), p.copy(preampDb = 0.0))
                assertTrue(refused.isNotEmpty(), "JM12 refuses ${p.name}")
                assertEquals(refused.map { it.replace(TestDac.JCALLY_JM12.ktMicro!!.name, model.name) }, t.issues(p), "${p.name}: refused as on the JM12")
                assertFailsWith<IllegalArgumentException> { planOn(model, p) }
            }
            assertTrue(t.issues(profile.copy(bands = listOf(Band("a", FilterType.PEAK, 1000.0, 9.0, 1.0)))).isEmpty(), "a PEAK of +9 dB is within -12..+12")
            assertTrue(t.issues(profile.copy(bands = listOf(Band("a", FilterType.LOW_PASS, 100.0, 0.0, 0.7)))).single().contains("type unsupported"), "LOW PASS stays refused")
        }
    }

    // ---- the write test on a simulated unit -------------------------------------------------------------------------------------------------------------------------

    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private val ktDescriptor = unhex(
        "05 0c 09 01 a1 01 85 01 15 00 25 01 75 01 95 02 09 e9 09 ea 81 02 95 02 09 cd 09 cf 81 02 95 04 81 01 06 01 ff 85 4b 75 08 95 0a 09 01 81 03 " +
            "95 0a 09 02 91 02 85 54 75 08 95 0a 09 03 81 03 95 0a 09 04 91 02 c0")

    private class MemoryStore : UnknownTest.BackupStore {
        val files = HashMap<String, String>()
        override fun save(key: String, json: String) { files[key] = json }
        override fun load(key: String): String? = files[key]
        override fun delete(key: String) { files.remove(key) }
    }

    private class KtProbe(model: KtModelSpec) : ProbePort {
        val unit = Kt(model)
        var writes = 0
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            val d = wire.copyOfRange(1, wire.size)
            val reg = d[0].toInt() and 255
            val out = d.copyOf()
            if ((d[4].toInt() and 255) == KtMicroCodec.WRITE) { writes++; unit.regs[reg] = d.copyOfRange(6, 10); byteArrayOf(3, 0, 0, 0).copyInto(out, 6) }
            else (unit.regs[reg] ?: ByteArray(4)).copyInto(out, 6)
            return out.takeIf(match)
        }
        override fun pause(ms: Long) {}
    }

    private fun plan() = assertNotNull(UnknownProbe.plan(0x31B2, listOf(UnknownProbe.Hid(3, ktDescriptor)), false))
    private val allegro get() = requireNotNull(TestDac.ALLEGRO_MINI.ktMicro)
    private val tap = UnknownTest.Consent.fromTap()

    @Test fun `a KT chip with another register layout and bands that are not bands are report only, and the factory states of the records pass`() {
        val read = UnknownRead.read(plan(), KtProbe(allegro))
        assertEquals(null, UnknownTest.offer(read, plan(), "Test KT", 0x0117))
        for (pid in listOf(0x1132, 0x3006, 0x3016, 0x3001, 0x3030)) {
            assertEquals(UnknownTest.KT_OTHER_LAYOUT, UnknownTest.offer(read, plan(), "Kiwi Ears", pid), "pid $pid")
            assertNull(AddedDacs.templateFor(read, plan(), "Kiwi Ears", pid), "never added")
            val store = MemoryStore()
            val dac = KtProbe(allegro)
            val o = UnknownTest.run(tap, plan(), dac, store, "Kiwi Ears", pid)
            assertEquals(UnknownTest.Status.SKIPPED, o.status); assertEquals(UnknownTest.KT_OTHER_LAYOUT, o.reason)
            assertEquals(0, dac.writes); assertTrue(store.files.isEmpty())
        }
        for ((name, patch) in listOf<Pair<String, (HashMap<Int, ByteArray>) -> Unit>>(
            "type 9" to { r -> r[0x27] = byteArrayOf(0xE8.toByte(), 3, 9, 0) },
            "frequency 5" to { r -> r[0x26] = byteArrayOf(0, 0, 5, 0) },
            "frequency 30000" to { r -> r[0x28] = byteArrayOf(0, 0, 0x30, 0x75) },
            "Q 0" to { r -> r[0x29] = byteArrayOf(0, 0, 0, 0) },
            "Q 21" to { r -> r[0x2B] = byteArrayOf(0xD0.toByte(), 0x52, 0, 0) },
            "gain 31 dB" to { r -> r[0x2C] = byteArrayOf(0x36, 0x01, 100, 0) },
        )) {
            val dac = KtProbe(allegro).also { patch(it.unit.regs) }
            val r = UnknownRead.read(plan(), dac)
            assertEquals(UnknownTest.KT_BANDS_IMPLAUSIBLE, UnknownTest.offer(r, plan(), "Test KT", 0x0117), name)
            assertNull(UnknownTest.run(tap, plan(), dac, MemoryStore(), "Test KT", 0x0117).takeIf { it.passed }, name); assertEquals(0, dac.writes, name)
        }
        // the first read of every KT log of the repo (factory states and the state before each proven write) passes as it stands
        val logs = listOf("allegro-mini-read-232520.log", "jm12-read-constructed.log") + listOf(
            "ad1/eq-type-pk", "ad1/eq-type-hs", "ad1/eq-type-ls", "ad1/eq-edge-pk-f-max-gain-min-q-max", "chu2-dsp/eq-five-bands", "chu2-dsp/eq-type-pk", "chu2-dsp/eq-edge-pk-f-min-gain-max-q-min",
            "allegro-mini/eq-full", "jm12/eq-flat-off", "jm12/eq-pk", "jm12/eq-pk-edge",
        ).map { "proven/$it.log" }
        var checked = 0
        for (name in logs) {
            val text = requireNotNull(javaClass.getResourceAsStream("/bench/$name"), { name }).bufferedReader().readText()
            val first = HashMap<Int, ByteArray>()
            for (line in text.lines().map { it.substringBefore('#').trim() }.filter { it.startsWith("RX 4b") }) {
                val b = line.split(Regex("\\s+")).drop(2).map { it.toInt(16).toByte() }.toByteArray()
                if (b.size >= 10 && b[4] == 0x52.toByte() && (b[0].toInt() and 255) in 0x26..0x2F) first.putIfAbsent(b[0].toInt() and 255, b.copyOfRange(6, 10))
            }
            if (first.size < 10) continue
            val dac = KtProbe(allegro).also { it.unit.regs.putAll(first) }
            assertTrue(UnknownTest.ktBandsPlausible(UnknownRead.read(plan(), dac)), name)
            checked++
        }
        println("KT plausibility: $checked repo logs checked, all plausible")
        assertTrue(checked >= 8, "checked $checked")
    }

    @Test fun `a test band left on the DAC is put back by restorePending, and a band someone else changed is left alone`() {
        val original = KtProbe(allegro).unit.regs.mapValues { it.value.copyOf() }
        // the link dies right after the test write (a lost reply, the port gone): the backup stays saved and band 0 holds the test band
        fun leftBehind(dac: KtProbe, store: MemoryStore) {
            var writes = 0
            val dying = object : ProbePort by dac {
                override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                    if (writes >= 2) throw java.io.IOException("USB device gone") // after the two registers of the test band: nothing gets through
                    if ((wire[5].toInt() and 255) == KtMicroCodec.WRITE) writes++
                    return dac.exchange(wire, timeoutMs, match)
                }
            }
            val out = UnknownTest.run(tap, plan(), dying, store, "Test KT", 0x0117)
            assertTrue(out.backupKept); assertEquals(1, store.files.size)
        }
        val dac = KtProbe(allegro); val store = MemoryStore()
        leftBehind(dac, store)
        assertEquals(listOf(0xF6, 0xFF, 0xE8, 0x03), dac.unit.regs.getValue(0x26).map { it.toInt() and 255 }, "the test band is on the DAC")
        assertTrue(UnknownTest.restorePending(plan(), dac, store, "Test KT", 0x0117))
        assertTrue(store.files.isEmpty())
        assertTrue(dac.unit.regs.all { (r, v) -> v.contentEquals(original.getValue(r)) }, "every register is as it was")
        // the same, but another tool set band 0 meanwhile: nothing is written, the backup is dropped
        val other = KtProbe(allegro)
        leftBehind(other, store)
        other.unit.regs[0x26] = byteArrayOf(0x10, 0, 0x55, 0x01)
        val writes = other.writes
        assertTrue(UnknownTest.restorePending(plan(), other, store, "Test KT", 0x0117))
        assertEquals(writes, other.writes)
        assertEquals(0x55, other.unit.regs.getValue(0x26)[2].toInt())
        assertTrue(store.files.isEmpty())
    }

    @Test fun `the design rate comes from the table by VID and PID, and any other KT Micro is report only with a note that says so, with the tone probe off and a rate assumed for it with the probe on`() {
        val read = UnknownRead.read(plan(), KtProbe(allegro))
        fun planOf(vid: Int) = assertNotNull(UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, ktDescriptor)), false))
        // 24000: the maker's KT-0211L ids; 48000: KT-0113L (AD1 Pro, measured on the CHU II DSP); the rows hold with either switch. 31B2:0111 is a row under the names of the Allegro Mini and the JM12, which are records: only the review hook lets one through templateFor
        val rows = listOf(Triple(0x31B2, 0x0111, 24000), Triple(0x31B2, 0x0117, 24000), Triple(0x31B2, 0x011B, 24000), Triple(0x3302, 0x20E3, 24000), Triple(0x3302, 0x2043, 24000), Triple(0x31B2, 0x0113, 48000))
        for (probe in listOf(false, true)) Proven.asChannel(BuildChannel.PERF) {
            AddedDacs.setReviewRealHardware(true)
            for ((vid, pid, rate) in rows) {
                val a = assertNotNull(AddedDacs.templateFor(read, planOf(vid), if (pid == 0x0111) allegroName else "Test KT $pid", pid, ktRateTester = probe, u3Tester = true), "%04X:%04X".format(vid, pid))
                assertEquals(AddedDac.Kind.KT_MICRO, a.kind); assertEquals(rate, a.designRateHz); assertEquals(vid, a.vid)
            }
            AddedDacs.setReviewRealHardware(false)
        }
        // 3302:12C3 (KT-12C3L), another layout and anything unknown: the test and, with the probe off, the report only; 3302:2017 is known from the chip name and nobody has reported a name for it, so it is one of them under any name
        val unknown = listOf(0x3302 to 0x12C3, 0x31B2 to 0x0123, 0x31B2 to 0x3001, 0x3302 to 0x0111)
        for ((vid, pid) in unknown) {
            assertNull(AddedDacs.templateFor(read, planOf(vid), "Test KT $pid", pid, ktRateTester = false), "%04X:%04X".format(vid, pid))
            assertEquals("design rate unknown for this product id: report only", KtDesignRates.note(vid, pid, "Test KT $pid", ktRateTester = false), "note of %04X:%04X".format(vid, pid))
        }
        for (n in listOf("Test KT 2017", "KT USB Audio", allegroName)) {
            assertNull(AddedDacs.templateFor(read, planOf(0x3302), n, 0x2017, ktRateTester = false), n)
            assertEquals("design rate: 3302:2017 is known from the chip name for no reported product name: report only", KtDesignRates.note(0x3302, 0x2017, n, ktRateTester = false))
            assertEquals(24000, assertNotNull(AddedDacs.templateFor(read, planOf(0x3302), n, 0x2017, ktRateTester = true), n).designRateHz)
            assertEquals(KtDesignRates.Basis.ASSUMED, KtDesignRates.rateFor(0x3302, 0x2017, n, ktRateTester = true)?.basis)
        }
        // with the probe on, an id of the layout from 0x26 gets 24000 Hz assumed; a chip with another layout (31B2:3001) stays report only
        for ((vid, pid) in unknown) {
            val a = AddedDacs.templateFor(read, planOf(vid), "Test KT $pid", pid, ktRateTester = true)
            if (pid == 0x3001) { assertNull(a); assertTrue(KtDesignRates.note(vid, pid, "Test KT $pid", ktRateTester = true).contains("unknown")) }
            else assertEquals(24000, assertNotNull(a, "%04X:%04X".format(vid, pid)).designRateHz)
        }
        // the note says which rate and whether it is measured on this product id or taken from the chip name
        assertEquals("design rate 24000 Hz: measured on this product id", UnknownReport.rateNote(0x31B2, 0x0111, allegroName))
        assertEquals("design rate 24000 Hz: from the chip name KT-0211L, not measured on this product id", UnknownReport.rateNote(0x31B2, 0x0117, "Test KT"))
        assertEquals("design rate 48000 Hz: measured on this product id", UnknownReport.rateNote(0x31B2, 0x0113, "Test KT"))
        assertEquals(if (KtDesignRates.ktRateEnabled) 8 else 7, KtDesignRates.TABLE.size)
    }

    @Test fun exactKtIdentitiesAndSwitches() {
        val bal = "KiwiEars Allegro BAL"
        val cm = "UGREEN CM991 USB Audio"
        for ((vid, pid, name) in listOf(Triple(0x0BDA, 0x0023, bal), Triple(0x2B89, 0x7565, cm))) {
            // #80 is identical to the Allegro Mini. #82 has a different consumer collection.
            val hid = if (name == bal) UnknownProbe.Hid(2, ktDescriptor) else UnknownProbe.Hid(3, unhex(
                "05 0C 09 01 A1 01 85 01 15 00 25 01 75 01 09 E9 09 EA 09 CD 09 CF 09 E2 95 05 81 02 95 03 81 01 06 01 FF 85 4B 75 08 95 0A 09 01 81 03 75 08 95 0A 09 02 91 02 85 54 75 08 95 0A 09 03 81 03 75 08 95 0A 09 04 91 02 C0"))
            fun probe(product: String?, id: Int = pid, on: Boolean = true) = UnknownProbe.plan(
                vid, listOf(hid), false, id, productName = product, ktRateTester = on || name != bal, cm991ReadTester = on || name != cm)
            assertNull(probe(name, on = false))
            assertNull(probe(null))
            assertNull(probe(name.lowercase()))
            assertNull(probe(name, pid + 1))
            val p = assertNotNull(probe(name))
            val unit = KtProbe(allegro)
            val read = UnknownRead.read(p, unit)
            assertEquals(5, read.bands.size)
            val a = AddedDacs.templateFor(read, p, name, pid, ktRateTester = true)
            if (name == bal) {
                assertNull(KtDesignRates.find(vid, pid, ktRateTester = false))
                assertNull(KtDesignRates.rateFor(vid, pid, name, ktRateTester = false))
                assertEquals(KtDesignRates.Basis.CHIP_NAME, KtDesignRates.rateFor(vid, pid, name, ktRateTester = true)?.basis)
                val added = assertNotNull(a)
                assertEquals(24000, added.designRateHz)
                assertTrue(UnknownTest.run(tap, p, unit, MemoryStore(), name, pid).passed)
                assertTrue(assertNotNull(TestDac.forAdded(added, ktRateTester = true)).isTest)
                assertNull(TestDac.forAdded(added, ktRateTester = false))
            } else {
                assertNull(a)
                assertNotNull(UnknownTest.offer(read, p, name, pid))
                assertEquals(UnknownTest.Status.SKIPPED, UnknownTest.run(tap, p, unit, MemoryStore(), name, pid).status)
                assertEquals(0, unit.writes)
                val ctx = UnknownWriteTable.Context(vid, 0)
                val wire = unhex("4B 26 00 00 00 57 00 F6 FF E8 03")
                p.writeContext = ctx
                assertFailsWith<IllegalArgumentException> { p.gate(wire) }
                assertFailsWith<IllegalArgumentException> { UnknownWriteTable.validate(p.row, wire, ctx) }
            }
        }
    }
}
