package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.FiioUserSlotsLookup
import io.github.chronosauros.contour.core.native.InferredAddableDacs
import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.family.walkplay.CayinRu3

data class AddedDac(val kind: Kind, val vid: Int, val pid: Int, val name: String, val bands: Int, val designRateHz: Int? = null) {
    /**
     * WALKPLAY_ECHO: SchemeNo11, the Echo-A's path (the Protocol Micro's code); WALKPLAY_MAX: SchemeNo16 and SchemeNo18, the Protocol Max's path with 10 bands; WALKPLAY_SCHEME15: SchemeNo15, the same with 8 bands (eight-band template);
     * FIIO_TINY: the Tiny A's config; KT_MICRO: register base 0x26; CAYIN_RU3: the exact Cayin RU3 of [CayinRu3]. The three WalkPlay kinds share one write (the added-device sequence). The names are stored (`files/added-dacs.json`): a name is never changed, and a version
     * that does not know one skips that entry.
     */
    enum class Kind { WALKPLAY_ECHO, WALKPLAY_MAX, FIIO_TINY, KT_MICRO, WALKPLAY_SCHEME15, CAYIN_RU3 }

    /**
     * What this added DAC offers: [OFFERED_TYPES], but PEAK alone on a SchemeNo18 WalkPlay. The only unit of that scheme that was measured (AFUL EMBER-01, 3302:44D9) plays a LOW and a HIGH SHELF at twice the gain of its register, so a
     * shelf may come out far too strong. It goes by the product id (the generated list and [InferredAddableDacs.SCHEME_18]), so an entry stored by 1.9.0 or 1.9.1 follows it too. The read still shows every type (including shelves).
     */
    val offeredTypes: Set<FilterType> get() = offeredTypes(AddedDacs.octaveShelfEnabled)

    /**
     * [offeredTypes] with the Octave's switch given ([AddedDacs.octaveShelfEnabled]): while it is true the Octave (3302:39C3, [AddedDacs.OCTAVE_PID]) offers the two shelves too, on the shelf template
     * (the gain register of a shelf is half of the intended gain, as on the EMBER-01); every other SchemeNo18 stays at PEAK.
     */
    fun offeredTypes(octaveShelves: Boolean): Set<FilterType> =
        if (kind == Kind.CAYIN_RU3) setOf(FilterType.PEAK) else
        if (kind == Kind.WALKPLAY_MAX && (pid in AddableDacs.SCHEME_18 || pid in InferredAddableDacs.SCHEME_18) && !(octaveShelves && pid == AddedDacs.OCTAVE_PID)) setOf(FilterType.PEAK) else OFFERED_TYPES

    companion object {
        /** What an added DAC offers: PEAK and the two shelves, each as its template (the relative) writes it - never a pass filter or any other type. The shelves follow the relative and are not measured on the unit itself. */
        val OFFERED_TYPES: Set<FilterType> = setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF)
    }
}

object AddedDacs {
    /**
     * SchemeNo15 uses the eight-band template after a passed TEST EQ. Stays true in stable 1.9.8.
     * The UAC 1.0 block protects both the test and every write of an added WalkPlay DAC.
     */
    internal val scheme15Enabled: Boolean get() = FeatureGates.isEnabled("scheme15")

    /**
     * TESTER SWITCH (Contour 1.9.3): true lets an added NiceHCK Octave ([OCTAVE_PID], WalkPlay SchemeNo18) offer LOW and HIGH SHELF besides PEAK, with the gain register of a shelf at half of the intended gain
     * (the shelf template), as the AFUL EMBER-01 needs. Nobody has measured an Octave: its tester (jtremblant) listens to the two profiles of OctaveShelfProfilesTest and says whether a shelf plays at twice its
     * register. A release sets it false unless that was confirmed: the Octave is then PEAK only again, as in 1.9.2; every other SchemeNo18 is PEAK only either way.
     */
    internal val octaveShelfEnabled: Boolean get() = FeatureGates.isEnabled("octave-shelf")

    /** The NiceHCK Octave (3302:39C3, USB name "Octave"). */
    const val OCTAVE_PID = 0x39C3

    @Volatile private var all: List<AddedDac> = emptyList()

    /** The added DACs the app keeps (it sets the list at start and after every change). */
    fun set(list: List<AddedDac>) { all = list }
    fun list(): List<AddedDac> = all

    /**
     * REVIEW HOOK ONLY (perf builds, `--es simulate unknown-real`): while true, the device RECORDS are ignored in recognition ([supportedByRecord]) and in [templateFor], and the stand-ins below count, so a SUPPORTED DAC of
     * the owner's goes the whole way (card, ADD, read, TEST EQ, ADD TO CONTOUR, TEST) on real hardware. Only [setReviewRealHardware] changes it, which refuses outside the review channel, and
     * the only caller is the perf build's `UnknownDacSimulation`: no release or beta code reaches it.
     */
    @Volatile var recordsIgnored: Boolean = false
        private set

    fun setReviewRealHardware(on: Boolean) {
        check(!on || Proven.channel == BuildChannel.PERF) { "the real-hardware review hook exists in the review channel only" }
        recordsIgnored = on
    }

    /** The stand-ins of the hook: the Echo-A for SchemeNo11, the Protocol Max and the Space II for SchemeNo16 (their product ids and the band counts of their own records). */
    private fun standIn(scheme: Int, pid: Int, bands: Int): Boolean {
        fun matches(id: String) = Discovery.usb(id).pid == pid && Discovery.bands(id) == bands
        return recordsIgnored && if (scheme == 11) matches("moondrop-echo-a")
            else matches("crinear-protocol-max") || matches("tanchjim-space-ii")
    }

    /** The added DAC with exactly this identity, or null. */

    fun find(vid: Int, pid: Int, name: String?): AddedDac? = all.firstOrNull { it.vid == vid && it.pid == pid && it.name == name }

    /** True when a device record of this Contour supports the identity: then the record wins and an added entry is dropped. */
    fun supportedByRecord(vid: Int, pid: Int, name: String?): Boolean =
        !recordsIgnored && Discovery.resolve(vid, pid, name) != null

    /**
     * The template a DAC that passed TEST EQ may be added with, or null (report only): a WalkPlay DAC of VID 0x3302 whose product id both devicePEQ and FreeDSP-Studio list under SchemeNo11, 15, 16 or 18 ([AddableDacs]),
     * with the band count its template drives (8 for the Echo-A's path and SchemeNo15, 10 for the Max's); a FiiO of [native.FiioUserSlots] with the Tiny A's band count (10). Moondrop gen 1 and a Moondrop VID 0x35D8 are
     * report only (the FreeDSP Mini's path needs frames of its own that data alone does not give). KT Micro is offered at the rate [KtDesignRates.rateFor] decides (the rate cannot be found by an acoustic check on an unsaved band): that of its row of the table, or - while [KtDesignRates.ktRateEnabled] - an assumed one for a unit whose product is not known, to be settled by a tone probe; anything else on KT Micro is the test and the report only, and so is a unit whose own bands contradict the rate ([KtDesignRates.contradiction]). [ktRateTester] and [u3Tester] are those switches (the tests give them).
     * Two tester switches widen the WalkPlay offer: [scheme15] ([scheme15Enabled]) SchemeNo15, and [inferred] ([InferredAddableDacs.walkplayInferredEnabled]) the hand-written ids of [InferredAddableDacs]; false = report only, as in 1.9.2.
     */
    fun templateFor(
        read: UnknownRead.Result, plan: UnknownProbe.Plan, productName: String?, pid: Int,
        ktRateTester: Boolean = KtDesignRates.ktRateEnabled, u3Tester: Boolean = KtDesignRates.u3Enabled,
        scheme15: Boolean = scheme15Enabled, inferred: Boolean = InferredAddableDacs.walkplayInferredEnabled,
    ): AddedDac? {
        val name = productName?.takeIf { it.isNotBlank() } ?: return null
        if (plan.writeRefusal != null) return null
        if (supportedByRecord(plan.vid, pid, name)) return null
        // the whole bank was read in Custom PEQ on the one firmware Contour writes
        if (plan.row === UnknownProbe.ru3) return if (read.complete && read.slot == CayinRu3.CUSTOM_PEQ && read.firmware == CayinRu3.FIRMWARE)
            AddedDac(AddedDac.Kind.CAYIN_RU3, plan.vid, pid, name, CayinRu3.BANDS) else null
        val scheme11 = pid in AddableDacs.SCHEME_11 || (inferred && pid in InferredAddableDacs.SCHEME_11)
        val maxPath = pid in AddableDacs.SCHEME_16 || pid in AddableDacs.SCHEME_18 || (inferred && (pid in InferredAddableDacs.SCHEME_16 || pid in InferredAddableDacs.SCHEME_18))
        return when (plan.family) {
            UnknownProbe.Family.WALKPLAY -> when {
                plan.vid != 0x3302 -> null
                (scheme11 && read.bands.size == Discovery.bands("crinear-protocol-micro")) || standIn(11, pid, read.bands.size) -> AddedDac(AddedDac.Kind.WALKPLAY_ECHO, plan.vid, pid, name, read.bands.size)
                scheme15 && (pid in AddableDacs.SCHEME_15 || (inferred && pid in InferredAddableDacs.SCHEME_15)) && read.bands.size == 8 -> AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, plan.vid, pid, name, read.bands.size)
                (maxPath && read.bands.size == Discovery.bands("crinear-protocol-max")) || standIn(16, pid, read.bands.size) -> AddedDac(AddedDac.Kind.WALKPLAY_MAX, plan.vid, pid, name, read.bands.size)
                else -> null
            }
            UnknownProbe.Family.FIIO -> if (FiioUserSlotsLookup.has(name) && read.bands.size == Discovery.bands("snowsky-tiny-a")) AddedDac(AddedDac.Kind.FIIO_TINY, plan.vid, pid, name, read.bands.size) else null
            // a KT chip whose bands are not at 0x26 (KT_1132L, KT_3016L) is report only: the test and the template write register 0x26 and up (the S-Link, KT_3016L, while its plan has the map of its own: [UnknownProbe.Plan.kt3016]); the rate is [KtDesignRates.rateFor]'s (null = report only)
            UnknownProbe.Family.KT_MICRO -> if (UnknownTest.ktLayoutRefused(plan, pid, name) || !read.complete || !ktCanAdd(read, plan)) null
                else KtDesignRates.rateFor(plan.vid, pid, name, read.bands.map { b -> b.f.toInt() }, ktRateTester, u3Tester, plan.kt3016)?.let { AddedDac(AddedDac.Kind.KT_MICRO, plan.vid, pid, name, read.bands.size, it.hz) }
            UnknownProbe.Family.MOONDROP_GEN1, UnknownProbe.Family.SYNAPTICS_CAPE, UnknownProbe.Family.MOONDROP_GEN2_READ -> null
        }
    }

    /** Ordinary KT units need the switch and gain the normal session reads. The S-Link has its own TEST EQ gate. */
    private fun ktCanAdd(read: UnknownRead.Result, plan: UnknownProbe.Plan): Boolean {
        val regs = (read.backup as? UnknownRead.KtBackup)?.registers?.toMap() ?: return false
        if (UnknownRead.ktGainUnknown(regs)) return false
        if (plan.kt3016) return true
        plan.ktMap?.let { return UnknownTest.ktBandsPlausible(read, it.bands.size) &&
            (regs[it.enableRegister]?.firstOrNull() ?: -1) in 0..3 }
        val map = KtRegisterMap.standard
        return (regs[map.enableRegister]?.firstOrNull() ?: -1) in 0..3 && map.digitalGainRegister in regs
    }

}
