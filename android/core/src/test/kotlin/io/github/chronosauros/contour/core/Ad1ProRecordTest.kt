package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.native.FamilySettings
import io.github.chronosauros.contour.core.native.KtMicroCatalog
import io.github.chronosauros.contour.core.native.KtMicroCodec
import io.github.chronosauros.contour.core.native.KtMicroSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The record of the Kiwi Ears AD1 Pro (31B2:0113, USB name "Kiwi Ears AD1 Pro", https://github.com/Chronosauros/contour/issues/12) behind [KtMicroCatalog.AD1PRO_TESTER]. The tests hold whichever value the switch has: with it true the record is the DAC (Global Gain, writes in
 * a release, the registers of the reports of issue 12); with it false the record is nowhere and "Chu2 DSP" is still the CHU II DSP. The ADD path of the same USB name is in [AddedAd1ProTest].
 */
class Ad1ProRecordTest {
    private val name = GeneratedDevices.KIWI_EARS_AD1_PRO.productName
    private val recordId = GeneratedDevices.KIWI_EARS_AD1_PRO_USB.recordId
    private val profile = Profile("id", "t", bands = listOf(Band("a", FilterType.PEAK, 100.0, 3.0, 1.0), Band("b", FilterType.HIGH_SHELF, 8000.0, -2.0, 0.8)), preampDb = 0.0, createdAt = 0, updatedAt = 0)

    @Test fun `the record is found by its USB name and nowhere when the switch is off, and Chu2 DSP stays the CHU II DSP`() {
        assertEquals("Kiwi Ears AD1 Pro", name)
        assertEquals(DeviceTarget.MOONDROP_CHU_II_DSP, DeviceTarget.findDevice(0x31B2, 0x0113, "Chu2 DSP"))
        for (other in listOf(null, "Kiwi Ears AD1 PRO", "AD1 Pro", "")) assertNull(DeviceTarget.findDevice(0x31B2, 0x0113, other), "$other")
        assertNull(DeviceTarget.find(0x31B2, 0x0113))
        val target = DeviceTarget.findDevice(0x31B2, 0x0113, name)
        if (KtMicroCatalog.AD1PRO_TESTER) {
            assertEquals(DeviceTarget.KIWI_EARS_AD1_PRO, assertNotNull(target))
            assertEquals(target, DeviceTarget.findRecord(0x31B2, 0x0113, name)); assertEquals(target, DeviceTarget.findRecordUnfiltered(0x31B2, 0x0113, name))
            assertEquals(target, DeviceTarget.ofRecord(recordId)); assertEquals(recordId, DeviceTarget.recordIdOf(assertNotNull(target)))
            assertEquals(1, KtMicroCatalog.ad1ProModels.size); assertTrue(KtMicroCatalog.ad1ProModels.single() in KtMicroCatalog.allModels)
            assertEquals(KtMicroCatalog.ad1ProModels.single(), KtMicroCatalog.find(0x31B2, 0x0113, name))
        } else {
            // not recognised in any way, no model, no target, no record id, no settings
            assertNull(target); assertNull(DeviceTarget.findRecord(0x31B2, 0x0113, name)); assertNull(DeviceTarget.findRecordUnfiltered(0x31B2, 0x0113, name))
            assertNull(DeviceTarget.KIWI_EARS_AD1_PRO); assertNull(DeviceTarget.ofRecord(recordId))
            assertTrue(KtMicroCatalog.ad1ProModels.isEmpty()); assertTrue(KtMicroCatalog.allModels.none { it.productName == name }); assertNull(KtMicroCatalog.find(0x31B2, 0x0113, name))
        }
    }

    @Test fun `the record is the CHU II DSP's at 48000 Hz with the family's Global Gain, writes in a release while the switch is on, and reads the units of issue 12`() {
        if (!KtMicroCatalog.AD1PRO_TESTER) return
        val target = requireNotNull(DeviceTarget.KIWI_EARS_AD1_PRO)
        val model = requireNotNull(target.ktMicro)
        assertEquals(48000.0, model.designRateHz); assertEquals(48000.0, model.assumedStreamHz); assertEquals(5, model.bandCount)
        assertEquals(DeviceTarget.MOONDROP_CHU_II_DSP.caps.types, target.caps.types); assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF), target.caps.types)
        assertEquals(1..15, model.globalGainUserSteps); assertEquals(0.0, io.github.chronosauros.contour.core.native.KtMicroCodec.globalGainDb(13)); assertEquals(-18.0, io.github.chronosauros.contour.core.native.KtMicroCodec.globalGainDb(1))
        // confirmed by an owner's unit since 1.9.6 (issue 12: sends, Global Gain, the EQ switch, the EQ kept over an unplug): written in every build, no tester write, not TEST, not under test
        assertTrue(model.hardwareVerified); assertFalse(model.testerWrite); assertTrue(model.writesInRelease); assertFalse(target.isTest); assertFalse(target.underTest); assertFalse(target.isUnderTest(octaveShelf = true))
        Proven.asChannel(BuildChannel.RELEASE) {
            assertFalse(target.readOnly)
            assertEquals(listOf(FamilySettings.EQ_SWITCH, FamilySettings.GLOBAL_GAIN), target.settings.map { it.id })
            assertTrue(target.settings.all { it.writeVerified && it.writeEnabled }, "the EQ switch and Global Gain are written in a release")
            assertEquals(1, target.settings.single { it.id == FamilySettings.GLOBAL_GAIN }.min); assertEquals(15, target.settings.single { it.id == FamilySettings.GLOBAL_GAIN }.max)
            assertTrue(target.issues(profile).isEmpty(), target.issues(profile).toString())
        }
        // the unit of the reports (0x24 = 01, the unit's own five bands, 0x66 and 0x01 = 00 02): the read is whole, the shown frequencies are the registers (48 kHz design rate)
        val unit = AddedAd1ProTest.Ad1Pro(1).also { it.regs[0x3B] = byteArrayOf(13, 0, 0, 0) }
        val snapshot = KtMicroSession(model, unit).read()
        assertEquals(listOf(65, 200, 2600, 6120, 12000), snapshot.bands.map { it.storedFrequencyHz })
        assertEquals(listOf(65.0, 200.0, 2600.0, 6120.0, 12000.0), snapshot.bands.map { model.intendedFrequency(it.storedFrequencyHz) })
        assertTrue(snapshot.eqEnabled); assertNull(snapshot.writeBlocker)
        // the switch of the reports reads 01: ON by bit 0, and OFF and ON are written as 0 and 1, never 2 and 3 (the records of the other KT units read and write 2 and 3)
        assertTrue(KtMicroCodec.eqIsOn(model, 1)); assertFalse(KtMicroCodec.eqIsOn(model, 0)); assertEquals(0, KtMicroCodec.eqOff(model, 1)); assertEquals(1, KtMicroCodec.eqOn(model, 0))
        val switchUnit = AddedAd1ProTest.Ad1Pro(1).also { it.regs[0x3B] = byteArrayOf(13, 0, 0, 0) }
        val sw = KtMicroSession(model, switchUnit)
        assertTrue(sw.writeSwitch(false, explicitHold = true).pending)
        assertEquals(0, switchUnit.regs.getValue(0x24)[0].toInt()); assertFalse(KtMicroSession(model, switchUnit).read().eqEnabled)
        assertTrue(KtMicroSession(model, switchUnit).writeSwitch(true, explicitHold = true).pending)
        assertEquals(1, switchUnit.regs.getValue(0x24)[0].toInt()); assertTrue(KtMicroSession(model, switchUnit).read().eqEnabled)
        assertEquals(listOf(0x24, 0x24), switchUnit.writes.filter { it == 0x24 })
        // a send leaves a switch that reads ON alone, and one that reads OFF is turned on as 1
        val off = AddedAd1ProTest.Ad1Pro(0)
        assertTrue(KtMicroSession(model, off).write(profile, explicitHold = true, eqEnabled = model.sendEqEnabled).pending)
        assertEquals(1, off.regs.getValue(0x24)[0].toInt())
        // an EQ send and a Global Gain write compile and run in a release, the switch left on and register 0x3B written
        Proven.asChannel(BuildChannel.RELEASE) {
            assertTrue(KtMicroSession(model, unit).write(profile, explicitHold = true, eqEnabled = model.sendEqEnabled).pending)
            assertTrue(unit.writes.containsAll(listOf(0x26, 0x27, 0x28, 0x29)) && 0x3B !in unit.writes)
            val gain = KtMicroSession(model, unit).writeGlobalGain(15, explicitHold = true, save = false)
            assertTrue(gain.verified, gain.reason ?: "not verified")
            assertTrue(0x3B in unit.writes); assertEquals(15, unit.regs.getValue(0x3B)[0].toInt())
        }
    }
}
