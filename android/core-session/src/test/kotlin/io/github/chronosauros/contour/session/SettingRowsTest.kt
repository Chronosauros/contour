package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.C1TestLink
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropTestLink
import io.github.chronosauros.contour.family.moondropgen1.Gen1TestLink
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class SettingRowsTest {
    @Test fun answeredSettingsReachTheSessionForEveryRecord() = runTest {
        val catalog = DeviceCatalog(::resourceText)
        val missing = mutableListOf<String>()
        for (entry in catalog.entries) {
            val id = entry.id
            val record = catalog.record(id)
            val modes = if (id == "fosi-audio-ds3") listOf(0, 1) else listOf(0)
            for (mode in modes) {
                val f = HubFixture(this, catalog = catalog)
                val link = when (record.family) {
                    FamilyId.KTMICRO -> if (id == "jcally-pj3") pj3() else KtTestLink()
                    FamilyId.FOSI -> if (id == "fosi-audio-c1") C1TestLink() else FosiTestLink(mode).apply {
                        if (mode == 1) { rate = 0; format = 2 }
                    }
                    FamilyId.MOONDROP_GEN1 -> Gen1TestLink().apply { active = 0 }
                    FamilyId.MOONDROP -> MoondropTestLink(catalog.bind(id, ReleaseChannel.BETA) as MoondropBoundDevice, 7)
                    FamilyId.WALKPLAY -> f.walk(id)
                    FamilyId.FIIO -> f.fiio(id)
                }
                println("Reading $id mode=$mode")
                try {
                    f.attach(f.usb(id, alternate = mode == 1), link)
                    val state = f.read
                    val firmware = when {
                        record.family == FamilyId.WALKPLAY -> "0.1"
                        id == "fosi-audio-c1" -> "1.3.10"
                        record.family == FamilyId.FOSI -> "1.6.10"
                        id == "moondrop-freedsp-mini" -> "0.7"
                        id == "fiio-ja11" -> "1.00"
                        id in setOf("fiio-air-link", "fiio-ka15", "snowsky-melody", "snowsky-tiny-a") -> "1.0.0"
                        else -> null
                    }
                    assertEquals(firmware, state.settingNotes[FIRMWARE_NOTE], id)
                    assertFalse(FIRMWARE_NOTE in state.settings)
                    if (mode == 1) {
                        assertNull(state.settings["sample-format"])
                        assertEquals("DSD", state.settingNotes["sample-format"])
                    }
                    for (row in record.settings) {
                        // Only the DS3 UAC 1.0 bank is queried for game effects (A5).
                        if (record.family == FamilyId.FOSI && mode == 0 && row.id == "game") continue
                        if (row.id !in state.settings && state.settingNotes[row.id].isNullOrBlank())
                            missing += "$id mode=$mode ${row.id}"
                    }
                } finally {
                    f.hub.close()
                }
            }
        }
        assertTrue(missing.isEmpty(), "Missing answered rows: $missing")
    }

    @Test fun changingOnlyStatusNotesPreservesEqMatchesAndWriteToken() = runTest {
        val f = HubFixture(this)
        val link = FosiTestLink()
        try {
            f.attach(f.usb("fosi-audio-ds3"), link)
            val sent = assertIs<SendResult.Completed>(f.send.send(curve, f.slot, f.epoch, true))
            assertIs<VerificationResult.Verified>(sent.verification)

            suspend fun checkMatchesAndToken(state: DacState) = f.hub.run(f.epoch) { connection ->
                val session = connection.guard.session
                assertTrue(session.matchesPlayback(curve, f.slot, state))
                assertTrue(session.matchesRegisters(curve, f.slot, state))
                val plan = assertIs<WritePlan.Ready>(session.planWrite(curve, f.slot, state))
                f.hub.token(connection, ExpectedState(f.slot.index, plan.fingerprint), explicitUserAction = true)
            }

            val before = f.read
            val token = checkMatchesAndToken(before)
            link.firmwarePatch = 11
            link.ledState = 1
            link.format = 1
            val after = ReadFlow(f.hub).read(f.epoch)
            assertEquals(mapOf("led-colour" to "OFF", "sample-format" to "PCM", FIRMWARE_NOTE to "1.6.10"), before.settingNotes)
            assertEquals(mapOf("led-colour" to "STEADY", "sample-format" to "DoP", FIRMWARE_NOTE to "1.6.11"), after.settingNotes)
            assertEquals(before.copy(settingNotes = after.settingNotes), after)
            assertEquals(token, checkMatchesAndToken(after))
        } finally {
            f.hub.close()
        }
    }
}
