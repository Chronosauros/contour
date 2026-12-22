package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.FiioBoundDevice
import io.github.chronosauros.contour.family.fiio.FiioTestLink
import io.github.chronosauros.contour.family.fiio.GaiaFrame
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropTestLink
import io.github.chronosauros.contour.family.moondropgen1.Gen1TestLink
import io.github.chronosauros.contour.family.walkplay.WalkPlayBoundDevice
import io.github.chronosauros.contour.family.walkplay.WalkPlayTestLink
import kotlin.test.*
import kotlinx.coroutines.test.runTest

internal fun testRecord(id: String) = RecordV2Loader.load(
    requireNotNull(Families::class.java.getResource("/$id.json")).readText(), id)

class PolymorphicFamilyContractTest {
    private val catalog = FeatureRegistry.parse(requireNotNull(javaClass.getResource("/features.json")).readText())
    private val enabled = FeatureRegistry.enabledIds(catalog, ReleaseChannel.BETA)
    private val profile = Profile("p", "EQ", bands = listOf(Band("pk", FilterType.PEAK, 1000.0, -3.0, 1.0)),
        preampDb = 0.0, createdAt = 0, updatedAt = 0)
    private val off = Band("off", FilterType.NOTCH, 15.0, -25.0, 15.0, enabled = false)

    @Test fun allFamiliesPlanOnlyFiniteActiveBandsAndRefuseUnauthorizedWrites() = runTest {
        val usb = mapOf<String, (BoundDevice) -> ReportLink>(
            "crinear-protocol-micro" to { WalkPlayTestLink(it as WalkPlayBoundDevice) },
            "nicehck-octave" to { WalkPlayTestLink(it as WalkPlayBoundDevice) },
            "fiio-ka15" to { FiioTestLink(it as FiioBoundDevice) },
            "snowsky-retro-nano" to { FiioTestLink(it as FiioBoundDevice) },
            "fiio-jiezi" to { FiioTestLink(it as FiioBoundDevice) },
            "snowsky-tiny-a" to { FiioTestLink(it as FiioBoundDevice) },
            "jcally-jm12" to { KtTestLink().apply { regs[0x24] = byteArrayOf(3, 0, 0, 0) } },
            "moondrop-dawn-pro-2" to { MoondropTestLink(it as MoondropBoundDevice, 7) },
            "moondrop-dusk" to { Gen1TestLink().apply { active = 0 } },
            "fosi-audio-ds3" to { FosiTestLink() },
        )
        val covered = mutableSetOf<FamilyId>()
        for ((key, link) in usb) {
            val record = testRecord(key)
            exercise(record, TransportKind.USB_HID) { DeviceLink.UsbHid(link(it)) }
            covered += record.family
        }
        assertEquals(FamilyId.entries.toSet(), covered)
        exercise(testRecord("snowsky-retro-nano"), TransportKind.BT_RFCOMM) { DeviceLink.BtRfcomm(RetroReads()) }
    }

    private suspend fun exercise(record: DeviceRecord, kind: TransportKind, link: (BoundDevice) -> DeviceLink) {
        val driver = Families[record.family]
        val route = record.transports.single { it.kind == kind }
        val unit = UnitIdentity(record.id, if (kind == TransportKind.USB_HID) "usb-hid" else "bt-rfcomm")
        val tag = "${record.id} $kind"
        assertEquals(record, driver.bind(record).record, tag)
        fun open(r: TransportSpec): WriteGuard {
            val spec = record.copy(transports = record.transports.map { if (it == route) r else it })
            val device = driver.bind(spec, enabled)
            assertEquals(spec, device.record, tag)
            assertEquals(record.id == "nicehck-octave", device.requiresTesterWatch, tag)
            assertEquals(FrameClass.FORBIDDEN, driver.classifyFrame(device, WireFrame(kind, 1, byteArrayOf(1))), tag)
            return WriteGuard(driver, device, link(device), 1, unit, r, "android", r.usb)
        }
        val guard = open(route)
        val session = guard.session
        val state = session.readState()
        assertEquals(unit, state.unit, tag)
        assertFalse(state.readOnly, tag)
        val slot = assertNotNull(state.activeSlot, tag)
        assertEquals(SlotKind.USER, slot.kind, tag)
        fun plan(bands: List<Band>) = session.planWrite(profile.copy(bands = bands), slot, state)
        for (invalid in listOf(off.copy(freqHz = Double.NaN), off.copy(q = Double.POSITIVE_INFINITY),
            off.copy(gainDb = Double.NEGATIVE_INFINITY))) {
            assertIs<WritePlan.Rejected>(plan(profile.bands + invalid), tag)
        }
        val plain = assertIs<WritePlan.Ready>(plan(profile.bands), tag)
        val sound = session.asPlayed(plain, 48000)
        assertEquals(record.peq.acoustic.dspExecution.value == DspExecution.UNKNOWN, sound.isEmpty(), tag)
        assertTrue(plain.fingerprint.isNotBlank())
        val disabled = List(record.peq.stored.bands.value) { off.copy(id = "off$it") }
        val ready = assertIs<WritePlan.Ready>(plan(disabled + profile.bands + off), tag)
        assertEquals(plain, ready, tag)
        assertEquals(sound, session.asPlayed(ready, 48000), tag)

        suspend fun refused(g: WriteGuard, current: DacState, r: TransportSpec, epoch: Long, code: WriteRefusalCode) {
            val token = ActionToken(epoch, unit, slot.index, ready.fingerprint)
            assertEquals(code, assertFailsWith<WriteRefusedException>(tag) {
                g.applyWrite(token, 1, unit, r, "android", ready, current, g.session)
            }.code, tag)
        }
        refused(guard, state, route, 0, WriteRefusalCode.EPOCH_MISMATCH)
        val locked = route.copy(readOnly = true)
        val ro = open(locked)
        val read = ro.session.readState()
        assertTrue(read.readOnly, tag)
        assertIs<WritePlan.Rejected>(ro.session.planWrite(profile, slot, read), tag)
        refused(ro, read, locked, 1, WriteRefusalCode.READ_ONLY_TRANSPORT)
    }

    /** Active USER1, ten flat PEAK rows. Only the read envelope is accepted. */
    internal class RetroReads : PacketLink {
        override val maxPacket = 263
        private var reply: ByteArray? = null
        override suspend fun pause(ms: Int) = Unit
        override suspend fun write(bytes: ByteArray) {
            assertEquals("0403", bytes.toHexString(6, 8))
            val data = when (bytes[8].toInt()) {
                1 -> byteArrayOf(0, 1, 1)
                4 -> byteArrayOf(0, 4, 0xa0.toByte())
                8 -> byteArrayOf(0, 8, 0, 0, 0)
                2 -> byteArrayOf(0, 2, 0, bytes[10], 0, 0, 0, 100, 0, 100, 0)
                else -> error("Unexpected query")
            }
            reply = GaiaFrame(0x8403, data).encode()
        }
        override suspend fun read(timeoutMs: Int) = reply.also { reply = null }
    }
}
