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

    @Test fun defaultAndReleaseKeepPeakOnly() = runNative {
        val driver = WalkPlayFamilyDriver
        for (device in listOf(driver.bind(record), driver.bind(record, emptySet()),
            driver.bind(record, FeatureRegistry.enabledIds(features, ReleaseChannel.RELEASE))).map { it as WalkPlayBoundDevice }) {
            assertFalse(device.requiresTesterWatch)
            assertEquals(1.0, device.model.caps.shelfGainScale)
            assertEquals(setOf(FilterType.PEAK), device.model.caps.types)
            val session = WalkPlayTestLink(device).guard().session
            val state = session.readState()
            fun plan(band: Band) = session.planWrite(profile(band), requireNotNull(state.activeSlot), state)
            assertIs<WritePlan.Ready>(plan(peak))
            assertIs<WritePlan.Rejected>(plan(low))
            assertIs<WritePlan.Rejected>(plan(high))
        }
    }

    @Test fun betaAndReviewSendExactScheme18ReportsAndRequireWatch() = runNative {
        val legacy = WalkCase.SCHEME_18_SHELVES
        val shelves = listOf(low, high).flatMap { b -> listOf(-10.0, -5.0, 3.0).map { b.copy(gainDb = it) } }
        for (enabled in listOf(setOf("octave-shelf"), FeatureRegistry.enabledIds(features, ReleaseChannel.BETA),
            FeatureRegistry.enabledIds(features, ReleaseChannel.REVIEW))) {
            val device = (WalkPlayFamilyDriver.bind(record, enabled) as WalkPlayBoundDevice).forUsb(0x3302, 0x39c3, "Octave")
            assertTrue(device.requiresTesterWatch)
            assertEquals(0.5, device.model.caps.shelfGainScale)
            assertEquals(setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF), device.model.caps.types)
            // The -10 dB low shelf and the 100 Hz peak are the listening pair.
            for (band in shelves + peak) {
                val p = profile(band)
                val old = assertIs<DevicePlan.Ready>(legacy.plan(p.bands, p.preampDb))
                val expected = legacy.writeSequence(old, 1)
                val link = WalkPlayTestLink(device)
                val guard = link.guard()
                val state = guard.session.readState()
                val plan = assertIs<WritePlan.Ready>(guard.session.planWrite(p, requireNotNull(state.activeSlot), state))
                val outcome = guard.applyWrite(link.token(plan.fingerprint), 1, device.unit, link.route,
                    "android", plan, state, guard.session)
                val back = assertIs<VerificationResult.Verified>(assertIs<GuardedWriteOutcome.Completed>(outcome).verification)
                assertEquals(band.gainDb, back.state.bands.first().gainDb)
                assertEquals(13, link.sent.size)
                assertEquals(expected.size, link.sent.size)
                for ((i, step) in expected.withIndex()) {
                    assertContentEquals(step.report, byteArrayOf(75) + link.sent[i], "$band report $i")
                }
                val gain256 = WalkPlay.parseBand(byteArrayOf(75) + link.sent.first()).registers.gain256
                assertEquals((band.gainDb * if (band.type.isShelf) 128 else 256).toInt(), gain256)
            }
        }
    }
}
