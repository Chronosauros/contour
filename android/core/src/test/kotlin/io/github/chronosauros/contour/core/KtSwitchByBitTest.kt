package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.ktmicro.KtModelSpec
import io.github.chronosauros.contour.core.native.KtFixtures
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A KT record whose EQ switch (register 0x24) holds 0 or 1 reads and sends. The Kiwi Ears tool at equalizer.kiwiears.com writes 1 (0 when its EQ is turned off) and SAVEs it; Contour 1.9.6 refused
 * such a read ("Unqualified KT EQ enable value", the app's "Couldn't talk to the DAC"). The units are replayed from the real reads after the Kiwi tool's write on the owner's units (10.12.2026):
 * `kt-switch/ad1-switch-1.json` (Kiwi Ears AD1, run 2026-12-10-kiwi-ears-ad1-04-mac-preset) and `kt-switch/allegro-mini-kiwi-tool.json` (Allegro Mini, run 2026-12-10-kiwi-ears-allegro-mini-01-mac-kiwitool),
 * with 0x24 as read (01) and set to 00.
 */
class KtSwitchByBitTest {
    /** A unit answering the registers of a real read (`"0xNN": "<10 bytes of the reply>"`), keeping what is written (ack 3 in byte 6, as the units answer). */
    class Replay(resource: String, switch: Int? = null) : NativePort {
        override val deviceKey = "kt"
        val regs = HashMap<Int, ByteArray>()
        val writes = ArrayList<Pair<Int, List<Int>>>()
        init {
            val text = requireNotNull(javaClass.getResource("/kt-switch/$resource")) { resource }.readText()
            Regex("\"0x([0-9A-Fa-f]{2})\":\\s*\"([0-9A-Fa-f ]+)\"").findAll(text).forEach { m ->
                val bytes = m.groupValues[2].trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }
                regs[m.groupValues[1].toInt(16)] = bytes.subList(6, 10).toByteArray()
            }
            if (switch != null) regs.getValue(0x24)[0] = switch.toByte()
        }
        override fun guard() {}
        override fun pause(ms: Long) {}
        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {}
        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            val reg = payload[0].toInt() and 255
            val out = payload.copyOf()
            if ((payload[4].toInt() and 255) == KtMicroCodec.WRITE) {
                writes += reg to payload.copyOfRange(6, 10).map { it.toInt() and 255 }
                regs[reg] = payload.copyOfRange(6, 10); byteArrayOf(3, 0, 0, 0).copyInto(out, 6)
            } else (regs[reg] ?: throw java.io.IOException("no answer")).copyInto(out, 6)
            return out.takeIf(matches) ?: throw java.io.IOException("no match")
        }
        val switch get() = regs.getValue(0x24)[0].toInt() and 255
    }

    private val ad1 = requireNotNull(TestDac.KIWI_EARS_AD1.ktMicro)
    private val allegro = requireNotNull(TestDac.ALLEGRO_MINI.ktMicro)
    private fun unit(m: KtModelSpec, switch: Int? = null) = Replay(if (m == ad1) "ad1-switch-1.json" else "allegro-mini-kiwi-tool.json", switch)

    private val profile = Profile("id", "t", bands = listOf(
        Band("a", FilterType.PEAK, 100.0, 3.0, 1.0), Band("b", FilterType.PEAK, 1000.0, -2.5, 2.0), Band("c", FilterType.PEAK, 8000.0, 1.5, 0.7)), preampDb = 0.0, createdAt = 0, updatedAt = 0)

    /** Read, send [profile] as the app does, read back: VERIFIED, and the switch reads [after]. */
    private fun send(m: KtModelSpec, switch: Int?, after: Int, switchWritten: Boolean) {
        val u = unit(m, switch)
        val before = KtMicroSession(m, u).read()
        assertEquals(switch ?: 1, before.eqControl)
        assertEquals((switch ?: 1) and 1 == 1, before.eqEnabled)
        val plan = KtMicroCodec.compile(profile, before, m.sendEqEnabled)
        val outcome = KtMicroSession(m, u).write(profile, explicitHold = true, eqEnabled = m.sendEqEnabled)
        assertTrue(outcome.pending || outcome.verified, outcome.toString())
        assertEquals(switchWritten, u.writes.any { it.first == 0x24 }, "a switch frame: ${u.writes}")
        assertEquals(after, u.switch)
        val back = KtMicroSession(m, u).read()
        assertTrue(KtMicroCodec.mismatches(plan, back).isEmpty(), KtMicroCodec.mismatches(plan, back).joinToString())
        assertEquals(listOf(100, 1000, 8000), back.bands.take(3).map { m.intendedFrequency(it.storedFrequencyHz).toInt() })
    }

    @Test fun `every KT record reads the switch by bit 0`() {
        for (t in listOf(TestDac.ALLEGRO_MINI, TestDac.JCALLY_JM12, TestDac.KIWI_EARS_AD1, TestDac.MOONDROP_CHU_II_DSP)) assertTrue(requireNotNull(t.ktMicro).eqSwitchBit, t.toString())
        assertTrue(KtFixtures.allModels.all { it.eqSwitchBit })
        // the read-back stays exact for the records on the rig; bit 0 only for the AD1 Pro (as in 1.9.6)
        assertFalse(ad1.eqSwitchLooseVerify); assertFalse(allegro.eqSwitchLooseVerify)
    }

    @Test fun `AD1 after the Kiwi tool (0x24 = 01) reads ON, a send keeps it 1 without a switch frame, VERIFIED`() = send(ad1, null, after = 1, switchWritten = false)

    @Test fun `AD1 with the Kiwi tool's EQ off (0x24 = 00) reads OFF, the send turns it on as 1, VERIFIED`() = send(ad1, 0, after = 1, switchWritten = true)

    @Test fun `Allegro Mini after the Kiwi tool (0x24 = 01) reads ON and a send VERIFIES`() = send(allegro, null, after = 1, switchWritten = false)

    /** The Allegro Mini's send leaves the switch as found (no `sendTurnsEqOn` in its record), as it does with 2: a 0 stays 0 (OFF), the DAC page turns it on as 1. */
    @Test fun `Allegro Mini with 0x24 = 00 reads OFF and a send leaves it as found, VERIFIED`() = send(allegro, 0, after = 0, switchWritten = false)

    @Test fun `the DAC page switch writes the value read with bit 0 changed`() {
        for (m in listOf(ad1, allegro)) {
            val u = unit(m)
            val off = KtMicroCodec.compileSwitch(KtMicroSession(m, u).read(), eqEnabled = false)
            assertEquals(0, off.expectedEqControl)
            val frame = off.frames.first().payload
            assertEquals(0x24, frame[0].toInt() and 255); assertEquals(0, frame[6].toInt())
            assertFailsWith<IllegalArgumentException> { KtMicroCodec.compileSwitch(KtMicroSession(m, u).read(), eqEnabled = true) }
            val on = KtMicroCodec.compileSwitch(KtMicroSession(m, unit(m, 0)).read(), eqEnabled = true)
            assertEquals(1, on.expectedEqControl)
        }
    }

    @Test fun `a unit at 2 or 3 gives the same frames as before (3 on, 2 off)`() {
        for (m in listOf(ad1, allegro)) {
            for (s in listOf(2, 3)) {
                val before = KtMicroSession(m, unit(m, s)).read()
                assertEquals(s == 3, before.eqEnabled)
                assertEquals(3, KtMicroCodec.compile(profile, before, true).expectedEqControl)
                assertEquals(2, KtMicroCodec.compile(profile, before, false).expectedEqControl)
                assertEquals(s, KtMicroCodec.compile(profile, before, null).expectedEqControl)
            }
        }
    }

    @Test fun `values above 3 are still refused`() {
        for (m in listOf(ad1, allegro)) assertFailsWith<IllegalArgumentException> { KtMicroSession(m, unit(m, 4)).read() }
    }
}
