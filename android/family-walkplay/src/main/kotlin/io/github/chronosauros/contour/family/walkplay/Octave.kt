package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire

/** NiceHCK Octave 1.6, run 2026-12-30-nicehck-octave, investigations 06, 08 and 11–13. */
internal object Octave {
    const val CUSTOM = 32
    const val MUTE = -80

    // The test is on signed Q8.8 registers, before the shelf's gain doubles.
    private fun cut(rows: List<Wire.Registers>) = if (rows.any { it.gain256 > 256 }) 5 else 0

    fun offset(preampDb: Int, rows: List<Wire.Registers>) = preampDb + cut(rows)

    // Earlier hosts also wrote 03. This output trim is quantized jointly with USB volume.
    // Report its measured contribution at nominal USB level in half-dB steps.
    private val trim = intArrayOf(0, 1, 2, 3, 5, 6, 7, 9, 10, 11, 12, 14, 15, 16, 18, 19,
        20, 21, 23, 24, 25, 26, 28, 29, 30, 32, 33, 34, 35, 37, 38)

    fun level(bands: List<Wire.DeviceBand>, register: Int): Double {
        val db = minOf(0, bands.last().offsetDb - cut(bands.map { it.registers }))
        return db - (trim.getOrNull(-register) ?: 0) / 2.0
    }

    // Only the final band latches the offset. Repeat it on every row as the maker does.
    // Keep 03 down during the transition, then leave it neutral even at low host volume.
    fun sequence(plan: WalkPlayPlan.Ready): List<Wire.Step> = buildList {
        val offset = offset(plan.preampDb, plan.bands.map { it.registers() })
        require(offset in -30..5 && plan.preampDb in -30..0)
        add(Wire.Step(Wire.preampWriteReport(MUTE.toDouble()), 50, preampReads = MUTE))
        plan.bands.forEach { band ->
            val frame = Wire.bandWriteReport(band, CUSTOM, 33)
            frame[35] = offset.toByte()
            add(Wire.Step(frame, if (band.index == 9) 120 else 30, bandReads = band.registers()))
        }
        // The last band is already live. A temporary audition stops before the latch.
        add(Wire.Step(Wire.preampWriteReport(0.0), 50, preampReads = 0))
        add(Wire.Step(Wire.TP65_APPLY, 50))
        add(Wire.Step(Wire.report(Wire.WRITE, 1, 0), 250))
        add(Wire.Step(Wire.report(Wire.WRITE, 4, 0), 250))
    }

    fun allows(b: ByteArray): Boolean {
        fun u(i: Int) = b[i].toInt() and 255
        fun word(i: Int) = u(i) or (b[i + 1].toInt() shl 8)
        fun end(i: Int) = (i until b.size).all { u(it) == 0 }
        return when (u(1)) {
            9 -> u(2) == 33 && u(3) == 0 && u(4) < 10 && word(5) == 0 &&
                word(27) in 20..20000 && word(29) in 26..3072 && b[34].toInt() in -30..5 &&
                u(35) == CUSTOM && end(36) && when (u(33)) {
                    1, 3 -> word(31) in -1536..1536
                    2 -> word(31) in -3072..3072
                    4, 5 -> word(31) == 0
                    else -> false
                }
            3 -> u(2) == 2 && u(3) == 0 && (b[4].toInt() == MUTE || u(4) == 0) && end(5)
            10 -> b.contentEquals(Wire.TP65_APPLY.copyOfRange(1, 64))
            1, 4 -> end(2)
            0x11 -> u(2) == 1 && u(3) in 1..5 && end(4)
            0x16 -> u(2) == 4 && u(3) <= 1 && u(4) == 0 && b[5].toInt() in -50..0 && end(6)
            2 -> u(2) == 2 && word(3) in -3072..3072 && word(3) % 384 == 0 && end(5)
            else -> false
        }
    }
}
