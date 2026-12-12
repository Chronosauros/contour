package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MoondropPositionTest {
    private fun unhex(s: String): ByteArray =
        s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    private val positionDescriptor = unhex(
        "05 0C 09 01 A1 01 85 4B 75 08 95 3F 09 01 81 03 95 3F 09 02 91 02 85 54 75 08 95 3F 09 03 81 03 95 3F 09 04 91 02 C0",
    )

    private val position = MoondropCatalog.position

    private inner class FakePosition(
        var index: Int = 7,
        var ignoreSelect: Boolean = false,
        var legacyOnlySelect: Boolean = false,
        var roundPreGainHalfDb: Boolean = true,
    ) : NativePort {
        override val deviceKey = "position-test"
        val sent = ArrayList<ByteArray>()
        val banks = HashMap<Int, Array<ByteArray>>()
        var preGainQ8 = 0
        var globalGainQ8 = 0
        private val shape = NativeHidReports.parseGen1(positionDescriptor)

        init {
            val empty0 = Array(8) { i -> neutralReply(i, 0) }
            val empty7 = Array(8) { i -> neutralReply(i, 7) }
            banks[0] = empty0
            banks[7] = empty7
        }

        private fun neutralReply(i: Int, slot: Int): ByteArray {
            val w = MoondropCodec.neutralBand(i)
            val frame = MoondropCodec.bandPayload(w, slot)
            return ByteArray(63).also { out ->
                frame.copyInto(out)
                out[0] = 0x80.toByte()
                out[2] = 0x18
            }
        }

        override fun guard() {}
        override fun pause(ms: Long) {}
        override fun payloadSize(id: Int, kind: NativeHidReports.Kind) = shape.payloadSize(id, kind)

        override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
            assertEquals(0x4B, id)
            sent += payload.copyOf()
            val p = payload.copyOf(63)
            fun q8() = ((p[3].toInt() and 255) or (p[4].toInt() shl 8)).toShort().toInt()
            when {
                p[0].toInt() == 1 && p[1].toInt() == 0x0F -> if (!ignoreSelect) {
                    val b2 = p[2].toInt() and 255
                    val b3 = p[3].toInt() and 255
                    val looksFourByte = p.size >= 4 && b2 == 1 && (b3 == 0 || b3 == 7)
                    if (!legacyOnlySelect) {
                        index = if (looksFourByte) b3 else b2
                    } else if (!looksFourByte) {
                        index = b2
                    }
                }
                p[0].toInt() == 1 && p[1].toInt() == 0x09 -> {
                    val b = p[4].toInt() and 255
                    banks.getValue(index)[b] = p.copyOf().also {
                        it[0] = 0x80.toByte()
                        it[2] = 0x18
                        it[35] = index.toByte()
                    }
                }
                p[0].toInt() == 1 && p[1].toInt() == 0x23 -> {
                    val raw = q8()
                    preGainQ8 = if (roundPreGainHalfDb) MoondropCodec.nearestHalfDbQ8(raw) else raw
                }
                p[0].toInt() == 1 && p[1].toInt() == 0x03 -> globalGainQ8 = q8()
            }
        }

        override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
            assertEquals(0x4B, id)
            sent += payload.copyOf()
            val out = ByteArray(63)
            when (payload[1].toInt() and 255) {
                0x0F -> { out[0] = 0x80.toByte(); out[1] = 0x0F; out[3] = index.toByte() }
                0x09 -> banks.getValue(index)[payload[4].toInt() and 255].copyInto(out)
                0x03 -> { out[0] = 0x80.toByte(); out[1] = 0x03; out[2] = 2; out[3] = globalGainQ8.toByte(); out[4] = (globalGainQ8 shr 8).toByte() }
                0x23 -> { out[0] = 0x80.toByte(); out[1] = 0x23; out[2] = 2; out[3] = preGainQ8.toByte(); out[4] = (preGainQ8 shr 8).toByte() }
                0x0C -> { out[0] = 0x80.toByte(); out[1] = 0x0C; out[2] = 1; "0.5".toByteArray().copyInto(out, 3) }
                else -> throw IOException("unexpected request")
            }
            assertTrue(matches(out))
            return out
        }
    }

    @Test fun `Position is recognised by VID and PID regardless of product name and writable in release builds`() {
        assertSame(DeviceTarget.MOONDROP_POSITION, DeviceTarget.findDevice(0x35D8, 0x0123, "MOONDROP Position"))
        assertSame(DeviceTarget.MOONDROP_POSITION, DeviceTarget.findDevice(0x35D8, 0x0123, "MOONDROP:Gravity Position"))
        assertSame(DeviceTarget.MOONDROP_POSITION, DeviceTarget.findDevice(0x35D8, 0x0123, null))
        assertNull(DeviceTarget.find(0x35D8, 0x0123)) // 1.5 list untouched
        assertEquals("moondrop-position", DeviceTarget.recordIdOf(DeviceTarget.MOONDROP_POSITION))
        Proven.asChannel(BuildChannel.RELEASE) {
            assertFalse(DeviceTarget.MOONDROP_POSITION.readOnly)
            assertEquals("MOONDROP Position", DeviceTarget.MOONDROP_POSITION.caps.name)
            assertEquals(
                setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF, FilterType.LOW_PASS, FilterType.HIGH_PASS),
                DeviceTarget.MOONDROP_POSITION.caps.types,
            )
            assertEquals(ShelfForm.SLOPE, DeviceTarget.MOONDROP_POSITION.caps.shelfForm)
            assertEquals(1.0, DeviceTarget.MOONDROP_POSITION.caps.shelfQScale)
        }
    }

    @Test fun `Position Consumer-page HID descriptor qualifies with parseGen1 and fails vendor-only parse`() {
        assertTrue(NativeHidReports.parse(positionDescriptor, undefinedDesktop = true).rawSizes.isEmpty())
        val shape = NativeHidReports.parseGen1(positionDescriptor)
        shape.qualify(DeviceTarget.MOONDROP_POSITION, 0x4B)
        assertEquals(64, shape.rawSize(0x4B, NativeHidReports.Kind.INPUT))
        assertEquals(64, shape.rawSize(0x4B, NativeHidReports.Kind.OUTPUT))
    }

    @Test fun `Position switches from Default slot 0 to Custom slot 7 and verifies 0_5 dB rounded pre-gain`() {
        val dac = FakePosition(index = 0, roundPreGainHalfDb = true)
        val session = MoondropSession(position, dac)
        val bands = listOf(
            Band("b1", FilterType.LOW_SHELF, 105.0, 4.0, 0.7),
            Band("b2", FilterType.PEAK, 1000.0, -3.5, 1.5),
            Band("b3", FilterType.HIGH_SHELF, 8000.0, -2.0, 0.7),
        )
        val profile = Profile("p", "Test", bands = bands, preampDb = -2.65, createdAt = 0, updatedAt = 0)
        assertEquals(emptyList(), DeviceTarget.MOONDROP_POSITION.issues(profile))

        val planned = MoondropCodec.planFor(position, bands, profile.effectivePreampDb(position.shelfForm))
        assertEquals(emptyList(), planned.issues)
        val outcome = session.write(planned.bands, planned.preGainDb, explicitHold = true)
        assertTrue(outcome.verified, outcome.reason)
        assertEquals(0, session.lastBefore?.activeIndex)
        val back = assertNotNull(outcome.readback)
        assertEquals(7, back.activeIndex)
        assertEquals(-2.5, back.preGain?.db)

        val state = FamilyState.Dawn(position, back)
        assertTrue(state.matches(profile))
        assertTrue(state.holds(profile))
    }

    @Test fun `Position refuses write without touching bands if slot switch from 0 to 7 fails`() {
        val dac = FakePosition(index = 0, ignoreSelect = true)
        val session = MoondropSession(position, dac)
        val bands = MoondropCodec.planFor(position, listOf(Band("b1", FilterType.PEAK, 1000.0, 2.0, 1.0)), -2.0).bands
        val err = assertFailsWith<IllegalArgumentException> { session.write(bands, -2.0, explicitHold = true) }
        assertTrue(err.message!!.contains("Could not switch"), err.message)
        assertTrue(dac.sent.none { it[0].toInt() == 1 && it[1].toInt() == 0x09 })
    }

    @Test fun `Position exposes writable 0 DEFAULT and 7 CUSTOM choice on DAC tab and maps readings`() {
        val eqRow = DeviceTarget.MOONDROP_POSITION.settings.first { it.id == FamilySettings.EQ_INDEX }
        assertEquals(SettingKind.CHOICE, eqRow.kind)
        assertEquals(listOf("0 DEFAULT", "7 CUSTOM"), eqRow.options)
        assertEquals(listOf("0 Default", "7 Custom"), eqRow.shortOptions)
        assertEquals(MoondropCodec.CMD_EQ_ACTIVE, eqRow.writeCommand)
        assertTrue(eqRow.writeVerified)
        assertTrue(eqRow.writeEnabled)

        val dac0 = FakePosition(index = 0)
        val state0 = FamilyState.Dawn(position, MoondropSession(position, dac0).read(withPreGain = true))
        assertEquals(0, state0.readings().first { it.id == FamilySettings.EQ_INDEX }.value)

        val dac7 = FakePosition(index = 7)
        val state7 = FamilyState.Dawn(position, MoondropSession(position, dac7).read(withPreGain = true))
        assertEquals(1, state7.readings().first { it.id == FamilySettings.EQ_INDEX }.value)

        assertEquals(0, FamilySettings.positionSlotForOption(0))
        assertEquals(7, FamilySettings.positionSlotForOption(1))
        assertNull(FamilySettings.positionOptionForSlot(3))
    }

    @Test fun `Position selectIndex tries 3-byte 01 0F slot first and falls back to 4-byte 01 0F 01 slot before flash save`() {
        val legacyDac = FakePosition(index = 0, legacyOnlySelect = true)
        val sessionLegacy = MoondropSession(position, legacyDac)
        assertEquals(7, sessionLegacy.selectIndex(7, explicitUserAction = true, persist = true))
        val legacyWrites = legacyDac.sent.filter { it[0].toInt() == 1 }
        assertEquals(0x0F, legacyWrites[0][1].toInt() and 255)
        assertEquals(7, legacyWrites[0][2].toInt() and 255)
        assertEquals(0x01, legacyWrites[1][1].toInt() and 255)

        val fallbackDac = FakePosition(index = 0, legacyOnlySelect = false)
        assertEquals(7, MoondropSession(position, fallbackDac).selectIndex(7, explicitUserAction = true, persist = true))
        assertEquals(0, MoondropSession(position, fallbackDac).selectIndex(0, explicitUserAction = true, persist = true))
    }
}
