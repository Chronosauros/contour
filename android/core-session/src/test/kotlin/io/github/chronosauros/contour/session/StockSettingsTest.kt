package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.C1TestLink
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropTestLink
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec
import io.github.chronosauros.contour.family.moondropgen1.Gen1TestLink
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class StockSettingsTest {
    // legacy/1.9 DAC controls. MAY's Custom write did not establish the separate PRESET command.
    private val controls = mapOf(
        "fiio-air-link" to setOf("led-brightness", "ldac-mode", "aptx-mode"),
        "fiio-ja11" to setOf("volume", "mic"),
        "fiio-jiezi" to setOf("volume", "balance", "mic"),
        "fiio-k13-r2r" to emptySet(),
        "fiio-ka15" to setOf("volume", "volume-steps", "balance", "filter", "output", "dre", "uac",
            "brightness", "screen-off", "rotation", "language"),
        "fiio-ka17" to setOf("volume", "volume-steps", "volume-limit", "balance", "filter", "gain",
            "buttons", "brightness", "screen-off", "rotation", "language"),
        "fosi-audio-c1" to setOf("eq-switch", "gain", "volume", "mic", "stepsense", "stepsense-game", "stepsense-level",
            "blast-limiter", "limiter-level"),
        "fosi-audio-ds3" to setOf("filter", "light", "eq-switch", "gain", "volume", "upsampling", "usb-mode"),
        "moondrop-dusk" to setOf("preset"),
        "moondrop-freedsp-mini" to emptySet(),
        "moondrop-may" to emptySet(),
        "snowsky-melody" to setOf("volume", "volume-steps", "balance", "filter", "gain", "output", "dre",
            "mic", "light", "buttons"),
        "snowsky-retro-nano" to emptySet(),
        "snowsky-tiny-a" to setOf("volume", "volume-steps", "balance", "mic", "light"),
    )

    @Test fun deviceControlsOnUserAndFactorySlotsAcrossTheCatalog() = runTest {
        val catalog = DeviceCatalog(::resourceText)
        val editors = DeviceEditors(catalog, ReleaseChannel.BETA)
        val records = catalog.entries.map { catalog.record(it.id) }.filter { it.slots.stock.isNotEmpty() }
        assertEquals(controls.keys, records.map { it.id }.toSet())
        val failures = mutableListOf<String>()
        for (r in records) {
            val usb = r.transports.single { it.kind == TransportKind.USB_HID }
            // The Air Link as 0158 (firmware 1.x) has no EQ and refuses the read: FiioSuspendSessionTest.
            for (endpoint in listOfNotNull(usb.usb) + usb.altIds.filter { r.id != "fiio-air-link" }) {
                val alternate = endpoint != usb.usb
                val expected = when {
                    alternate && r.id in setOf("fiio-ja11", "fiio-jiezi", "snowsky-melody") -> emptySet()
                    alternate && r.family == FamilyId.FOSI -> setOf("eq-switch", "usb-mode", "game")
                    else -> controls.getValue(r.id)
                }
                val stock = SlotRef(r.slots.stock.min(), SlotKind.STOCK)
                for (slot in listOf(SlotRef(r.slots.user.min(), SlotKind.USER), stock)) {
                    val f = HubFixture(this, catalog = catalog)
                    val link = when (r.family) {
                        FamilyId.FIIO -> f.fiio(r.id).apply { active = slot.index }
                        // The C1's factory slot 10 is wire mode 20 from firmware 1.3.0.
                        FamilyId.FOSI -> if (r.id == "fosi-audio-c1") C1TestLink().apply { active = slot.index + if (slot == stock) 10 else 0 }
                            else FosiTestLink(if (alternate) 1 else 0).apply { active = slot.index }
                        FamilyId.MOONDROP_GEN1 -> Gen1TestLink().apply { active = slot.index }
                        FamilyId.MOONDROP -> MoondropTestLink(
                            catalog.bind(r.id, ReleaseChannel.BETA) as MoondropBoundDevice, slot.index)
                        else -> error(r.id)
                    }
                    val label = "${r.id} alt=$alternate $slot"
                    try {
                        f.attach(f.usb(r.id, alternate = alternate), link)
                        assertEquals(slot, f.slot, label)
                        val caps = assertNotNull(f.hub.uiState.value.capabilities)
                        val allowed = caps.settings.filter { it.writable }.map { it.spec.id }.toSet()
                        val rows = editors[r.id, f.read.unit.routeId].settings
                            .filter { it.writeEnabled && it.key in allowed }.map { it.key }.toSet()
                        println("$label writable=$allowed editor=$rows")
                        if (allowed != expected || rows != expected) failures += "$label expected=$expected got=$allowed/$rows"
                        if (slot == stock) {
                            assertFalse(caps.canWrite, label)
                            assertFalse(caps.canReset, label)
                            assertEquals(AbMode.NONE, caps.abMode, label)
                        }
                        for (index in r.slots.stock) {
                            assertIs<SendResult.Rejected>(f.send.send(curve, SlotRef(index, SlotKind.STOCK), f.epoch, true), label)
                        }
                        assertEquals(0, f.store.writes, label)
                    } finally {
                        f.hub.close()
                    }
                }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test fun duskPresetToPresetToCustomAndBackIsReadBackWithoutCommit() = runTest {
        val f = HubFixture(this)
        val link = Gen1TestLink()
        f.attach(f.usb("moondrop-dusk"), link)
        for (value in listOf(3, 0, 1, 0)) {
            val sent = assertIs<SendResult.Completed>(f.hub.settings.write("preset", value, f.epoch, true))
            val read = assertIs<VerificationResult.Verified>(sent.verification).state
            assertEquals(value, read.settings["preset"])
            assertEquals(value, f.slot.index)
            assertEquals(value == 0, f.hub.uiState.value.capabilities?.canWrite)
        }
        assertEquals(0, link.tx.count(Gen1Codec::isRestartingCommit))
        link.ignoreSelect = true
        val ignored = assertIs<SendResult.Completed>(f.hub.settings.write("preset", 1, f.epoch, true))
        assertIs<VerificationResult.Mismatch>(ignored.verification)
    }

    @Test fun guardChecksTheActivePresetButVolumeDoesNotTargetItsEq() = runTest {
        val f = HubFixture(this)
        val link = f.fiio().apply { active = 1 }
        f.attach(f.usb("fiio-ka15"), link)
        val sent = assertIs<SendResult.Completed>(f.send.writeSetting("volume", 1, f.epoch, true))
        assertIs<VerificationResult.Verified>(sent.verification)
        assertEquals(SlotRef(1, SlotKind.STOCK), f.slot)
        assertEquals(1, f.read.settings["volume"])
        assertTrue(link.writes.none { it.first in 21..25 })
    }

    @Test fun ds3ModeChangeFromPresetKeepsItsReturnTarget() = runTest {
        val f = HubFixture(this)
        val id = "fosi-audio-ds3"
        f.attach(f.usb(id), FosiTestLink().apply { active = 2 })
        val sent = f.setting("usb-mode", 1)
        assertEquals(2, sent.departure.expected.slot)
        val journal = assertNotNull(f.store.json)
        for (index in listOf(2, 3)) {
            val cold = HubFixture(this, store = MemoryStore().apply { json = journal })
            val back = FosiTestLink(1).apply { active = index }
            cold.attach(cold.usb(id, alternate = true), back)
            if (index == 2) assertIs<VerificationResult.Verified>(cold.connected.reconciled)
            else assertIs<VerificationResult.Mismatch>(cold.connected.reconciled)
            assertFalse(0x9b in back.commands)
            cold.hub.close()
        }
        f.show()
        f.attach(f.usb(id, "return", alternate = true), FosiTestLink(1).apply { active = 2 })
        assertIs<VerificationResult.Verified>(sent.awaitVerification())
        assertEquals(SlotRef(2, SlotKind.STOCK), f.slot)
    }
}
