package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The owner's Echo-A (3302:12C5, SchemeNo11, 8 bands) answers band requests 8 and 9 as well, from past its table (log run 2026-12-02-dac-check-01-phone, bytes 7 to 35 of the reply as logged): 192 Hz, Q 0, type 0. A WalkPlay
 * reply counts as a band only with a type code of 1-5, a Q above 0 and a frequency of 1-24000 Hz; the read stops at the first reply that is not a band, the count is the number before it, and the template check stays strict
 * (8 bands for SchemeNo11, 10 for SchemeNo16 and 18). Every band reply of every proven WalkPlay log passes the rule (checked in [everyBandOfTheProvenLogsIsABand]).
 */
class WalkPlayOverReadTest {
    @AfterTest fun clear() { AddedDacs.set(emptyList()) }

    private fun unhex(s: String): ByteArray = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private val descriptor = unhex(
        "05 0c 09 01 a1 01 85 03 09 e9 09 ea 09 cd 09 cf 15 00 25 01 75 01 95 04 81 02 75 04 95 01 81 03 85 4b 06 01 ff 09 01 15 00 25 03 75 08 95 3f 81 03 " +
            "85 54 09 03 15 00 25 03 75 08 95 3f 81 03 85 4b 09 02 15 00 25 03 75 08 95 3f 91 02 85 54 09 04 15 00 25 03 75 08 95 3f 91 02 c0")
    private fun plan() = assertNotNull(UnknownProbe.plan(0x3302, listOf(UnknownProbe.Hid(3, descriptor)), false, audioProtocols = listOf(0x20)))

    /** A WalkPlay with [real] bands of the table (the Echo-A's band 7 as logged for the last), then, when [overRead], its two replies from past the table. */
    private class Unit(val real: Int, val overRead: Boolean) : ProbePort {
        private val tail = mapOf(
            7 to "00 00 00 40 98 36 8e 96 41 06 2a 2d 68 c9 71 69 bf f9 d5 d2 a0 0f c0 00 00 00 02 00 00",
            8 to "1f 00 3e 00 7d 00 fa 00 f4 01 e8 03 d0 07 a0 0f c0 00 c0 00 c0 00 00 00 02 02 00 00 00",
            9 to "c0 00 c0 00 c0 00 c0 00 c0 00 c0 00 00 00 00 00 00 00 00 00 c0 00 00 00 02 02 00 00 00",
        )
        private fun hex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            val d = wire.copyOfRange(1, wire.size)
            if (d[0] != 0x80.toByte()) return null
            val reply = when (d[1].toInt()) {
                0x0C -> ByteArray(63).also { hex("80 0c 00 30 2e 32").copyInto(it) }
                0x03 -> ByteArray(63).also { hex("80 03 00 00 fd").copyInto(it) }
                0x09 -> {
                    val i = d[4].toInt()
                    ByteArray(63).also { r ->
                        r[0] = 0x80.toByte(); r[1] = 9; r[2] = 0x18; r[4] = i.toByte()
                        when {
                            i == 7 || (overRead && i in 8..9) -> hex(tail.getValue(i)).copyInto(r, 7)
                            i < real -> { val f = 100 * (i + 1); r[27] = f.toByte(); r[28] = (f shr 8).toByte(); r[29] = 192.toByte(); r[33] = 2 }
                            else -> return null
                        }
                    }
                }
                else -> null
            }
            return reply?.takeIf(match)
        }
        override fun pause(ms: Long) {}
    }

    @Test fun `bands 8 and 9 read from past the table are not bands - the Echo-A has 8, is complete, and gets its SchemeNo11 template`() {
        val read = UnknownRead.read(plan(), Unit(real = 8, overRead = true))
        assertEquals(8, read.bands.size); assertEquals(8, read.bandCount)
        assertEquals(8, (read.backup as UnknownRead.WalkPlayBackup).bands.size)
        assertTrue(read.complete)
        // a SchemeNo11 pid that is not the Echo-A's own record (its record wins) is added through the Echo-A's path, strictly with 8 bands
        val pid = AddableDacs.SCHEME_11.first { it != DeviceTarget.ECHO_A.caps.productId }
        val a = assertNotNull(AddedDacs.templateFor(read, plan(), "Test Echo Path", pid))
        assertEquals(AddedDac.Kind.WALKPLAY_ECHO, a.kind); assertEquals(8, a.bands)
        // the template check stays strict: ten real bands on a SchemeNo11 pid, or eight on a SchemeNo16 pid, are no template
        val ten = UnknownRead.read(plan(), Unit(real = 10, overRead = false))
        assertEquals(10, ten.bands.size)
        assertNull(AddedDacs.templateFor(ten, plan(), "Test Echo Path", pid), "10 bands on a SchemeNo11 pid")
        assertNull(AddedDacs.templateFor(read, plan(), "Test Max Path", AddableDacs.SCHEME_16.first()), "8 bands on a SchemeNo16 pid")
        assertNotNull(AddedDacs.templateFor(ten, plan(), "Test Max Path", AddableDacs.SCHEME_16.first()), "10 bands on a SchemeNo16 pid")
    }

    @Test fun `every band of the proven logs is a band`() = everyBandOfTheProvenLogsIsABand()

    private fun everyBandOfTheProvenLogsIsABand() {
        val names = listOf("trn/eq-pk", "trn/eq-ls", "max/eq-pk-edge", "max/eq-ten-bands", "max/eq-shelf", "space-2/eq-edge-pk-f-min-gain-max-q-min", "space-2/eq-edge-pk-f-max-gain-min-q-max",
            "space-2/eq-edge-lp-high-corner", "space-2/eq-edge-hp-20-hz-ish-low-corner", "space-2/eq-type-lp", "space-2/eq-type-hp", "max/pass-hp", "max/pass-lp").map { "proven/$it.log" } + "echo-a-read-195126.log"
        var checked = 0
        for (n in names) {
            val text = requireNotNull(javaClass.getResourceAsStream("/bench/$n"), { n }).bufferedReader().readText()
            for (line in text.lines().map { it.substringBefore('#').trim() }.filter { it.startsWith("RX 4b 80 09") }) {
                val b = line.split(Regex("\\s+")).drop(2).map { it.toInt(16) }
                val freq = b[27] or (b[28] shl 8); val q = b[29] or (b[30] shl 8); val type = b[33]
                if (freq == 0xFFFF && q == 0xFFFF) continue
                assertTrue(type in 1..5 && q > 0 && freq in 1..24000, "$n: type $type Q $q freq $freq")
                checked++
            }
        }
        println("WalkPlay over-read rule: $checked band replies of ${names.size} proven logs, all pass")
        assertTrue(checked > 100)
    }
}
