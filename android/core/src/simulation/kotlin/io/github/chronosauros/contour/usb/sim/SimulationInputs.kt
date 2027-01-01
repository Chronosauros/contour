package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec as MoondropGen1Codec
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.BoundDevice
import io.github.chronosauros.contour.family.fiio.FiioBoundDevice
import io.github.chronosauros.contour.family.moondropgen1.Gen1BoundDevice
import io.github.chronosauros.contour.family.walkplay.*

/** Seed the synchronous review ports from bound v2 data. No transport is opened here. */
fun BoundDevice.simulationCodec() = FiioCodec((this as FiioBoundDevice).config)

fun BoundDevice.factoryBank(): Array<IntArray> {
    val model = this as Gen1BoundDevice
    val code = MoondropGen1Codec.TYPES.entries.first { it.value == model.factoryType }.key
    return Array(model.bandCount) { i ->
        intArrayOf(model.factoryFrequenciesHz[i], kotlin.math.round(model.factoryQ * 256).toInt(), code, 0)
    }
}

/** The preamp register and the band replies of a simulated DAC that holds [profile]. */
fun BoundDevice.initialBank(profile: Profile, slot: Int, length: Int): Pair<Int, List<ByteArray>> {
    val model = (this as WalkPlayBoundDevice).model
    val plan = WalkPlayPlanner(model).plan(profile.bands, profile.preampDb) as? WalkPlayPlan.Ready
    if (model.protocol == WalkPlayVariant.OCTAVE && plan != null) {
        val frames = model.writeSequence(plan, slot).map { it.report }.filter { it[2].toInt() == 9 }
        return 0 to frames.map { it.copyOf().apply { this[1] = WalkPlayWire.READ.toByte(); this[3] = 0 } }
    }
    val register = ((plan?.preampDb ?: 0) * model.preampScale).toInt() + model.lift((plan?.bands ?: model.flat).map { it.registers() })
    return register to (plan?.bands ?: model.flat).map {
        WalkPlayWire.bandWriteReport(it, slot, length).also { frame ->
            frame[1] = WalkPlayWire.READ.toByte()
            frame[3] = 0
        }
    }
}

fun microBank(device: BoundDevice) = (device as WalkPlayBoundDevice).model.flat.map {
    WalkPlayWire.bandWriteReport(it, 1).copyOfRange(1, WalkPlayWire.REPORT_SIZE)
}.toMutableList()
