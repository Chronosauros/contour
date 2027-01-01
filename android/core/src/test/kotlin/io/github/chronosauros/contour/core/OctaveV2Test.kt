package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.runNative
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayBoundDevice
import io.github.chronosauros.contour.family.walkplay.WalkPlayFamilyDriver
import io.github.chronosauros.contour.family.walkplay.WalkPlayTestLink
import kotlin.test.*

class OctaveV2Test {
    private fun resource(name: String) = requireNotNull(javaClass.getResource("/$name.json")).readText()
    private val record = RecordV2Loader.load(resource("nicehck-octave"))
    private val features = FeatureRegistry.parse(resource("features"))
    private val peak = Band("peak", FilterType.PEAK, 100.0, -10.0, 1.0)
    private val low = Band("shelf", FilterType.LOW_SHELF, 500.0, -10.0, 0.707)
    private val high = low.copy(type = FilterType.HIGH_SHELF, freqHz = 6000.0)

    private fun profile(band: Band) =
        Profile("p", "EQ", bands = listOf(band), preampDb = 0.0, createdAt = 0, updatedAt = 0)

    @Test fun allChannelsUseTheMeasuredRegistersAndCustomDestination() = runNative {
        for (channel in ReleaseChannel.entries) {
            val enabled = FeatureRegistry.enabledIds(features, channel)
            val device = (WalkPlayFamilyDriver.bind(record, enabled) as WalkPlayBoundDevice).forUsb(0x3302, 0x39c3, "Octave")
            assertFalse(device.requiresTesterWatch)
            assertEquals(0.5, device.model.caps.shelfGainScale)
            assertEquals(1.0, device.model.caps.shelfQScale)
            for (band in listOf(peak, low, high, peak.copy(gainDb = 1.0), peak.copy(gainDb = 1.1),
                high.copy(gainDb = 2.0), low.copy(gainDb = 2.1))) {
                val link = WalkPlayTestLink(device)
                // Drop the first band on one send. Its confirmation must precede the save.
                val dropped = band == low
                if (dropped) link.drop = 9
                val guard = link.guard()
                val state = guard.session.readState()
                val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(profile(band).copy(preampDb = -3.0),
                    requireNotNull(state.activeSlot), state))
                val outcome = guard.applyWrite(link.token(plan.fingerprint), 1, device.unit, link.route,
                    "android", plan, state, guard.session)
                val back = assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(outcome).verification)
                assertEquals(-3.0, back.state.preampDb)
                assertEquals(band.gainDb, back.state.bands.first().gainDb, 0.004)
                val rows = link.sent.filter { it[1].toInt() == 9 }
                assertEquals(if (dropped) 11 else 10, rows.size)
                if (dropped) assertContentEquals(rows[0], rows[1])
                val reg = WalkPlay.parseBand(byteArrayOf(75) + rows.first()).registers
                assertEquals(band.gainDb * (if (band.type.isShelf) 128 else 256), reg.gain256.toDouble(), 0.5)
                assertEquals(band.q * 256, reg.q256.toDouble(), 0.5)
                assertTrue(rows.all { it[2].toInt() == 33 && it[35].toInt() == 32 &&
                    it[34].toInt() == (if (reg.gain256 > 256) 2 else -3) })
                assertEquals(-80, link.sent.first()[4].toInt())
                assertEquals(listOf(3) + List(rows.size) { 9 } + listOf(3, 10, 1, 4), link.sent.map { it[1].toInt() })
                assertEquals(0, link.gain)
            }
        }
    }
}
