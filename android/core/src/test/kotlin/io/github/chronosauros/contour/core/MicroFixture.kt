package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.family.walkplay.WalkPlaySnapshot
import io.github.chronosauros.contour.family.walkplay.WalkPlayPlanner
import io.github.chronosauros.contour.family.walkplay.exceedsShelfCeiling as exceedsWireCeiling

/** A slope shelf can still have finite coefficients just beyond the bench's two-decimal ceiling,
 * but its narrow resonance can fall between AUTO's sample points. Q-form shelves have no such limit. */
internal fun Band.exceedsShelfCeiling(form: ShelfForm): Boolean =
    exceedsWireCeiling(form)

/** A profile translated for the device: 8 band writes plus the preamp, or the reasons it does not fit. */
sealed interface DevicePlan {
    data class Ready(val bands: List<WalkPlay.BandWrite>, val preampDb: Int) : DevicePlan
    data class Rejected(val issues: List<String>) : DevicePlan
}

/**
 * A dB value for a refusal text: whole numbers without a decimal point, otherwise rounded to 4 decimals. [stillRefused]
 * says whether a (rounded) number is still outside the rule; when rounding would land inside, the exact value is printed
 * so the number in the text itself fails the rule.
 */
internal fun dbText(x: Double, stillRefused: (Double) -> Boolean = { true }): String {
    if (!x.isFinite()) return x.toString()
    if (kotlin.math.abs(x) >= 1e9) return java.math.BigDecimal.valueOf(x).toPlainString()
    val r = Math.round(x * 10000) / 10000.0
    if (!stillRefused(r)) return java.math.BigDecimal.valueOf(x).stripTrailingZeros().toPlainString()
    return if (r == Math.rint(r)) r.toLong().toString() else r.toString()
}

internal typealias SendBlocked = io.github.chronosauros.contour.family.walkplay.SendBlocked

/** CrinEar Protocol Micro (WalkPlay SchemeNo11). Unofficial; not affiliated with CrinEar. */
object ProtocolMicro {
    /**
     * The shelf form the Micro's planner works in: [WalkPlay.scaledCoefficients] computes the shelf in the slope form (S = Q), and the Protocol Micro and the Moondrop Echo-A, the DACs this planner serves, play those coefficient bytes. The
     * one named constant for "the form the coefficient bytes have": the planner takes no form parameter, and the two records say the same (`peq.shelfForm` "slope").
     */
    val COEFFICIENT_SHELF_FORM: ShelfForm = ShelfForm.SLOPE

    // The caps are the record's (devices/crinear-protocol-micro.json). HIGH_SHELF has no native register type we trust on SchemeNo11: it is
    // offered, sent as an emulated LOW_SHELF plus preamp (see [plan]); LP/HP are held in the record and offered through their own verification flag.
    private val CAPS_PLAIN: DeviceCapabilities = capabilities(false)
    private val CAPS_WITH_PASS: DeviceCapabilities = capabilities(true)

    /** The caps the app plans with now: the record's, plus LOW PASS and HIGH PASS where [passFiltersOn]. */
    val CAPABILITIES: DeviceCapabilities get() = if (passFiltersOn) CAPS_WITH_PASS else CAPS_PLAIN

    /** LOW PASS and HIGH PASS are offered on the Micro: proven ([passFiltersStored]) or a review build ([Proven.on]). */
    val passFiltersOn: Boolean get() = Proven.on(passFiltersStored)

    /** A positive preamp (up to [VENDOR_PREAMP_MAX_DB]) is taken on the Micro: proven ([microPositivePreampStored]) or a review build ([Proven.on]). */
    val microPositivePreampOn: Boolean get() = Proven.on(microPositivePreampStored)

    /** The same on the Echo-A, which runs the Micro's code but has its own evidence: proven ([echoAPositivePreampStored]) or a review build ([Proven.on]). */
    val echoAPositivePreampOn: Boolean get() = Proven.on(echoAPositivePreampStored)

    /** Device preamp limits (whole dB), from the record's `preamp.db`. */
    const val PREAMP_MIN_DB: Int = -30
    private const val NON_POSITIVE_MAX_DB = 0

    /**
     * Stored types for LOW PASS and HIGH PASS on the Protocol Micro (WalkPlay web tool, SchemeNo11: PK, LS, LP, HP; walkplay-plan.md item 3). True since the desk
     * measurement of 25.10.2026 at a 48 kHz stream (run 2026-10-25-crinear-protocol-micro-07-mac-eqtest-48k: LP 8000 Hz and HP 100 Hz PASS, with PK, shelves and preamp -6). False would
     * offer PEAK and the shelves only. The Echo-A has them in its record; its whole write is behind [io.github.chronosauros.contour.core.native.WalkPlayProfiles.ECHO_A_HARDWARE_VERIFIED].
     */
    val passFiltersStored: Boolean get() = FilterType.LOW_PASS in editorsFor(ReleaseChannel.RELEASE)["crinear-protocol-micro"].caps.types

    /**
     * Stored preamp ceiling on the Protocol Micro. The vendor's "Volume" slider (the EQ preamp) runs -16..+6 dB in 1 dB steps
     * (walkplay-plan.md item 5, decoded vendor code). Evidence: +6 dB reached the unit from the PC (T08) and from the phone;
     * The register read back +3 on 25.10.2026 without increasing the level (2026-10-25-crinear-protocol-micro-07-mac-eqtest-48k).
     * The ceiling describes the register only. No added model or Echo-A inherits it.
     */
    val microPositivePreampStored: Boolean get() = editorsFor(ReleaseChannel.RELEASE)["crinear-protocol-micro"].preampMax > 0

    /**
     * Stored preamp ceiling on the Moondrop Echo-A (the Micro's code, its own evidence). Split from the Micro's on 25.10.2026: the Echo-A
     * has been sent -30..0 dB only (PC run EA4, phone runs EP1 and 2026-10-25-moondrop-echo-a-phone-nothing), +1..+6 dB never; it has no vendor software to read the slider from. False: the preamp stays -30..0.
     */
    val echoAPositivePreampStored: Boolean get() = editorsFor(ReleaseChannel.RELEASE)["moondrop-echo-a"].preampMax > 0

    /** The vendor slider's top (walkplay-plan.md item 5), whole dB. */
    const val VENDOR_PREAMP_MAX_DB = 6

    /** The top of the Micro's device preamp the app takes now: the vendor's when [microPositivePreampOn], zero otherwise. */
    val PREAMP_MAX_EFFECTIVE_DB: Int get() = if (microPositivePreampOn) VENDOR_PREAMP_MAX_DB else NON_POSITIVE_MAX_DB

    /** The top of the Echo-A's device preamp the app takes now: zero unless its own [echoAPositivePreampOn] gate is open. */
    val ECHO_A_PREAMP_MAX_EFFECTIVE_DB: Int get() = if (echoAPositivePreampOn) VENDOR_PREAMP_MAX_DB else NON_POSITIVE_MAX_DB

    /** The Micro's record caps; with [passFilters] LOW PASS and HIGH PASS are offered too (the bench and the tests build both). */
    fun capabilities(passFilters: Boolean): DeviceCapabilities = editorsFor(ReleaseChannel.RELEASE)["crinear-protocol-micro"].caps.let { base ->
        if (passFilters) base.copy(types = base.types + setOf(FilterType.LOW_PASS, FilterType.HIGH_PASS)) else base.copy(types = base.types.filterNot { it.isPass }.toSet())
    }


    /**
     * A HIGH SHELF band as the Protocol Micro gets it: a LOW SHELF with the same frequency and Q and the
     * negated gain. Exact up to a constant by the RBJ identity H_HS(A) = A^2 * H_LS(1/A) (it survives the
     * bilinear transform and devicePEQ's shelf-slope alpha, which is symmetric in A and 1/A); the constant,
     * the HS gain, goes into the device preamp.
     */
    fun deviceBands(bands: List<Band>) = WalkPlayPlanner.deviceBands(bands)

    /** Sum of the gains of the enabled HIGH SHELF bands (what the emulation moves into the preamp). */
    fun highShelfGainSum(bands: List<Band>): Double =
        WalkPlayPlanner.highShelfGainSum(bands)

    /**
     * The one rule for an explicit (curve-domain) [preampDb]: with `d = preamp + sum of HS gains` the register is
     * `floor(d + 1e-6)` and must be in [-30, 0]. So 0 < d < 1 is sent as register 0 (never louder than asked), d >= 1
     * is refused. The sum can be negative, so the register can sit above or below the curve value.
     * [plan], the importer, the PREAMP controls and the editor all ask this, so they cannot drift apart.
     */
    fun preampFits(bands: List<Band>, preampDb: Double, maxDb: Int = PREAMP_MAX_EFFECTIVE_DB): Boolean = deviceFits(preampDb + highShelfGainSum(bands), maxDb)

    private fun deviceFits(d: Double, maxDb: Int): Boolean =
        d.isFinite() && kotlin.math.floor(d + 1e-6).let { it >= PREAMP_MIN_DB && it <= maxDb }

    /** Why [preampDb] does not fit (null when it does), naming the curve-domain number the editor shows and, with a HIGH SHELF, the device's. */
    fun preampRefusal(bands: List<Band>, preampDb: Double, maxDb: Int = PREAMP_MAX_EFFECTIVE_DB): String? {
        if (preampFits(bands, preampDb, maxDb)) return null
        val hs = highShelfGainSum(bands)
        val head = "Preamp ${dbText(preampDb) { !preampFits(bands, it, maxDb) }} dB"
        val device = { d: Double -> !deviceFits(d, maxDb) }
        return if (hs == 0.0) "$head outside $PREAMP_MIN_DB..$maxDb dB range"
        else "$head needs device preamp ${dbText(preampDb + hs, device)} dB (HIGH SHELF adjustment ${if (hs > 0) "+" else ""}${dbText(hs)} dB), outside $PREAMP_MIN_DB..$maxDb dB range"
    }

    /**
     * The device preamp for [bands] with the user's preamp [preampDb] (null = AUTO), in whole dB:
     * AUTO -> `-ceil(max(device-domain curve) - 1e-6)` when that max is > 0, else 0;
     * manual -> `floor(preamp + sum of HS gains + 1e-6)`; then clamped to [-30, 0].
     * [plan] rejects out-of-range manual values, and AUTO below the floor, so the clamp only ever shapes the display.
     */
    fun devicePreamp(bands: List<Band>, preampDb: Double?, maxDb: Int = PREAMP_MAX_EFFECTIVE_DB): Int {
        val raw = if (preampDb == null) {
            Preamp.auto(deviceBands(bands), COEFFICIENT_SHELF_FORM)
        } else {
            kotlin.math.floor(preampDb + highShelfGainSum(bands) + 1e-6).toInt()
        }
        return raw.coerceIn(PREAMP_MIN_DB, maxDb)
    }

    /**
     * MAX VOLUME (owner 25.11.2026, Reddit: the Micro has no volume rocker and plays at full scale, so 20 % of the phone's volume was already very loud): one fixed cut kept
     * for the attached Micro and added under the device preamp of every profile at send time, AUTO or MANUAL alike, so a change of profile never changes the level. Whole dB,
     * [TRIM_MIN_DB]..0; it goes out in the preamp frame of the proven write sequence, so the DAC keeps it in flash with the EQ.
     */
    const val TRIM_MIN_DB: Int = PREAMP_MIN_DB

    /**
     * The register a send writes for a profile whose own register is [register], with [trimDb] under it: never below the floor. At the floor the clamp eats the trim,
     * never the profile's own preamp, so a profile never plays louder with a trim than without one. [trimDb] 0 leaves [register] as it is. A positive register cannot undo a MAX VOLUME cut.
     */
    fun trimmedRegister(register: Int, trimDb: Int): Int {
        require(trimDb in TRIM_MIN_DB..0) { "MAX VOLUME $trimDb dB outside $TRIM_MIN_DB..0 dB" }
        return if (trimDb == 0) register else maxOf(PREAMP_MIN_DB, minOf(0, register) + trimDb)
    }

    /**
     * Maps [bands] to the 8 device slots in order: enabled bands take slots 0..n-1 (HIGH SHELF emulated as
     * LOW SHELF, see [deviceBands]), disabled and unused slots become that slot's factory flat band.
     * [preampDb] = null means AUTO (see [devicePreamp]). [trimDb] is the DAC's MAX VOLUME ([trimmedRegister]): it moves only the preamp
     * register of a plan the profile alone would get, so every refusal stays the profile's own.
     */
    fun plan(bands: List<Band>, preampDb: Double?, caps: DeviceCapabilities = CAPABILITIES, maxDb: Int = PREAMP_MAX_EFFECTIVE_DB, trimDb: Int = 0): DevicePlan {
        require(trimDb in TRIM_MIN_DB..0) { "MAX VOLUME $trimDb dB outside $TRIM_MIN_DB..0 dB" }
        val plan = planUntrimmed(bands, preampDb, caps, maxDb)
        return if (trimDb == 0 || plan !is DevicePlan.Ready) plan else DevicePlan.Ready(plan.bands, trimmedRegister(plan.preampDb, trimDb))
    }

    private fun planUntrimmed(bands: List<Band>, preampDb: Double?, caps: DeviceCapabilities, maxDb: Int): DevicePlan =
        WalkPlayPlanner(WalkCase.MICRO.spec(caps, maxDb)) { active, db -> preampRefusal(active, db, maxDb) }
            .plan(bands, preampDb).legacy()

    fun plan(profile: Profile, caps: DeviceCapabilities = CAPABILITIES, maxDb: Int = PREAMP_MAX_EFFECTIVE_DB, trimDb: Int = 0): DevicePlan =
        plan(profile.bands, profile.preampDb, caps, maxDb, trimDb)

    /** True when the device registers [regs] (8 bands) and [preampDb] are exactly what [plan] writes. */
    fun matches(plan: DevicePlan.Ready, regs: List<WalkPlay.Registers>, preampDb: Int): Boolean =
        regs.size == plan.bands.size && plan.preampDb == preampDb &&
            plan.bands.indices.all { plan.bands[it].registers() == regs[it] }

    /** AUTO's refusal for [bands] (the device-domain preamp it needs is below the floor), or null when AUTO fits or has no response. */
    fun autoRefusal(bands: List<Band>): String? {
        val needed = runCatching { Preamp.auto(deviceBands(bands.filter { it.enabled }), COEFFICIENT_SHELF_FORM) }.getOrNull() ?: return null
        return if (needed < PREAMP_MIN_DB) SendBlocked.auto(needed, PREAMP_MIN_DB) else null
    }

    /**
     * Invert register quantisation and validate the re-encoded registers; coefficients are not compared. The native
     * codes accepted are PK, the LOW SHELF code (HIGH SHELF is only ever sent as that) and the pass codes [caps] offers.
     *
     * With a MAX VOLUME [trimDb] the preamp comes back as the profile's own, the register less the trim, so a read sent back is not cut twice. At the floor the clamp
     * may have eaten part of the trim: the loudest preamp that writes the same register is taken (a -12 dB profile under a -20 dB trim reads back as -10). A register above
     * what any send under the trim writes (the trim set, nothing sent since, or another tool's write) was not written under it: it comes back as it is.
     */
    fun importExact(bands: List<WalkPlay.DeviceBand>, preampDb: Int, caps: DeviceCapabilities = CAPABILITIES, maxDb: Int = PREAMP_MAX_EFFECTIVE_DB, trimDb: Int = 0): DacImport {
        require(trimDb in TRIM_MIN_DB..0) { "MAX VOLUME $trimDb dB outside $TRIM_MIN_DB..0 dB" }
        val own = preampDb - trimDb
        // own in range: trimmedRegister(own, trimDb) == preampDb, so the import's own re-encode check against [own] is the check against the register read
        return if (trimDb != 0 && preampDb >= PREAMP_MIN_DB && own <= minOf(0, maxDb)) importUntrimmed(bands, own, caps, maxDb)
            else importUntrimmed(bands, preampDb, caps, maxDb)
    }

    private fun importUntrimmed(bands: List<WalkPlay.DeviceBand>, preampDb: Int, caps: DeviceCapabilities, maxDb: Int) =
        WalkCase.MICRO.spec(caps, maxDb).importSnapshot(WalkPlaySnapshot("", 0, bands.map { it.wire() }, preampDb), WalkCase.MICRO.case.editor)

    fun matches(profile: Profile, regs: List<WalkPlay.Registers>, preampDb: Int, trimDb: Int = 0): Boolean =
        (plan(profile, trimDb = trimDb) as? DevicePlan.Ready)?.let { matches(it, regs, preampDb) } ?: false

    /** The factory flat state (every slot flat, preamp 0). */
    fun isFlat(regs: List<WalkPlay.Registers>, preampDb: Int): Boolean = matches(flatPlan(), regs, preampDb)

    /** Factory flat on every slot, preamp 0: what the device held on 25.09.2026. */
    fun flatPlan(): DevicePlan.Ready = DevicePlan.Ready(List(WalkPlay.BANDS) { WalkPlay.factoryFlat(it) }, 0)
}
