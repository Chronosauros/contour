package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.core.native.DacSetting
import io.github.chronosauros.contour.family.walkplay.*

enum class WalkCase(val id: String) {
    MICRO("crinear-protocol-micro"), MAX("crinear-protocol-max"), TRN("trn-black-pearl"),
    SPACE_2("tanchjim-space-ii"), EPZ_TP65("epz-tp65"), EMBER_01("aful-ember-01"),
    OCTAVE("nicehck-octave"), KEYX("truthear-keyx"), SCHEME_15("user-added:scheme-15"), SCHEME_16("letshuoer-lc01"), SCHEME_18_SHELVES("nicehck-octave");

    val case get() = if (this == SCHEME_15) CatalogCase.added(requireNotNull(AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, 0x3302, 0x4362, "Truthear KEYX", 8).runtimeRecord(emptySet(), "test")))
        else if (this == SCHEME_18_SHELVES) CatalogCase.added(requireNotNull(AddedDac(AddedDac.Kind.WALKPLAY_MAX,
            0x3302, AddedDacs.OCTAVE_PID, "Octave", 10).runtimeRecord(setOf("octave-shelf"), "test")))
        else CatalogCase.get(id, ReleaseChannel.RELEASE)
    val model get() = requireNotNull(case.model)
    val caps get() = if (this == TRN) ProtocolTrn.CAPABILITIES else case.caps
    val addedTemplate get() = model.added
    val experimental: Boolean get() = this != MICRO
    val supportsAb: Boolean get() = this == MICRO
    val preampMin: Int get() = if (this == EPZ_TP65) -30 else model.preampMin
    /** The top of the device preamp the app takes: the record's, and on the Micro the vendor's +6 dB once [ProtocolMicro.microPositivePreampStored] is true (the Echo-A has its own flag, read through [io.github.chronosauros.contour.core.native.WalkPlayProfile.preampMaxDb]). */
    val preampMax: Int get() = if (this == MICRO) ProtocolMicro.PREAMP_MAX_EFFECTIVE_DB else model.preampMaxDb

    /** Micro: HIGH SHELF gains its emulation folds into the preamp. The others: those of the boosts that do not fit Q30 and go out as low shelves. */
    fun shelfOffset(bands: List<Band>, preampDb: Double? = 0.0): Double = if (this == MICRO) ProtocolMicro.highShelfGainSum(bands) else spec().outgoing(bands, preampDb).levelDb

    /**
     * AUTO works inside the EQ on the AFUL EMBER-01 ([EmberHeadroom]): its preamp register sits behind the filters (dac-lab run 2026-12-04-aful-ember-01-18-mac-clip: a +9 dB peak clips from the same input level with the
     * preamp at 0, -4 and -9 dB), so AUTO leaves that register at 0 and turns a boosted shelf round or adds a cut band where the DAC's own 5 dB are not enough. A preamp set by hand that is at least as deep goes out the same way,
     * with the rest in the register; a shallower one goes out as it is.
     */
    val autoInsideEq: Boolean get() = this == EMBER_01

    /** What AUTO sends for [bands] on a DAC with [autoInsideEq]; null = the bands have no finite response. */
    private fun emberAuto(bands: List<Band>): EmberHeadroom.Sent? = runCatching { EmberHeadroom.auto(bands.filter { it.enabled }, caps.limits()) }.getOrNull()

    fun devicePreamp(bands: List<Band>, preampDb: Double?): Int = if (this == MICRO) {
        ProtocolMicro.devicePreamp(bands, preampDb)
    } else {
        require(preampDb == null || preampDb.isFinite())
        (if (autoInsideEq) EmberHeadroom.send(bands.filter { it.enabled }, preampDb, caps.limits()).register else if (preampDb == null) spec().autoRegister(bands) else kotlin.math.floor(preampDb + shelfOffset(bands, preampDb) + 1e-6).toInt())
            .coerceIn(preampMin, preampMax)
    }

    /**
     * Does this explicit curve-domain [preampDb] fit the device with these [bands]? Exactly the rule [plan] applies
     * (Micro: register with the high-shelf offset; Max: `floor(preamp + 1e-6)` in the policy range).
     */
    fun preampFits(bands: List<Band>, preampDb: Double): Boolean = preampDb.isFinite() && (
        if (this == MICRO) ProtocolMicro.preampFits(bands, preampDb)
        else kotlin.math.floor(preampDb + shelfOffset(bands, preampDb) + 1e-6) in preampMin.toDouble()..preampMax.toDouble())

    /** Why [preampDb] does not fit with these [bands] (null when it does): the text of the send refusal. */
    fun preampRefusal(bands: List<Band>, preampDb: Double): String? = when {
        preampFits(bands, preampDb) -> null
        this == MICRO && preampDb.isFinite() -> ProtocolMicro.preampRefusal(bands, preampDb)
        preampDb.isFinite() && shelfOffset(bands, preampDb) != 0.0 -> case.editor.preampRefusal(bands, preampDb)
        else -> "Preamp ${dbText(preampDb) { !preampFits(bands, it) }} dB outside $preampMin..$preampMax dB policy"
    }

    /**
     * Import of a file's explicit preamp: rounded DOWN to 0.1 dB (toward quieter, never louder). If that would flip
     * the planner's verdict (accepted to refused just above -30), the exact file value is kept instead. Nothing is
     * capped: a positive value stays and is refused when the device preamp would be 1 dB or more.
     */
    fun fitImportedPreamp(bands: List<Band>, preampDb: Double): Double {
        if (!preampDb.isFinite()) return if (preampDb.isNaN()) 0.0 else if (preampDb > 0) preampMax.toDouble() else preampMin.toDouble()
        val down = Preamp.floorTo(preampDb)
        return if (preampFits(bands, down) == preampFits(bands, preampDb)) down else preampDb
    }

    /**
     * The lowest 0.1 dB manual preamp whose register equals AUTO's, so AUTO to MANUAL never changes the sound
     * (AUTO itself is rounded toward quieter). Null when AUTO has no valid register.
     */
    fun manualForAuto(bands: List<Band>): Double? {
        // the whole dB that goes out as AUTO's own bands ([EmberHeadroom.send]): the same sound, up to 1 dB lower where a shelf turned round takes off a part of a dB
        if (autoInsideEq) return emberAuto(bands)?.let { Preamp.floorTo(minOf(0.0, it.levelDb), 1.0) }
        val register = runCatching { devicePreamp(bands, null) }.getOrNull() ?: return null
        // The register tolerance (1e-6) applies before scaling to tenths: m + hs + 1e-6 >= register.
        val first = kotlin.math.ceil((register - shelfOffset(bands, null) - 1e-6) * 10).toLong()
        for (n in first..first + 3) {
            val m = n / 10.0
            if (kotlin.math.floor(m + shelfOffset(bands, null) + 1e-6).toInt() == register) return m
        }
        return null
    }

    /** AUTO's refusal for [bands] (the preamp it needs is below the floor), or null when AUTO fits or has no response. */
    fun autoRefusal(bands: List<Band>): String? {
        if (this == MICRO) return ProtocolMicro.autoRefusal(bands)
        if (autoInsideEq) return runCatching { EmberHeadroom.refusal(bands.filter { it.enabled }, caps.limits()) }.getOrNull()
        val needed = runCatching { spec().autoRegister(bands.filter { it.enabled }) }.getOrNull() ?: return null
        return if (needed < preampMin) SendBlocked.auto(needed, preampMin) else null
    }

    /**
     * The PREAMP row speaks in the domain of the drawn curve (like squig.link): the device register minus the
     * HIGH SHELF gains the Micro emulation folds out of the curve. Display only.
     */
    fun shownPreamp(profile: Profile): Double =
        // what AUTO takes off beyond the DAC's own 5 dB: the number that, set by hand, plays as loud
        if (autoInsideEq) profile.preampDb?.let { kotlin.math.floor(it + 1e-6).coerceIn(preampMin.toDouble(), preampMax.toDouble()) }
            ?: minOf(0.0, requireNotNull(emberAuto(profile.bands)) { "AUTO preamp needs a finite response" }.levelDb)
        else devicePreamp(profile.bands, profile.preampDb) - shelfOffset(profile.bands, profile.preampDb)

    /**
     * The spare slots are the record's `slots.factoryFlat`. Micro factory bytes are unchanged. Max spare slots are explicit neutral PKs, not claimed
     * factory captures. TRN spare slots are the unit's own factory flat, read from the owner's unit before any write (19.10.2026): PK, 0 dB,
     * register Q 182/256, 31 / 62 / 125 / 250 / 500 / 1000 / 2000 / 4000 / 8000 / 16000 Hz.
     */
    private fun flatBand(index: Int): WalkPlay.BandWrite = model.flat[index].legacy()

    /**
     * The reports of one send and the pause after each: Micro and Max as 1.3.x, the TRN with its own sequence, the EPZ TP65 with its own ([WalkPlay.tp65WriteSequence]: band frames and
     * the RAM apply only; [current], the registers read right before the send, leaves out the bands that do not change; null sends every band). [current] is the TP65's only.
     * A template of added DACs and the AFUL EMBER-01 have the Max's sequence without `01 05` and `01 17` ([WalkPlay.addedWriteSequence]).
     */
    fun writeSequence(plan: DevicePlan.Ready, slot: Int, current: List<WalkPlay.Registers>? = null): List<WalkPlay.Step> =
        WalkPlay.convertOverflow {
            spec().writeSequence(plan.wire(), slot, current?.map { it.wire() }).map { WalkPlay.Step(it.report, it.delayAfterMs) }
        }

    fun flatPlan(): DevicePlan.Ready = if (this == MICRO) ProtocolMicro.flatPlan()
        else DevicePlan.Ready(List(caps.bands) { flatBand(it) }, 0)

    /** MAX VOLUME, the fixed cut under every profile: what the app's editor decides from the record. */
    val takesVolumeTrim: Boolean get() = case.editor.takesVolumeTrim

    /** [trimDb]: the DAC's MAX VOLUME, 0 on a DAC without it ([takesVolumeTrim]). The Micro's fixture rule ([ProtocolMicro.trimmedRegister]), elsewhere the editor's. */
    fun plan(profile: Profile, trimDb: Int = 0): DevicePlan {
        if (this == MICRO) return ProtocolMicro.plan(profile.bands, profile.preampDb, trimDb = trimDb)
        if (trimDb == 0) return plan(profile.bands, profile.preampDb)
        val cut = requireNotNull(case.editor.trimmed(profile, trimDb)) { "${caps.name} takes no MAX VOLUME of $trimDb dB for ${profile.name}" }
        return plan(cut.bands, cut.preampDb)
    }

    private fun noTrim(trimDb: Int) = require(trimDb == 0) { "${caps.name} has no MAX VOLUME" }

    /**
     * [caps] are the limits a band is held to: the protocol's own by default; the bench passes a widened set for a Max (LOW PASS and HIGH PASS, +-12 dB: [ProtocolMax.capabilities]) so a
     * unit can be asked about candidates the app does not offer. The Micro's planner takes its caps from its own entry point ([ProtocolMicro.plan]), so [caps] does not reach it.
     */
    fun plan(bands: List<Band>, preampDb: Double?, caps: DeviceCapabilities = this.caps): DevicePlan = plan(bands, preampDb, caps, asSet = false)

    /** [asSet]: the bands and the preamp register as they stand, without what [EmberHeadroom] makes of them ([autoInsideEq]): what a read may hold, never what a send of the app builds. */
    private fun plan(bands: List<Band>, preampDb: Double?, caps: DeviceCapabilities, asSet: Boolean): DevicePlan {
        if (this == MICRO) return ProtocolMicro.plan(bands, preampDb)
        return WalkPlayPlanner(spec(caps), ::preampRefusal).plan(bands, preampDb, asSet).legacy()
    }

    fun matches(plan: DevicePlan.Ready, regs: List<WalkPlay.Registers>, preampDb: Int): Boolean =
        if (this == MICRO) ProtocolMicro.matches(plan, regs, preampDb)
        else plan.bands.size == caps.bands && ProtocolMicro.matches(plan, regs, preampDb)

    fun matches(profile: Profile, regs: List<WalkPlay.Registers>, preampDb: Int, trimDb: Int = 0): Boolean =
        if (this == MICRO) ProtocolMicro.matches(profile, regs, preampDb, trimDb)
        // an added SchemeNo16 or 18 may hold what 1.9.0 and 1.9.1 sent it with the Max's own limits (+-12 dB, a wrapped shelf boost): still the EQ it holds, though a send of it is refused now
        else ((if (this == SCHEME_16) plan(profile.bands, profile.preampDb,
                ProtocolMax.CAPABILITIES.copy(qShelfFallback = false, qHighShelfFallback = false, shelfQMaxOverride = null)) else plan(profile, trimDb)) as? DevicePlan.Ready)?.let { matches(it, regs, preampDb) } ?: false ||
            // the EMBER-01 with the bands and a preamp of another tool, or of Contour 1.9.2, which had it as an added DAC: the same EQ at the same level, in the registers as they stand
            (autoInsideEq && profile.preampDb != null && (plan(profile.bands, profile.preampDb, caps, asSet = true) as? DevicePlan.Ready)?.let { matches(it, regs, preampDb) } ?: false)

    /**
     * [trimDb]: the DAC's MAX VOLUME, taken back out of the preamp read ([ProtocolMicro.importExact]); 0 on every DAC but the Micro.
     * [asHeld]: the registers as they stand, with a number for the preamp (the measuring rig's backup), instead of the EQ the person set ([EmberHeadroom.originals]); on the TRN this excludes the read-only +1 dB value.
     */
    fun importExact(bands: List<WalkPlay.DeviceBand>, preampDb: Int, caps: DeviceCapabilities = this.caps, trimDb: Int = 0, asHeld: Boolean = false): DacImport {
        if (this == MICRO) return ProtocolMicro.importExact(bands, preampDb, trimDb = trimDb)
        noTrim(trimDb)
        return spec(caps).importSnapshot(WalkPlaySnapshot("", 0, bands.map { it.wire() }, preampDb), case.editor, asHeld)
    }

    internal fun spec(caps: DeviceCapabilities = this.caps, max: Int = preampMax) =
        model.copy(caps = caps.limits(), preampMin = preampMin, preampMaxDb = max)

    private val parser by lazy { spec() }
    fun isReply(buf: ByteArray, cmd: Int) = parser.isReply(buf, cmd)
    fun isBandReply(buf: ByteArray, index: Int) = parser.isBandReply(buf, index)
    fun isSlotReply(buf: ByteArray) = parser.isSlotReply(buf)
    fun parseBand(buf: ByteArray, index: Int, caps: DeviceCapabilities = this.caps) =
        parser.parseBand(buf, index, caps.limits()).legacy()
    fun parseSlot(buf: ByteArray, caps: DeviceCapabilities = this.caps) = parser.parseSlot(buf, caps.limits())
    fun parseVersion(buf: ByteArray) = parser.parseVersion(buf)
    fun preampRequest() = parser.preampRequest()
    fun parsePreamp(buf: ByteArray) = parser.parsePreamp(buf)

    companion object {
        /** The EPZ TP65's send refusal ([plan]) when the profile's device preamp (%d, whole dB) is not 0. */
        internal const val TP65_PREAMP_REFUSAL = WalkPlayPlanner.TP65_PREAMP_REFUSAL

        /** Strict VID/PID pairs only. */
        fun find(vendorId: Int, productId: Int): WalkCase? =
            entries.firstOrNull { !it.addedTemplate && it.caps.vendorId == vendorId && it.caps.productId == productId }
    }
}
