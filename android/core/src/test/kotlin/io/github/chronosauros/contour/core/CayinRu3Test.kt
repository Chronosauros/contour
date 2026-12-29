package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.CayinRu3
import io.github.chronosauros.contour.family.walkplay.CayinRu3BoundDevice
import io.github.chronosauros.contour.family.walkplay.WalkPlayFamilyDriver
import io.github.chronosauros.contour.usb.sim.SimCayinRu3
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import kotlin.test.*
import kotlinx.serialization.json.*

/** NEW DAC, TEST EQ, the codec and the allow-list on a simulated Cayin RU3 (issue #114). */
class CayinRu3Test {
    private val name = "Cayin RU3 (U2)"
    private val vid = 0x2D87
    private val pid = 0x003B

    private class Store : UnknownTest.BackupStore {
        val data = mutableMapOf<String, String>()
        override fun save(key: String, json: String) { data[key] = json }
        override fun load(key: String) = data[key]
        override fun delete(key: String) { data.remove(key) }
    }

    private fun beta(block: () -> Unit) = Proven.asReleaseChannel(ReleaseChannel.BETA) { block() }
    private fun plan(product: String? = name, pid: Int = this.pid, vid: Int = this.vid,
                     descriptor: ByteArray = SimCayinRu3.DESCRIPTOR, dfu: Boolean = false) =
        UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(0, descriptor)), dfu, pid, productName = product)
    private fun ru3Plan() = assertNotNull(plan())
    private fun test(u: SimCayinRu3, store: Store = Store()) =
        UnknownTest.run(UnknownTest.Consent.fromTap(), ru3Plan(), u, store, name, pid)
    private fun template(r: UnknownRead.Result) = AddedDacs.templateFor(r, ru3Plan(), name, pid)
    private fun bytes(hex: String) = hex.replace(" ", "").hexToByteArray()
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it.toInt() and 255) }
    private fun le(b: ByteArray, at: Int, n: Int) = (0 until n).fold(0) { all, i -> all or ((b[at + i].toInt() and 255) shl (8 * i)) }
    private fun words(body: ByteArray) = List(5) { le(body, 4 + 4 * it, 4) }

    // ---- the words, computed here on their own -------------------------------------------------------------------------------

    private fun word(x: Double): Int {
        val n = BigDecimal(x).multiply(BigDecimal.valueOf(1L shl 31)).setScale(0, RoundingMode.HALF_UP).toBigInteger()
        val low = n.mod(BigInteger.ONE.shiftLeft(32)).toLong()
        return if (low == 0x80000000L) Int.MAX_VALUE else low.toInt()
    }

    private fun ratios(hz: Int, q256: Int, gain256: Int): List<Double> {
        val a = Math.pow(10.0, gain256 / 10240.0)
        val w = hz * (Math.PI / 48000)
        val alpha = Math.sin(w) * 128 / q256
        val a0 = 1 + alpha / a
        val middle = -2 * Math.cos(w) / a0
        return listOf((1 + alpha * a) / a0, middle, (1 - alpha * a) / a0, middle, (1 - alpha / a) / a0)
    }

    private fun assertBody(body: ByteArray, band: Int, hz: Int, q256: Int, gain256: Int) {
        assertEquals(33, body.size)
        assertEquals(listOf(9, band, 0, 0), body.take(4).map { it.toInt() })
        ratios(hz, q256, gain256).map(::word).zip(words(body)).forEachIndexed { i, (want, got) ->
            assertTrue(kotlin.math.abs(want - got) <= 1, "word $i of $hz Hz: $want, $got")
        }
        assertEquals(listOf(hz, q256, gain256 and 0xFFFF), listOf(le(body, 24, 2), le(body, 26, 2), le(body, 28, 2)))
        assertEquals(listOf(2, 0, 1), body.drop(30).map { it.toInt() })
    }

    @Test fun codecFlatBoostCutEdgesAndWrap() {
        val centres = listOf(32, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        centres.forEachIndexed { i, hz ->
            val body = CayinRu3.filler(i)
            assertBody(body, i, hz, 182, 0)
            val w = words(body)
            assertEquals(Int.MAX_VALUE, w[0], "b0 of a flat band is 2^31, written as 7FFFFFFF")
            assertEquals(w[1], w[3])
            assertEquals(w[2], w[4])
        }
        assertBody(CayinRu3.encode(3, 1000.0, 6.0, 1.0), 3, 1000, 256, 1536)
        assertBody(CayinRu3.encode(9, 4000.0, -3.5, 1.41), 9, 4000, 361, -896)
        assertBody(CayinRu3.encode(0, 30.0, 9.0, 0.35), 0, 30, 90, 2304)
        assertBody(CayinRu3.encode(1, 16000.0, -6.0, 2.0), 1, 16000, 512, -1536)
        // a1 over a0 is about -2 at 30 Hz: x 2^31 leaves the signed range and comes back positive
        val low = CayinRu3.encode(0, 30.0, 0.0, 0.71)
        assertTrue(ratios(30, 182, 0)[3] < -1.9)
        assertTrue(words(low)[3] > 0, "wrapped modulo 2^32")
        // fields are rounded to the nearest, and the words come from the rounded fields
        val odd = CayinRu3.encode(2, 1000.6, 1.965, 0.344)
        assertBody(odd, 2, 1001, 88, 503)
        val raw = CayinRu3.raw(odd)
        assertContentEquals(odd, CayinRu3.encode(2, raw.hz.toDouble(), raw.gainDb, raw.q))
    }

    // ---- who is asked --------------------------------------------------------------------------------------------------------

    @Test fun onlyTheExactIdentityGetsAPlanAndOnlyInBetaAndReview() {
        Proven.asReleaseChannel(ReleaseChannel.RELEASE) { assertNull(plan()) }
        for (channel in listOf(ReleaseChannel.BETA, ReleaseChannel.REVIEW)) Proven.asReleaseChannel(channel) {
            val p = assertNotNull(plan())
            assertSame(UnknownProbe.ru3, p.row)
            assertEquals("WalkPlay", p.family.label)
            assertNull(p.writeRefusal, "no UAC rule here")
        }
        beta {
            for (other in listOf(null, "", "Cayin RU3", name.lowercase(), "$name ")) assertNull(plan(other), "$other")
            assertNull(plan(pid = 0x003A))
            assertNull(plan(vid = 0x2D88))
            assertNull(plan(dfu = true))
            assertNotSame(UnknownProbe.ru3, plan(vid = 0x3302)?.row)
            val start = "050c0901a101854b0601ff150026ff007508"
            assertNotNull(plan(descriptor = bytes(start + "953f0901810209029102c0")))
            assertNull(plan(descriptor = bytes(start + "950a09018102953f09029102c0")), "Input is not 63")
            assertNull(plan(descriptor = bytes(start + "953f09018102950a09029102c0")), "Output is not 63")
            assertNull(plan(descriptor = bytes(start + "953f09018102050c09029102c0")), "Output off page FF01")
        }
    }

    // ---- the read ------------------------------------------------------------------------------------------------------------

    @Test fun readsTheWholeBankInCustomPeq() = beta {
        val u = SimCayinRu3()
        val r = UnknownRead.read(ru3Plan(), u)
        assertTrue(r.answered && r.complete, r.notes.toString())
        assertEquals("Cayin RU3: its own commands, not the WalkPlay ones", r.notes.first())
        assertEquals("V1.0.3", r.firmware)
        assertEquals(9, r.slot)
        assertEquals("Custom PEQ", r.slotLabel)
        assertNull(r.preampDb)
        assertEquals(listOf(32L, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000), r.bands.map { it.f })
        assertTrue(r.bands.all { it.type == "PEAK" && it.g == 0.0 && it.q == 0.71 && it.enabled })
        assertEquals(listOf("VERSION", "MODE") + List(10) { "BAND$it" }, r.frames.map { it.op })
        assertEquals("80 09 21 09 03", r.frames.single { it.op == "BAND3" }.txHex)
        assertTrue(u.writes.isEmpty() && u.refused.isEmpty())
        assertNull(UnknownTest.offer(r, ru3Plan(), name, pid))
        assertEquals(AddedDac(AddedDac.Kind.CAYIN_RU3, vid, pid, name, 10), template(r))
    }

    @Test fun aLostReplyIsAskedAgainFourTimes() = beta {
        val u = SimCayinRu3().apply { lose = setOf(1, 3, 4, 5) }
        val r = UnknownRead.read(ru3Plan(), u)
        assertTrue(r.complete, r.notes.toString())
        assertEquals(16, u.reads)
        val gone = SimCayinRu3().apply { lose = setOf(3, 4, 5, 6) }
        val half = UnknownRead.read(ru3Plan(), gone)
        assertFalse(half.complete)
        assertTrue(half.bands.isEmpty())
        assertEquals(6, gone.reads)
        assertEquals(UnknownTest.INCOMPLETE_BACKUP, UnknownTest.offer(half, ru3Plan(), name, pid))
        assertNull(template(half))
    }

    // ---- TEST EQ -------------------------------------------------------------------------------------------------------------

    @Test fun testEqWritesBandZeroInRamAndPutsTheSameBytesBack() = beta {
        val u = SimCayinRu3()
        val before = u.ram.map { it.copyOf() }
        val store = Store()
        val t = test(u, store)
        assertTrue(t.passed, "${t.status} ${t.reason}")
        assertEquals(4, u.writes.size, "${u.writes}")
        val written = bytes(u.writes[0])
        assertEquals("01 09 21", hex(written.copyOf(3)))
        assertBody(written.copyOfRange(3, written.size), 0, 1000, 256, -256)
        assertEquals("01 0A 04 09 00 FF FF", u.writes[1])
        assertEquals("01 09 21 " + hex(before[0]), u.writes[2])
        assertEquals("01 0A 04 09 00 FF FF", u.writes[3])
        u.ram.forEachIndexed { i, body -> assertContentEquals(before[i], body) }
        u.flash.forEachIndexed { i, body -> assertContentEquals(before[i], body) }
        assertEquals(0, u.saves)
        assertTrue(store.data.isEmpty() && u.refused.isEmpty())
        val c = t.comparison
        assertEquals(setOf("before", "test", "back", "restore", "restored"), c.keys)
        assertTrue(c.values.all { Regex("[0-9a-f]{32,74}").matches(it) }, "$c")
        assertEquals(c["before"], c["restored"])
        assertNotEquals(c["before"], c["back"])
        assertEquals(listOf(66, 72, 66, 72, 66), listOf("before", "test", "back", "restore", "restored").map { c.getValue(it).length })
    }

    @Test fun anInterruptedTestIsPutBackAtTheNextRead() = beta {
        val u = SimCayinRu3()
        val original = u.ram[0].copyOf()
        val store = Store()
        var cut = false
        // the cable goes right after the test band has left
        val port = object : ProbePort by u {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean) =
                if (cut) throw IOException("unplugged") else u.exchange(wire, timeoutMs, match)
            override fun send(wire: ByteArray) {
                if (cut) throw IOException("unplugged")
                u.send(wire)
                cut = true
            }
        }
        val t = UnknownTest.run(UnknownTest.Consent.fromTap(), ru3Plan(), port, store, name, pid)
        assertTrue(t.backupKept, "${t.status}")
        assertEquals(1, store.data.size)
        assertFalse(original.contentEquals(u.ram[0]))
        // in another mode nothing is written and the backup stays
        u.mode = 1
        u.writes.clear()
        assertFalse(UnknownTest.restorePending(ru3Plan(), u, store, name, pid))
        assertTrue(u.writes.isEmpty())
        assertEquals(1, store.data.size)
        u.mode = 9
        assertTrue(UnknownTest.restorePending(ru3Plan(), u, store, name, pid))
        assertContentEquals(original, u.ram[0])
        assertEquals(listOf("01 09 21 " + hex(original), "01 0A 04 09 00 FF FF"), u.writes)
        assertTrue(store.data.isEmpty() && u.refused.isEmpty())
    }

    @Test fun aPowerCycleAlreadyPutTheBandBack() = beta {
        val u = SimCayinRu3()
        val store = Store()
        var cut = false
        val port = object : ProbePort by u {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean) =
                if (cut) throw IOException("unplugged") else u.exchange(wire, timeoutMs, match)
            override fun send(wire: ByteArray) { u.send(wire); cut = true }
        }
        UnknownTest.run(UnknownTest.Consent.fromTap(), ru3Plan(), port, store, name, pid)
        u.boot()
        u.writes.clear()
        assertTrue(UnknownTest.restorePending(ru3Plan(), u, store, name, pid))
        assertTrue(u.writes.isEmpty() && store.data.isEmpty())
    }

    @Test fun aWriteTheDacDoesNotStoreFailsTheTest() = beta {
        val u = SimCayinRu3().apply { drop = 1 }
        val original = u.ram[0].copyOf()
        val t = test(u)
        assertEquals(UnknownTest.Status.READBACK_MISMATCH, t.status, "${t.reason}")
        assertContentEquals(original, u.ram[0])
        assertEquals(0, u.saves)
    }

    @Test fun aPutBackTheDacDoesNotStoreIsNotSentTwice() = beta {
        val u = SimCayinRu3().apply { drop = 2 }
        val original = u.ram[0].copyOf()
        val store = Store()
        val t = test(u, store)
        assertEquals(UnknownTest.Status.RESTORE_MISMATCH, t.status, "${t.reason}")
        assertEquals(4, u.writes.size, "${u.writes}")
        assertTrue(t.backupKept)
        assertTrue(UnknownTest.restorePending(ru3Plan(), u, store, name, pid))
        assertContentEquals(original, u.ram[0])
        assertTrue(store.data.isEmpty())
    }

    @Test fun anotherModeFirmwareOrABadBandIsReadOnly() = beta {
        fun refused(why: String, reason: String, u: SimCayinRu3, hint: String = CayinRu3.UNREADABLE) {
            val r = UnknownRead.read(ru3Plan(), u)
            assertEquals(hint, UnknownTest.hint(r, ru3Plan()), why)
            assertEquals(10, r.bands.size, why)
            assertEquals(reason, UnknownTest.offer(r, ru3Plan(), name, pid), why)
            assertNull(template(r), why)
            val t = test(u)
            assertEquals(UnknownTest.Status.SKIPPED, t.status, why)
            assertEquals(reason, t.reason, why)
            assertTrue(u.writes.isEmpty() && u.refused.isEmpty(), why)
        }
        for (mode in listOf(0, 1, 8)) refused("mode $mode", UnknownTest.FACTORY_SLOT, SimCayinRu3(mode), CayinRu3.CUSTOM_PEQ_OFF)
        assertNull(UnknownTest.hint(UnknownRead.read(ru3Plan(), SimCayinRu3()), ru3Plan()), "TEST EQ is offered, the sheet shows the curve")
        assertNull(UnknownRead.read(ru3Plan(), SimCayinRu3(0)).slotLabel, "mode 0 is off, never a Custom slot")
        assertEquals("Jazz", UnknownRead.read(ru3Plan(), SimCayinRu3(1)).slotLabel)
        refused("firmware", UnknownTest.RU3_FIRMWARE, SimCayinRu3(firmware = "V1.0.2"),
            "Firmware V1.0.2: Contour writes this DAC only on V1.0.3.")
        fun bad(change: (ByteArray) -> Unit) = SimCayinRu3().apply { hold(4, ram[4].copyOf().also(change)) }
        refused("type 6", UnknownTest.INCOMPLETE_BACKUP, bad { it[30] = 6 })
        refused("type 0", UnknownTest.INCOMPLETE_BACKUP, bad { it[30] = 0 })
        refused("0 Hz", UnknownTest.INCOMPLETE_BACKUP, bad { it[24] = 0; it[25] = 0 })
        refused("Q 0", UnknownTest.INCOMPLETE_BACKUP, bad { it[26] = 0; it[27] = 0 })
    }

    // ---- the lists -----------------------------------------------------------------------------------------------------------

    private fun frame(hex: String) = CayinRu3.pad(bytes(hex))

    @Test fun theNewDacSideSendsNothingOutsideTheList() = beta {
        val p = ru3Plan()
        val original = SimCayinRu3().ram[0].copyOf()
        for (read in listOf("80 03 00", "80 0F 00", "80 23 00", "80 09 00", "80 09 00 00 00 00", "80 09 21 09 0A 00", "80 09 21 07 00 00", "80 0C 00 01"))
            assertFailsWith<IllegalArgumentException>(read) { p.wire(bytes(read)) }
        val ctx = UnknownWriteTable.Context(vid, 9, ru3Band0 = original)
        val test = CayinRu3.writeFrame(CayinRu3.encode(0, 1000.0, -1.0, 1.0))
        for (ok in listOf(test, CayinRu3.writeFrame(original), CayinRu3.applyOne())) p.wireWrite(ok, ctx)
        val never = listOf(bytes("01 0A 04 09 00 00 00"), bytes("01 01 00"), bytes("01 03 02 00 05"), bytes("01 17 00"), bytes("01 1A 01 09"),
            bytes("01 0A 04 00 00 FF FF"), CayinRu3.writeFrame(CayinRu3.filler(1)), CayinRu3.writeFrame(CayinRu3.encode(0, 1000.0, 3.0, 1.0)))
        for (data in never) assertFailsWith<IllegalArgumentException>(hex(data)) { p.wireWrite(data, ctx) }
        assertFailsWith<IllegalArgumentException> { p.wireWrite(CayinRu3.writeFrame(original), UnknownWriteTable.Context(vid, 9)) }
        assertFailsWith<IllegalArgumentException>("no write outside the test") { p.gate(byteArrayOf(0x4B) + CayinRu3.pad(test)) }
    }

    private val added = AddedDac(AddedDac.Kind.CAYIN_RU3, 0x2D87, 0x003B, "Cayin RU3 (U2)", 10)

    private fun bound(): CayinRu3BoundDevice {
        val features = Discovery.catalog.enabledFeatures(ReleaseChannel.BETA)
        val record = assertNotNull(added.runtimeRecord(features, "test"))
        return assertIs<CayinRu3BoundDevice>(WalkPlayFamilyDriver.bind(record, features))
    }

    @Test fun aReleaseHasNoRu3Record() {
        assertNull(added.runtimeRecord(Discovery.catalog.enabledFeatures(ReleaseChannel.RELEASE), "test"))
        assertEquals(setOf(FilterType.PEAK), added.offeredTypes)
        bound()
    }

    @Test fun theSessionAllowsTheThreeReadsAndItsOwnWritesOnly() {
        val d = bound()
        fun of(data: ByteArray, id: Int = 0x4B) = WalkPlayFamilyDriver.classifyFrame(d, WireFrame(TransportKind.USB_HID, id, data))
        for (read in listOf(CayinRu3.versionRead(), CayinRu3.modeRead()) + List(10) { CayinRu3.bandRead(it) })
            assertEquals(FrameClass.READ, of(CayinRu3.pad(read)), hex(read))
        fun accepted(data: ByteArray) = assertEquals(FrameClass.WRITE_PERSISTENT, of(CayinRu3.pad(data)), hex(data))
        fun refused(data: ByteArray, why: String = hex(data)) = assertEquals(FrameClass.FORBIDDEN, of(data), why)
        accepted(CayinRu3.applyAll())
        accepted(CayinRu3.save())
        refused(CayinRu3.pad(CayinRu3.applyOne()))
        for (cmd in listOf(0x03, 0x17, 0x1E, 0xFF, 0x05, 0x04, 0x08, 0x0D, 0x00, 0x1D, 0x21, 0x22, 0x23)) {
            for (tail in listOf("00", "02 00 00")) refused(frame("01 %02X %s".format(cmd, tail)))
            refused(frame("80 %02X 00".format(cmd)))
        }
        refused(frame("01 1A 01 09"), "no mode select")
        refused(frame("01 01 01"))
        refused(frame("01 0A 04 00 00 FF FF"), "the WalkPlay apply")
        // bands: the ends of the ranges pass
        for (body in listOf(CayinRu3.filler(0), CayinRu3.encode(9, 30.0, -6.0, 0.35), CayinRu3.encode(0, 16000.0, 9.0, 2.0)))
            accepted(CayinRu3.writeFrame(body))
        val good = CayinRu3.encode(0, 1000.0, 3.0, 1.0)
        fun changed(why: String, change: (ByteArray) -> Unit) = refused(CayinRu3.pad(CayinRu3.writeFrame(good.copyOf().also(change))), why)
        changed("low shelf") { it[30] = 1 }
        changed("byte 34") { it[31] = 1 }
        changed("byte 35") { it[32] = 0 }
        changed("a word off by one") { it[8] = (it[8] + 1).toByte() }
        changed("band 10") { it[1] = 10 }
        for (out in listOf(CayinRu3.encode(0, 29.0, 0.0, 1.0), CayinRu3.encode(0, 16001.0, 0.0, 1.0), CayinRu3.encode(0, 1000.0, 9.01, 1.0),
            CayinRu3.encode(0, 1000.0, -6.01, 1.0), CayinRu3.encode(0, 1000.0, 0.0, 0.34), CayinRu3.encode(0, 1000.0, 0.0, 2.01)))
            refused(CayinRu3.pad(CayinRu3.writeFrame(out)))
        assertEquals(FrameClass.FORBIDDEN, of(CayinRu3.pad(CayinRu3.save()), 0x07))
        assertEquals(FrameClass.FORBIDDEN, of(CayinRu3.pad(CayinRu3.save()).copyOf(62)))
    }

    @Test fun editorRangesAreRefusedByTheCodecToo() {
        val d = bound()
        fun band(type: FilterType = FilterType.PEAK, hz: Double = 1000.0, gain: Double = 1.0, q: Double = 1.0) = Band("x", type, hz, gain, q)
        val edges = listOf(band(hz = 30.0), band(hz = 16000.0), band(gain = -6.0), band(gain = 9.0), band(q = 0.35), band(q = 2.0))
        assertEquals(emptyList(), CayinRu3.issues(d, edges))
        for (bad in listOf(band(FilterType.LOW_SHELF), band(FilterType.LOW_PASS), band(hz = 29.9), band(hz = 16000.1), band(gain = -6.1),
            band(gain = 9.1), band(q = 0.34), band(q = 2.01), band(q = Double.NaN)))
            assertTrue(CayinRu3.issues(d, listOf(bad)).isNotEmpty(), "$bad")
        assertTrue(CayinRu3.issues(d, List(11) { band() }).isNotEmpty())
    }

    @Test fun theReportSaysPeakOnlyUnderTheWalkPlayLabel() = beta {
        val u = SimCayinRu3()
        val p = ru3Plan()
        val read = UnknownRead.read(p, u)
        val t = test(u)
        val usb = UnknownReport.Usb(vid, pid, name, "Cayin", "1.00", "HID", emptyList())
        val report = UnknownReport.fullPayload(usb, UnknownReport.Env("test", "17", 37, "2.0.0", "beta"),
            UnknownProbe.Outcome(listOf(UnknownProbe.Hid(0, SimCayinRu3.DESCRIPTOR)), p, read), t, null)
        val probe = report.getValue("probe").jsonObject
        assertEquals("WalkPlay", probe.getValue("family").jsonPrimitive.content)
        assertEquals("Custom PEQ", probe.getValue("slot").jsonObject.getValue("label").jsonPrimitive.content)
        val notes = probe.getValue("notes").jsonArray.map { it.jsonPrimitive.content }
        assertTrue("PEAK only, 10 bands, -6 to +9 dB, Q 0.35 to 2; no range or sound measured by Contour" in notes, "$notes")
        assertTrue(notes.none { "SchemeNo18" in it })
    }
}
