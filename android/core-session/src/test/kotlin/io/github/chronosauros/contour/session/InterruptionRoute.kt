package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.ktmicro.KtCodec
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropTestLink
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec
import io.github.chronosauros.contour.family.moondropgen1.Gen1TestLink
import kotlin.test.*

internal enum class Operation(val setting: String? = null) {
    EQ, FILTER("filter"), UAC("uac"), CLEAR, RESTORE, RAM;

    val journaled get() = this == EQ || setting != null
}

internal class InterruptionRoute(
    val id: String,
    val operation: Operation = Operation.EQ,
    val alternate: Boolean = false,
) {
    private val bluetooth = id == "snowsky-retro-nano"
    private val dusk = id == "moondrop-dusk"
    private val profile get() = if (id == "fiio-ka15") fullCurve else curve
    val label = id + when {
        alternate -> " UAC1"
        bluetooth -> " BT"
        dusk -> " preset"
        else -> " USB"
    }

    fun endpoint(f: HubFixture, handle: String, twin: Boolean = false): AttachedEndpoint {
        val alt = alternate || handle != "start" && operation == Operation.UAC
        val e = if (bluetooth) AttachedEndpoint(PhysicalEndpointId(handle), TransportKind.BT_RFCOMM,
            permitted = true, name = "RETRO NANO") else f.usb(id, handle, alt)
        // The twin deliberately presents the very same register contents.
        return if (twin) e.copy(serial = "unit-b", localUnitKey = "key-b")
            else e.copy(serial = "unit-a", localUnitKey = "key-a")
    }

    fun reports(f: HubFixture, device: BoundDevice): ReportLink? = when (device.record.family) {
        FamilyId.KTMICRO -> KtTestLink()
        FamilyId.FOSI -> FosiTestLink(if (alternate) 1 else 0)
        FamilyId.MOONDROP_GEN1 -> Gen1TestLink().apply { active = 1 }
        FamilyId.MOONDROP -> MoondropTestLink(device as MoondropBoundDevice, 7)
        FamilyId.WALKPLAY -> f.walk(id).apply { gain = -3 }
        FamilyId.FIIO -> if (bluetooth) null else f.fiio(id)
    }

    suspend fun prepare(f: HubFixture, link: DeviceLink): DeviceBackup? {
        assertEquals(id, f.read.unit.recordId)
        if (dusk) assertEquals(SlotKind.STOCK, f.slot.kind)
        when (operation) {
            Operation.CLEAR, Operation.RESTORE -> {
                val copy = f.hub.reset.captureBackup(f.epoch, true)
                if (operation == Operation.RESTORE) {
                    if (f.hub.reset.factoryClear(copy, f.epoch, true) == ResetState.AwaitingReplug) {
                        f.show()
                        val back = endpoint(f, "after-reset")
                        f.map(back, link)
                        f.show(back)
                    }
                    assertIs<ResetState.ReadyToRestore>(f.hub.uiState.value.reset)
                }
                return copy
            }
            Operation.RAM -> {
                val result = assertIs<SendResult.Completed>(f.send.send(curve, f.slot, f.epoch, true))
                assertIs<VerificationResult.Verified>(result.verification)
            }
            Operation.FILTER -> {
                val prior = assertIs<SendResult.Completed>(f.hub.settings.write("filter", 2, f.epoch, true))
                assertIs<VerificationResult.Verified>(prior.verification)
                assertEquals(2, f.read.settings["filter"])
            }
            Operation.UAC -> assertEquals(0, f.read.settings["uac"])
            Operation.EQ -> if (id == "crinear-protocol-micro") {
                val prior = assertIs<SendResult.Completed>(f.send.send(curve.copy(preampDb = -2.0), f.slot, f.epoch, true))
                assertIs<VerificationResult.Verified>(prior.verification)
            }
        }
        return null
    }

    suspend fun perform(f: HubFixture, copy: DeviceBackup?): Any = when (operation) {
        Operation.EQ -> f.send.send(profile, if (dusk) SlotRef(0, SlotKind.USER) else f.slot, f.epoch, true)
        Operation.FILTER, Operation.UAC ->
            assertNotNull(f.hub.settings.write(requireNotNull(operation.setting), 1, f.epoch, true))
        Operation.RAM -> f.hub.ab.switchRam(true, f.epoch, true)
        Operation.CLEAR -> f.hub.reset.factoryClear(requireNotNull(copy), f.epoch, true)
        Operation.RESTORE -> f.hub.reset.restore(requireNotNull(copy), f.epoch, true)
    }

    fun terminal(tx: Transfer): Boolean {
        if (!tx.mutation || bluetooth) return false
        val bytes = tx.frame.bytes
        return when (id) {
            "jcally-jm12" -> KtCodec.isSave(bytes)
            "moondrop-dusk" -> Gen1Codec.isRestartingCommit(bytes)
            "fiio-ja11", "fiio-ka15" -> bytes[4].toInt() == 0x19
            "crinear-protocol-micro", "moondrop-dawn-pro-2" -> bytes[1].toInt() == 1
            else -> false
        }
    }
}
