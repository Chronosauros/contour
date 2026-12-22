package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FreeDspMiniCodec
import io.github.chronosauros.contour.core.native.MoondropCodec
import kotlin.test.*

class MoondropQ30ParityTest {
    @Test fun allFiveCodesWrapAndShelfFallbackMatchLegacyMath() {
        for (type in listOf(FilterType.LOW_SHELF, FilterType.PEAK, FilterType.HIGH_SHELF,
            FilterType.LOW_PASS, FilterType.HIGH_PASS)) {
            val code = MoondropCodec.nativeCode(type)
            for (wrap in listOf(false, true)) for (fallback in listOf(false, true)) {
                for (freq in listOf(20.0, 105.3, 8000.0, 20000.0)) for (gain in listOf(-12.0, 0.0, 12.0)) {
                    for (q in listOf(0.1, 0.71, 1.0, 6.0)) {
                        val legacy = runCatching { WalkPlay.computeIir(freq, gain, q, code, 96000.0, wrap, fallback) }
                        val shared = runCatching { Q30Biquad.computeIir(freq, gain, q, code, 96000.0, wrap, fallback) }
                        val dawn = runCatching { MoondropCodec.bandWrite(0, Band("0", type, freq, gain, q),
                            wrapQ30 = wrap, qShelfFallback = fallback).coefficients }
                        for (actual in listOf(shared, dawn)) {
                            if (legacy.isSuccess) assertContentEquals(legacy.getOrThrow(), actual.getOrThrow())
                            else {
                                val error = assertNotNull(actual.exceptionOrNull())
                                assertEquals(legacy.exceptionOrNull()?.message, error.message)
                                assertEquals(legacy.exceptionOrNull() is WalkPlay.Q30Overflow, error is Q30Biquad.Q30Overflow)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun miniDecimalFormattingMatchesLegacyAcrossAllSignedRegisters() {
        for (raw in Short.MIN_VALUE..Short.MAX_VALUE) {
            val db = raw / 256.0
            val grid = WalkPlay.jsRound(db * 10) / 10.0
            val onGrid = WalkPlay.jsRound(grid * 256).toInt() == raw
            val expected = (if (onGrid) "%.1f" else "%.2f").format(java.util.Locale.ROOT, if (onGrid) grid else db)
            assertEquals(expected, FreeDspMiniCodec.dbText(raw), "raw=$raw")
        }
    }
}
