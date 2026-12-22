package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import io.github.chronosauros.contour.core.AddedAd1ProTest.Ad1Pro
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.AddedDacs
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HardeningUnknownTest {
    private val tap = UnknownTest.Consent.fromTap()
    private val name = "Test DAC"
    private val pid = 0x0117
    private val tiny = "SNOWSKY TINY B"

    private class Store(var text: String? = null, val full: Boolean = false) : UnknownTest.BackupStore {
        override fun load(key: String) = text
        override fun save(key: String, json: String) {
            if (full) throw IOException("private storage path")
            text = json
        }
        override fun delete(key: String) { text = null }
    }

    private fun report(t: UnknownTest.Outcome) = UnknownReport.payload(
        UnknownReport.Usb(0x31B2, pid, name, null, null, "HID", emptyList()),
        UnknownReport.Env("Phone", "16", 36, "1.9.8", "beta"), test = t)

    private fun kt(id: Int = pid, mapped: Boolean = true) = assertNotNull(UnknownProbe.plan(0x31B2, listOf(UnknownProbe.Hid(3,
        hex("06 01 FF 09 01 A1 01 85 4B 75 08 95 0A 81 02 91 02 C0"))), false, id, kt3016Tester = mapped))

    private fun interrupt(unit: Ad1Pro, store: Store, after: Int = 2, id: Int = pid) {
        val port = object : ProbePort by unit {
            override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
                if (unit.writes.size >= after) throw IOException("disconnected")
                return unit.exchange(wire, timeoutMs, match)
            }
        }
        assertTrue(UnknownTest.run(tap, kt(id), port, store, name, id).backupKept)
        assertEquals(after, unit.writes.size)
    }

    @Test fun exactIdentityBeforeRecovery() {
        val unit = Ad1Pro(3)
        val store = Store()
        interrupt(unit, store)
        val original = assertNotNull(store.text)
        assertEquals(UnknownTest.keyOf(0x31B2, pid, name), UnknownTest.keyOf(0x31B2, pid, "Test-DAC"))
        assertFalse(UnknownTest.restorePending(kt(), unit, store, "Test-DAC", pid))
        assertEquals(original, store.text)
        store.text = original.replace("\"pid\":$pid", "\"pid\":42")
        assertFalse(UnknownTest.restorePending(kt(), unit, store, name, pid))
        assertEquals(2, unit.writes.size)
        store.text = original
        assertTrue(UnknownTest.restorePending(kt(), unit, store, name, pid))
        assertNull(store.text)
    }

    @Test fun interruptedKtRegisterPairs() {
        for (id in listOf(pid, 0x3016)) for (after in 1..3) {
            val unit = Ad1Pro(3)
            if (id == 0x3016) {
                unit.regs[0x34] = byteArrayOf(3, 0, 0, 0)
                KtRegisterMap.kt3016.bands.forEachIndexed { i, pair ->
                    unit.regs[pair.gainFrequency] = unit.regs.getValue(0x26 + 2 * i)
                    unit.regs[pair.qType] = unit.regs.getValue(0x27 + 2 * i)
                }
            }
            val original = unit.snapshot()
            val store = Store()
            interrupt(unit, store, after, id)
            if (id == 0x3016) {
                assertFalse(UnknownTest.restorePending(kt(id, mapped = false), unit, store, name, id))
                assertEquals(after, unit.writes.size)
            }
            assertTrue(UnknownTest.restorePending(kt(id), unit, store, name, id))
            assertTrue(original.all { (r, v) -> v.contentEquals(unit.regs[r]) })
            assertNull(store.text)
        }
    }

    @Test fun ktAdmissionNeedsSwitchAndGain() {
        for (unit in listOf(Ad1Pro(4), Ad1Pro(3).also { it.regs.remove(0x66) })) {
            val plan = kt()
            val read = UnknownRead.read(plan, unit)
            assertTrue(UnknownTest.run(tap, plan, unit, Store(), name, pid).passed)
            assertNull(AddedDacs.templateFor(read, plan, name, pid))
        }
    }

    @Test fun damagedAndFutureBackupsStay() {
        val store = Store()
        interrupt(Ad1Pro(3), store)
        val valid = assertNotNull(store.text)
        for (record in listOf(valid.dropLast(1), valid.replace("\"v\":1", "\"v\":2"))) {
            store.text = record
            val unit = Ad1Pro(3)
            assertFalse(UnknownTest.restorePending(kt(), unit, store, name, pid))
            assertTrue(UnknownTest.run(tap, kt(), unit, store, name, pid).backupKept)
            assertEquals(record, store.text)
            assertTrue(unit.writes.isEmpty())
        }
    }

    @Test fun failedBackupOmitsVerify() {
        val unit = Ad1Pro(3)
        val payload = report(UnknownTest.run(tap, kt(), unit, Store(full = true), name, pid))
        assertTrue(unit.writes.isEmpty())
        assertFalse("verify" in payload)
        assertTrue("backup-save-failed" in payload.getValue("probe").jsonObject.getValue("notes").toString())
        assertFalse("private storage path" in payload.toString())
    }

    @Test fun unchangedBandIsInconclusive() {
        val unit = Ad1Pro(3)
        unit.regs[0x26] = hex("F6 FF E8 03")
        unit.regs[0x27] = hex("E8 03 00 00")
        val t = UnknownTest.run(tap, kt(), unit, Store(), name, pid)
        assertEquals(UnknownTest.Status.SKIPPED, t.status)
        assertTrue(unit.writes.isEmpty())
        assertTrue("test-band-already-matches" in report(t).toString())
    }

    // The existing sessions' first matching read replies. By default disconnect on the first write or select.
    private class Replies(session: String, val disconnect: Boolean = true) : ProbePort {
        private val data = requireNotNull(javaClass.getResourceAsStream("/probe/golden-read.json")).bufferedReader().use {
            Json.parseToJsonElement(it.readText()).jsonObject.getValue("sessions").jsonArray.map { it.jsonObject }
                .single { s -> s.getValue("name").jsonPrimitive.content == session }
        }
        val plan = assertNotNull(UnknownProbe.plan(data.getValue("vid").jsonPrimitive.int,
            listOf(UnknownProbe.Hid(3, hex(data.getValue("descriptor").jsonPrimitive.content))), false, audioProtocols = listOf(0x20)))
        private val replies = data.getValue("exchanges").jsonArray.mapNotNull { it.jsonObject.getValue("rx").jsonPrimitive.contentOrNull?.let(::hex) }
        var change: (ByteArray) -> ByteArray? = { it }
        val writes = mutableListOf<ByteArray>()
        override fun pause(ms: Long) {}
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            if (disconnect && writes.isNotEmpty()) throw IOException("disconnected")
            if (wire[1] == 1.toByte() || wire[1] == 0xAA.toByte()) {
                writes += wire
                if (disconnect) throw IOException("disconnected")
                return null
            }
            return replies.firstOrNull(match)?.copyOf()?.let(change)?.takeIf(match)
        }
    }

    @Test fun noUnlistedFiioSelect() {
        val store = Store()
        val unit = Replies("test-fiio-user1")
        assertTrue(UnknownTest.run(tap, unit.plan, unit, store, name, 0x0121).backupKept)
        val saved = assertNotNull(store.text)
        for (slot in listOf(3, null)) {
            val other = Replies("test-fiio-user1")
            other.change = { d -> if (d[4].toInt() != FiioCodec.SLOT) d else slot?.let { d[6] = it.toByte(); d } }
            assertFalse(UnknownTest.restorePending(other.plan, other, store, name, 0x0121))
            assertTrue(other.writes.isEmpty())
            assertEquals(saved, store.text)
        }
    }

    @Test fun slotDriftBeforeWriteOmitsVerify() {
        val unit = Replies("test-fiio-user1")
        var queries = 0
        unit.change = { d -> if (d[4].toInt() == FiioCodec.SLOT && ++queries > 2) d[6] = 3; d }
        val payload = report(UnknownTest.run(tap, unit.plan, unit, Store(), name, pid))
        assertTrue(unit.writes.isEmpty())
        assertFalse("verify" in payload)
        assertTrue("slot-check-failed" in payload.getValue("probe").jsonObject.getValue("notes").toString())
    }

    @Test fun moondropRejectsMixedBanks() {
        for (i in listOf(0, 3)) {
            val unit = Replies("test-walkplay-moondrop")
            unit.change = { d -> if (d[1].toInt() == 9 && d[4].toInt() == i) d[35] = 9; d }
            assertFalse(UnknownRead.read(unit.plan, unit).complete)
            assertEquals(UnknownTest.Status.SKIPPED, UnknownTest.run(tap, unit.plan, unit, Store(), name, pid).status)
            assertTrue(unit.writes.isEmpty())
        }
    }

    @Test fun differentBankKeepsRecovery() {
        for (session in listOf("test-walkplay-moondrop", "test-walkplay-micro")) {
            val unit = Replies(session)
            val store = Store()
            assertTrue(UnknownTest.run(tap, unit.plan, unit, store, name, pid).backupKept)
            val saved = assertNotNull(store.text)
            val other = Replies(session)
            other.change = { d -> d[35] = 9; d }
            assertFalse(UnknownTest.restorePending(other.plan, other, store, name, pid))
            assertEquals(saved, store.text)
            assertTrue(other.writes.isEmpty())
        }
    }

    @Test fun tinyNeedsClosingSlot() {
        val unit = Replies("test-fiio-user1")
        var queries = 0
        unit.change = { d -> if (d[4].toInt() != FiioCodec.SLOT) d else if (++queries == 1) d.also { it[6] = 3 } else null }
        val out = UnknownTest.run(tap, unit.plan, unit, Store(), tiny, pid)
        assertEquals(UnknownTest.INCOMPLETE_BACKUP, out.reason)
        assertTrue(unit.writes.isEmpty())
    }

    @Test fun tinyFirstSelectLeavesRecovery() {
        val unit = Replies("test-fiio-user1")
        val store = Store()
        val out = UnknownTest.run(tap, unit.plan, unit, store, tiny, pid)
        assertEquals(FiioCodec.SLOT, unit.writes.single()[5].toInt())
        assertTrue(out.backupKept)
        assertNull(out.foundSlot)
        assertFalse("verify" in report(out))
        val saved = assertNotNull(store.text)
        val other = Replies("test-fiio-user1")
        other.change = { d -> if (d[4].toInt() == FiioCodec.BAND) d[8] = 10; d }
        assertFalse(UnknownTest.restorePending(other.plan, other, store, tiny, pid))
        assertEquals(saved, store.text)
        assertTrue(other.writes.isEmpty())
        val original = Replies("test-fiio-user1")
        assertTrue(UnknownTest.restorePending(original.plan, original, store, tiny, pid))
        assertTrue(original.writes.isEmpty())
    }

    @Test fun tinyUnmatchedBankStaysPending() {
        val unit = Replies("test-fiio-user1", disconnect = false)
        val store = Store()
        unit.change = { d ->
            if (unit.writes.isNotEmpty()) when (d[4].toInt()) {
                FiioCodec.SLOT -> d[6] = unit.writes.last()[7]
                FiioCodec.BAND -> d[8] = 10
            }
            d
        }
        val out = UnknownTest.run(tap, unit.plan, unit, store, tiny, pid)
        assertEquals(UnknownTest.FIIO_SLOT_UNKNOWN, out.reason)
        assertTrue(out.backupKept)
        assertNotNull(store.text)
        assertEquals(listOf(160, 161, 162), unit.writes.map { it[7].toInt() and 255 })
    }

    @Test fun zeroQAndIndistinguishableFiioBands() {
        for (model in listOf(name, tiny)) for (q in listOf(0, 99, 100, 101)) {
            val unit = Replies("test-fiio-user1")
            unit.change = { d ->
                if (d[4].toInt() == FiioCodec.BAND && d[6].toInt() == 0) {
                    if (q != 0) hex("FF F6 03 E8").copyInto(d, 7)
                    d[12] = q.toByte()
                }
                d
            }
            assertEquals(UnknownTest.Status.SKIPPED, UnknownTest.run(tap, unit.plan, unit, Store(), model, pid).status)
            assertTrue(unit.writes.isEmpty())
        }
    }

    @Test fun correctiveQCannotWrapOrClamp() {
        for (original in listOf(1, 65535)) {
            val unit = Replies("test-fiio-user1", disconnect = false)
            unit.change = { d ->
                if (d[4].toInt() == FiioCodec.BAND && d[6].toInt() == 0) {
                    val q = if (unit.writes.size < 2) original else if (original == 1) 2 else 65534
                    d[11] = (q shr 8).toByte()
                    d[12] = q.toByte()
                }
                d
            }
            val out = UnknownTest.run(tap, unit.plan, unit, Store(), name, pid)
            assertTrue(out.backupKept)
            assertEquals(2, unit.writes.size)
            assertTrue("verify" in report(out))
        }
    }

    @Test fun gen1AndCapeRequireConsumerCollection() {
        for (vid in listOf(0x35D8, 0x06CB)) {
            fun plan(page: String, inside: String = "") = UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3,
                hex("$page 09 01 A1 01 ${inside}85 01 75 08 95 3D 09 00 91 02 09 00 81 02 C0"))), false, 0x1595, capeRead = true)
            assertNotNull(plan("05 0C"))
            assertNull(plan("06 01 FF"))
            assertNull(plan("06 01 FF", "05 0C "))
        }
    }

    @Test fun alreadySplitAnswer() {
        val prefix = "x".repeat(79)
        val split = (prefix + "😀").take(80)
        assertEquals(TesterAnswers(prefix, prefix), TesterAnswers(split, split).cleaned())
    }

    @Test fun tinyToneWithPadding() {
        val codec = FiioCodec(AddedDacs.tinyConfig(AddedDac(AddedDac.Kind.FIIO_TINY, 0x2972, 0x0120, tiny, 10)))
        val padded = codec.padToDeviceCount(listOf(Band("b", FilterType.PEAK, 1000.0, -12.0, 3.0)))
        val bands = codec.importExact(codec.planOnExplicitSend(padded, 0.0, 160, true).expected).bands
        assertTrue(ToneCheck.isToneBand(bands))
        assertFalse(ToneCheck.isToneBand(bands.dropLast(1) + bands.last().copy(gainDb = 1.0)))
        assertFalse(ToneCheck.isToneBand(bands.dropLast(1) + bands.last().copy(type = FilterType.HIGH_PASS)))
    }

    private companion object {
        fun hex(s: String) = s.split(' ').map { it.toInt(16).toByte() }.toByteArray()
    }
}
