package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.*
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropTestLink
import io.github.chronosauros.contour.family.moondropgen1.Gen1TestLink
import io.github.chronosauros.contour.family.walkplay.WalkPlayBoundDevice
import io.github.chronosauros.contour.family.walkplay.WalkPlayTestLink
import kotlin.test.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

internal val fullCurve = curve.copy(name = "", bands = List(10) { i ->
    curve.bands.single().copy(id = "peak$i", freqHz = 100.0 + 100.0 * i)
})

internal fun HubFixture.walk(id: String = "crinear-protocol-micro") =
    WalkPlayTestLink(catalog.bind(id, ReleaseChannel.BETA) as WalkPlayBoundDevice)

class SessionReplayMatrixTest {
    @Test fun streamNoteFollowsThePlaybackAssumptionAcrossBothDesignRates() {
        val catalog = DeviceCatalog(::resourceText)
        val ids = catalog.entries.filter { Families.assumes48kStream(catalog.record(it.id)) }.map { it.id }
        val expected = setOf("jcally-jm12", "kiwi-ears-allegro-mini", "jcally-pj3",
            "moondrop-chu-ii-dsp", "kiwi-ears-ad1", "kiwi-ears-ad1-pro")
        assertEquals(expected, ids.toSet())
        for (id in expected) {
            val device = catalog.bind(id, ReleaseChannel.BETA) as io.github.chronosauros.contour.family.ktmicro.KtBoundDevice
            assertEquals(48000.0, device.assumedStreamHz, id)
        }
    }

    @Test fun jm12() = runTest { replay("jcally-jm12", 12) }
    @Test fun allegro() = runTest { replay("kiwi-ears-allegro-mini", 11) }
    @Test fun pj3Beta() = runTest { replay("jcally-pj3", 13) }
    @Test fun ds3() = runTest { replay("fosi-audio-ds3", 35) }
    @Test fun ds3Uac1() = runTest { replay("fosi-audio-ds3", 11, alt = true) }
    @Test fun dusk() = runTest { replay("moondrop-dusk", 57) }
    @Test fun may() = runTest { replay("moondrop-may", 57) }
    @Test fun dawn() = runTest { replay("moondrop-dawn-pro-2", 13) }
    @Test fun mini() = runTest { replay("moondrop-freedsp-mini", 12) }
    @Test fun micro() = runTest { replay("crinear-protocol-micro", 13) }
    @Test fun max() = runTest { replay("crinear-protocol-max", 15) }
    @Test fun echo() = runTest { replay("moondrop-echo-a", 13) }
    @Test fun pearl() = runTest { replay("trn-black-pearl", 14) }
    @Test fun ka15() = runTest { replay("fiio-ka15", 13) }
    @Test fun ja11() = runTest { replay("fiio-ja11", 8) }
    @Test fun jiezi() = runTest { replay("fiio-jiezi", 14) }
    @Test fun jieziReadOnly() = runTest { replay("fiio-jiezi", 0, alt = true) }
    @Test fun retroGaia() = runTest { replay("snowsky-retro-nano", 12, bt = true) }

    private suspend fun TestScope.replay(id: String, expectedFrames: Int, alt: Boolean = false, bt: Boolean = false) {
        val f = HubFixture(this)
        val d = f.catalog.bind(id, ReleaseChannel.BETA)
        val record = d.record
        val endpoint = if (bt) AttachedEndpoint(PhysicalEndpointId("wireless"), TransportKind.BT_RFCOMM,
            permitted = true, name = "RETRO NANO") else f.usb(id, alternate = alt)
        val reports = when (record.family) {
            FamilyId.KTMICRO -> if (id == "jcally-pj3") pj3() else KtTestLink()
            FamilyId.FOSI -> FosiTestLink(if (alt) 1 else 0)
            FamilyId.MOONDROP_GEN1 -> Gen1TestLink().apply { active = 0 }
            FamilyId.MOONDROP -> MoondropTestLink(d as MoondropBoundDevice, 7)
            FamilyId.WALKPLAY -> f.walk(id)
            FamilyId.FIIO -> if (bt) null else f.fiio(id)
        }
        val link = reports?.let { DeviceLink.UsbHid(it) } ?: DeviceLink.BtRfcomm(RetroRegisters())
        f.map(endpoint, link)
        f.show(endpoint)
        assertEquals(id, f.read.unit.recordId)
        val caps = assertNotNull(f.hub.uiState.value.capabilities)
        assertEquals(record.family == FamilyId.KTMICRO && !caps.readOnly, caps.fixed48kStreamNote, id)
        assertEquals(record.slots, caps.slots)
        assertEquals(f.read.readOnly, caps.readOnly)
        assertEquals(record.settings, caps.settings.map { it.spec })
        if (record.family == FamilyId.FOSI) assertEquals(if (alt) 8 else 32, caps.bandCount)
        val first = f.hub.run(f.epoch) { it }
        fun mutations(c: Connection): Int {
            val tx = c.guard.log.snapshot().filter { it.direction == WireDirection.TX }
            assertTrue(tx.isNotEmpty())
            return tx.count {
                val frame = WireFrame(it.transport, it.reportId, it.hex.hexToByteArray())
                val type = Families[record.family].classifyFrame(c.binding.device, frame)
                assertNotEquals(FrameClass.FORBIDDEN, type)
                type != FrameClass.READ
            }
        }
        assertEquals(0, mutations(first))
        val writable = record.slots.user.isNotEmpty() && !(id == "fiio-jiezi" && alt)
        assertEquals(writable, caps.canWrite, id)
        val slot = f.read.activeSlot ?: SlotRef(0, SlotKind.USER)
        val profile = if (id == "fiio-ka15" || id == "fiio-jiezi") fullCurve else curve
        val send = f.send.send(profile, slot, f.epoch, true)
        val outcome = when (send) {
            is SendResult.AwaitingReturn -> {
                f.show()
                if (reports is KtTestLink) reports.disconnected = false
                val next = endpoint.copy(id = PhysicalEndpointId("returned"))
                f.map(next, link)
                f.show(next)
                assertIs<VerificationResult.Verified>(send.awaitVerification())
                assertEquals(first.epoch + 1, f.epoch)
                "Verified (return)"
            }
            is SendResult.Completed -> {
                assertIs<VerificationResult.Verified>(send.verification)
                "Verified"
            }
            is SendResult.Rejected -> {
                assertFalse(writable, send.issues.toString())
                "Rejected"
            }
            SendResult.SkippedIdentical -> fail("Initial curve must differ")
        }
        val current = f.hub.run(f.epoch) { it }
        val count = mutations(first) + if (first === current) 0 else mutations(current)
        assertEquals(if (writable) 1 else 0, f.store.writes)
        assertNull(f.store.read())
        println("REPLAY | $id | ${if (bt) "GAIA" else if (alt) "USB alt" else "USB"} | $outcome | $count")
        assertEquals(expectedFrames, count, id)
        if (writable && first === current) {
            assertIs<SendResult.SkippedIdentical>(f.send.send(profile, slot, f.epoch, true))
            assertEquals(count, mutations(first))
        }
        f.hub.close()
        assertEquals(f.opens, f.closes)
    }

    /** Preserve each GAIA register independently. ACKs never supply readback data. */
    internal class RetroRegisters : PacketLink {
        override val maxPacket = 263
        private val bank = mutableMapOf<List<Byte>, ByteArray>()
        private var reply: ByteArray? = null
        override suspend fun pause(ms: Int) = Unit
        override suspend fun read(timeoutMs: Int) = reply.also { reply = null }
        override suspend fun write(bytes: ByteArray) {
            val command = bytes[6].toInt() * 256 + bytes[7].toInt()
            val data = bytes.copyOfRange(8, bytes.size)
            val sub = data.first()
            val key = data.take(when (sub.toInt()) { 2 -> 3; 8 -> 2; else -> 1 })
            val payload = when (command) {
                GaiaCodec.WRITE -> {
                    bank[key] = data
                    byteArrayOf(sub)
                }
                GaiaCodec.READ -> bank[key] ?: when (sub.toInt()) {
                    1 -> byteArrayOf(1, 1)
                    4 -> byteArrayOf(4, 0xa0.toByte())
                    8 -> data + byteArrayOf(0, 0)
                    2 -> data + byteArrayOf(0, 0, 0, 100, 0, 100, 0)
                    else -> fail("Unexpected query")
                }
                else -> fail("Unexpected command")
            }
            reply = GaiaFrame(0x8000 or command, byteArrayOf(0) + payload).encode()
        }
    }
}
