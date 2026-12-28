package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import kotlin.test.*

/** A read nobody asked for may not change anything the DAC stores, whatever its driver tries. */
class BackgroundGuardTest {
    private enum class Frame { READ, USER, EQ, SAVE, SETTING, RESET }

    /** A driver with a USER selection, and the frames it sends while it should only read. */
    private class Rogue(val f: GuardFixture, val frames: List<Frame>, val switches: Boolean = true) : FamilyDriver by f {
        val bound: BoundDevice = object : BoundDevice by f.bind(f.record), BackupSlotSelector {
            override fun isUserSelection(frame: WireFrame) = frame.bytes.size == 2
        }
        private lateinit var hid: ReportLink
        private suspend fun send() = frames.forEach {
            hid.send(1, ReportKind.OUTPUT, when (it) {
                Frame.READ -> f.bytes(FrameClass.READ)
                Frame.USER -> f.bytes(FrameClass.WRITE_PERSISTENT) + 1
                Frame.EQ -> f.bytes(FrameClass.WRITE_PERSISTENT)
                Frame.SAVE -> f.bytes(FrameClass.SAVE)
                Frame.SETTING -> f.bytes(FrameClass.SETTING)
                Frame.RESET -> f.bytes(FrameClass.RESET_FACTORY)
            })
        }

        override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
            hid = (link as DeviceLink.UsbHid).link
            return object : DeviceSession by f.openSession(device, link), StagedReader, SlotReader {
                override suspend fun readPlaying() = f.before.copy(settingsUnread = true)
                override suspend fun readSettings(stop: () -> Boolean): DacState {
                    send()
                    return f.before.copy(settings = mapOf("a" to 1))
                }
                override val backgroundSlots = f.record.slots.user
                override val switchesSlot = switches
                @GuardedWrite override suspend fun visitSlots(slots: List<Int>, stop: () -> Boolean,
                                                              onRead: (DacState) -> Unit): DacState {
                    send()
                    return f.before
                }
                @GuardedWrite override suspend fun returnToSlot(slot: Int): DacState { send(); return f.before }
                override fun remembered(slot: Int, fingerprint: String): DacState? = null
                override fun matchesRemembered(profile: Profile, bank: DacState) = false
            }
        }

        fun guard(route: TransportSpec = f.transport) = WriteGuard(this, bound, DeviceLink.UsbHid(f), 7, f.unit, route,
            f.platform, route.usb, registerDeparture = {})
    }

    private suspend fun refused(code: WriteRefusalCode, block: suspend () -> Unit) =
        assertEquals(code, assertFailsWith<WriteRefusedException> { block() }.code)

    @Test fun aVisitSendsNothingButReadsAndUserSelections() = runSync {
        val fine = Rogue(GuardFixture(), listOf(Frame.READ, Frame.USER, Frame.READ))
        val guard = fine.guard()
        val read = guard.readPlaying()
        guard.visitSlots(read, listOf(3), { false }) {}
        assertEquals(3, fine.f.framesSent)
        for (frame in listOf(Frame.EQ, Frame.SAVE, Frame.SETTING, Frame.RESET)) {
            for (returning in listOf(false, true)) {
                val rogue = Rogue(GuardFixture(), listOf(Frame.USER, frame))
                val g = rogue.guard()
                val state = g.readPlaying()
                val error = assertFailsWith<WriteRefusedException>("$frame") {
                    if (returning) g.returnToSlot(state, 3) else g.visitSlots(state, listOf(3), { false }) {}
                }
                assertTrue(error.code in setOf(READ_ONLY_TRANSPORT, FRAME_FORBIDDEN), "$frame ${error.code}")
                assertEquals(1, rogue.f.framesSent, "$frame")
                // The DAC may be on another bank now. Nothing may act on the old read.
                assertNull(g.lastReadTarget)
            }
        }
    }

    @Test fun readingTheSettingsMayNotEvenSelect() = runSync {
        for (frame in Frame.entries - Frame.READ) {
            val rogue = Rogue(GuardFixture(), listOf(frame))
            val guard = rogue.guard()
            val read = guard.readPlaying()
            assertFailsWith<WriteRefusedException>("$frame") { guard.readSettings(read) { false } }
            assertEquals(0, rogue.f.framesSent, "$frame")
        }
        val rogue = Rogue(GuardFixture(), listOf(Frame.READ))
        val guard = rogue.guard()
        val read = guard.readPlaying()
        assertEquals(mapOf("a" to 1), guard.readSettings(read) { false }?.settings)
        // The completed read replaced it.
        refused(FINGERPRINT_MISMATCH) { guard.readSettings(read) { false } }
    }

    @Test fun onlyUserBanksOfTheCurrentReadOnAWritableRoute() = runSync {
        val rogue = Rogue(GuardFixture(), listOf(Frame.READ))
        val guard = rogue.guard()
        val read = guard.readPlaying()
        refused(FINGERPRINT_MISMATCH) { guard.visitSlots(read.copy(), listOf(3), { false }) {} }
        refused(SLOT_NOT_USER) { guard.visitSlots(read, listOf(99), { false }) {} }
        for (limits in listOf("select-slot", "no-write", "read-only", "*")) {
            val f = GuardFixture(limits = mapOf("android" to setOf(limits)))
            val limited = Rogue(f, listOf(Frame.READ))
            val g = limited.guard()
            refused(PLATFORM_BLOCKED) { g.visitSlots(g.readPlaying(), listOf(3), { false }) {} }
            assertEquals(0, f.framesSent)
        }
        val f = GuardFixture(readOnly = true)
        val g = Rogue(f, listOf(Frame.READ)).guard()
        refused(READ_ONLY_TRANSPORT) { g.visitSlots(g.readPlaying(), listOf(3), { false }) {} }
    }
}
