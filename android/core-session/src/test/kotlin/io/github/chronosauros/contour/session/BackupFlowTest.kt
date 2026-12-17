package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.WriteRefusalCode.*
import io.github.chronosauros.contour.family.fiio.FiioBoundDevice
import io.github.chronosauros.contour.family.fiio.FiioTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.walkplay.WalkPlayBoundDevice
import io.github.chronosauros.contour.family.walkplay.WalkPlayTestLink
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class BackupFlowTest {
    private suspend fun refused(code: WriteRefusalCode, action: suspend () -> Unit) {
        assertEquals(code, assertFailsWith<WriteRefusedException> { action() }.code)
    }

    @Test fun microUsesExactCaptureAndSeparateGestures() = runTest {
        val device = Families[FamilyId.WALKPLAY].bind(testRecord("crinear-protocol-micro")) as WalkPlayBoundDevice
        val unit = device.unit
        val link = WalkPlayTestLink(device).apply { gain = -3 }
        val guard = link.guard()
        val before = guard.session.readState()
        val flow = BackupFlow()
        val consent = link.token(WriteGuard.backupFingerprint(before))
        refused(EPOCH_MISMATCH) { flow.captureBackup(guard, consent.copy(epoch = 0), 1, unit) }
        val backup = flow.captureBackup(guard, consent, 1, unit)
        assertEquals(unit, backup.unit)
        assertEquals(1L, backup.epoch)
        assertEquals(ExpectedState(before.activeSlot?.index, before.fingerprint), backup.state)
        val snapshot = backup.bytes()
        assertTrue(snapshot.isNotEmpty())
        backup.bytes().fill(0)
        assertContentEquals(snapshot, backup.bytes())
        val clear = link.token(backup.resetFingerprint)
        refused(FRAME_FORBIDDEN) { flow.clearAwaitingReplug(guard, clear, 1, unit) }
        refused(UNIT_MISMATCH) { flow.clearWithoutReplug(link.guard(), clear, 1, unit) }
        refused(EPOCH_MISMATCH) { flow.clearWithoutReplug(guard, clear.copy(epoch = 0), 1, unit) }
        link.gain = -4
        guard.session.readState()
        refused(FINGERPRINT_MISMATCH) { flow.clearWithoutReplug(guard, clear, 1, unit) }
        link.gain = -3
        guard.session.readState()
        assertTrue(link.sent.isEmpty())
        flow.clearWithoutReplug(guard, clear, 1, unit)
        assertEquals(0, link.gain)
        guard.session.readState()
        refused(TOKEN_USED) { flow.clearWithoutReplug(guard, clear, 1, unit) }
        val restore = link.token(backup.restoreFingerprint)
        for (bytes in listOf(snapshot, snapshot + 0)) {
            val foreign = DeviceBackup(unit, 1, backup.state, bytes)
            refused(FINGERPRINT_MISMATCH) { flow.restore(guard, restore, 1, unit, foreign) }
        }
        assertEquals(0, link.gain)
        flow.restore(guard, restore, 1, unit, backup)
        assertEquals(before.fingerprint, guard.session.readState().fingerprint)
        refused(TOKEN_USED) { flow.restore(guard, restore, 1, unit, backup) }
    }

    @Test fun ka15AndMelodyRequirePhysicalReturnAndANewRestoreToken() = runTest {
        for (id in listOf("fiio-ka15", "snowsky-melody")) {
            val device = Families[FamilyId.FIIO].bind(testRecord(id)) as FiioBoundDevice
            val unit = device.unit
            val link = FiioTestLink(device)
            val guard = link.guard()
            val before = guard.session.readState()
            val flow = BackupFlow()
            val backup = flow.captureBackup(guard, link.token(WriteGuard.backupFingerprint(before)), 1, unit)
            val clear = link.token(backup.resetFingerprint)
            refused(FRAME_FORBIDDEN) { flow.clearWithoutReplug(guard, clear, 1, unit) }
            flow.clearAwaitingReplug(guard, clear, 1, unit)
            val stale = link.token(backup.restoreFingerprint)
            refused(TOKEN_USED) { flow.restore(guard, stale, 1, unit, backup) }
            val returned = link.guard(2)
            val detach = ReplugEvidence(0, 1, 0, 0, false)
            refused(EPOCH_MISMATCH) { flow.compareAfterReplug(guard, guard, detach) }
            assertFailsWith<IllegalArgumentException> { flow.compareAfterReplug(returned, guard, detach) }
            assertEquals("set 33", link.events.last())
            flow.compareAfterReplug(returned, guard, detach.copy(attachesNow = 1))
            returned.session.readState()
            refused(UNIT_MISMATCH) { flow.restore(guard, stale, 1, unit, backup) }
            refused(EPOCH_MISMATCH) { flow.restore(returned, stale, 2, unit, backup) }
            val restore = ActionToken(2, unit, link.active, backup.restoreFingerprint)
            flow.restore(returned, restore, 2, unit, backup)
            assertEquals(before.fingerprint, returned.session.readState().fingerprint)
            assertEquals(1, link.writes.count { it.first == 33 })
            assertEquals(3, link.writes.count { it.first == 25 })
        }
    }

    @Test fun benchOnlyKtClearIsUnavailableWithoutResetDriver() = runTest {
        val record = testRecord("kiwi-ears-allegro-mini")
        val driver = Families[record.family]
        val unit = UnitIdentity(record.id, "usb-hid")
        val link = KtTestLink()
        val guard = WriteGuard(driver, driver.bind(record), DeviceLink.UsbHid(link), 1, unit,
            record.transports.single(), "android")
        val state = guard.session.readState()
        assertNull(guard.session.reset)
        val token = ActionToken(1, unit, state.activeSlot?.index, WriteGuard.backupFingerprint(state))
        refused(FRAME_FORBIDDEN) { BackupFlow().captureBackup(guard, token, 1, unit) }
        assertTrue(link.tx.all { it.second == 0x52 })
    }
}
