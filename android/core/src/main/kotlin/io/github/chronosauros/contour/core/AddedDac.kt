package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.devices.FlatBand
import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.devices.WalkPlayData
import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.FiioUserSlotsLookup
import io.github.chronosauros.contour.core.native.FiioCaptureIdentity
import io.github.chronosauros.contour.core.native.InferredAddableDacs
import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownTest

/**
 * A DAC that passed TEST EQ and that the person added (ADD TO CONTOUR): it works at once in the normal app, marked TEST, until a Contour version supports it itself (its record then wins, [AddedDacs.find]
 * is asked after the records). It is NOT a new protocol: [DeviceTarget.forAdded] builds a target from the template of a supported relative ([kind]) plus the USB identity ([vid], [pid], the exact USB [name])
 * and the band count the DAC answered ([bands]); the existing sessions, planners, guards and read-back do the work.
 */
data class AddedDac(val kind: Kind, val vid: Int, val pid: Int, val name: String, val bands: Int, val designRateHz: Int? = null) {
    /**
     * WALKPLAY_ECHO: SchemeNo11, the Echo-A's path (the Protocol Micro's code); WALKPLAY_MAX: SchemeNo16 and SchemeNo18, the Protocol Max's path with 10 bands; WALKPLAY_SCHEME15: SchemeNo15, the same with 8 bands ([AddedTemplates]);
     * FIIO_TINY: the Tiny A's config; KT_MICRO: register base 0x26. The three WalkPlay kinds share one write ([WalkPlay.addedWriteSequence]). The names are stored (`files/added-dacs.json`): a name is never changed, and a version
     * that does not know one skips that entry.
     */
    enum class Kind { WALKPLAY_ECHO, WALKPLAY_MAX, FIIO_TINY, KT_MICRO, WALKPLAY_SCHEME15 }

    /**
     * What this added DAC offers: [OFFERED_TYPES], but PEAK alone on a SchemeNo18 WalkPlay. The only unit of that scheme that was measured (AFUL EMBER-01, 3302:44D9) plays a LOW and a HIGH SHELF at twice the gain of its register, so a
     * shelf may come out far too strong. It goes by the product id (the generated list and [InferredAddableDacs.SCHEME_18]), so an entry stored by 1.9.0 or 1.9.1 follows it too. The read still shows every type ([DeviceProtocol.importExact]).
     */
    val offeredTypes: Set<FilterType> get() = offeredTypes(AddedDacs.OCTAVE_SHELF_TESTER)

    /**
     * [offeredTypes] with the Octave's switch given ([AddedDacs.OCTAVE_SHELF_TESTER]): while it is true the Octave (3302:39C3, [AddedDacs.OCTAVE_PID]) offers the two shelves too, on [AddedTemplates.SCHEME_18_SHELVES]
     * (the gain register of a shelf is half of the intended gain, as on the EMBER-01); every other SchemeNo18 stays at PEAK.
     */
    fun offeredTypes(octaveShelves: Boolean): Set<FilterType> =
        if (kind == Kind.WALKPLAY_MAX && (pid in AddableDacs.SCHEME_18 || pid in InferredAddableDacs.SCHEME_18) && !(octaveShelves && pid == AddedDacs.OCTAVE_PID)) setOf(FilterType.PEAK) else OFFERED_TYPES

    companion object {
        /** What an added DAC offers: PEAK and the two shelves, each as its template (the relative) writes it - never a pass filter or any other type. The shelves follow the relative and are not measured on the unit itself. */
        val OFFERED_TYPES: Set<FilterType> = setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF)
    }
}

/**
 * The templates of an added WalkPlay that runs the Protocol Max's strict code: SchemeNo15 ([DeviceProtocol.SCHEME_15], 8 bands, the Truthear KEYX of issue 23) and SchemeNo16 and 18 ([DeviceProtocol.SCHEME_16], 10 bands). No unit of
 * Contour's: the limits are what devicePEQ (`walkplayPeq8Band10dBFullShelves`, `peq10Band10dBFullShelves`, `walkplayPeq10Band10dBFullShelves`) and FreeDSP-Studio (`SCHEMES`) both say, +-10 dB, PEAK and the two shelves, never what was
 * measured on the Max alone (+-12 dB, LOW PASS and HIGH PASS). What is not known of these DACs stays on the careful side: a shelf boost whose coefficients overflow signed Q30 is refused, never sent wrapped (the Max was measured to play
 * the registers, an added DAC was not), and the write is devicePEQ's v0.22 one ([WalkPlay.addedWriteSequence]). The shelf Q convention is the Max's, not measured.
 */
internal object AddedTemplates {
    /** No USB product id: a template is nobody's identity, so [DeviceProtocol.find] never returns it. */
    private const val NO_PRODUCT_ID = -1
    private fun template(id: String, name: String, schemeNo: Int, bands: Int, flat: List<FlatBand>, shelfGainScale: Double = 1.0) = GeneratedDevices.CRINEAR_PROTOCOL_MAX.copy(
        id = id, name = name, productId = NO_PRODUCT_ID, usbName = null, schemeNo = schemeNo, bands = bands, gainMinDb = -10.0, gainMaxDb = 10.0, types = AddedDac.OFFERED_TYPES, factoryFlat = flat, shelfGainScale = shelfGainScale)
    /** A spare band is the one the KEYX holds: PEAK, 100 Hz, 0 dB, Q 1 (devicePEQ's `defaultResetFiltersValues`). The coefficients the KEYX holds are the Max's (RBJ at 96 000 Hz, [AddedKeyxTest]). */
    val SCHEME_15: WalkPlayData = template("scheme-15", "WalkPlay SchemeNo15", 15, 8, List(8) { FlatBand(100, 1.0) })
    /** The spare bands stay the Max's, as 1.9.0 and 1.9.1 sent them. */
    val SCHEME_16: WalkPlayData = template("scheme-16", "WalkPlay SchemeNo16", 16, GeneratedDevices.CRINEAR_PROTOCOL_MAX.bands, GeneratedDevices.CRINEAR_PROTOCOL_MAX.factoryFlat)
    /**
     * The Octave's (3302:39C3, SchemeNo18) while [AddedDacs.OCTAVE_SHELF_TESTER] is true: the SchemeNo16 template with the shelf gain register at half of the intended gain, as the only measured SchemeNo18 unit
     * (AFUL EMBER-01, [DeviceProtocol.EMBER_01]) plays a LOW and a HIGH SHELF at twice its register. PEAK stays 1:1. Whether the Octave does the same is what its tester's ear decides (the two profiles of OctaveShelfProfilesTest).
     */
    val SCHEME_18_SHELVES: WalkPlayData = template("scheme-18-shelves", "WalkPlay SchemeNo18", 18, GeneratedDevices.CRINEAR_PROTOCOL_MAX.bands, GeneratedDevices.CRINEAR_PROTOCOL_MAX.factoryFlat, shelfGainScale = 0.5)
}

object AddedDacs {
    /**
     * TESTER SWITCH (Contour 1.9.3): true lets a SchemeNo15 WalkPlay ([AddableDacs.SCHEME_15], the Truthear KEYX of issue #23 first) be added after a passed TEST EQ, on
     * [AddedTemplates.SCHEME_15]. Nobody has sent an EQ to a SchemeNo15 unit with Contour yet; the KEYX owner of issue #23 confirms ADD TO CONTOUR, a BASS BOOST send and a
     * replug (gh-23/RESULT.md, "Tester"). A release sets it false unless that happened: SchemeNo15 is then report only again, as in 1.9.2.
     */
    const val SCHEME15_TESTER = false

    /**
     * TESTER SWITCH (Contour 1.9.3): true lets an added NiceHCK Octave ([OCTAVE_PID], WalkPlay SchemeNo18) offer LOW and HIGH SHELF besides PEAK, with the gain register of a shelf at half of the intended gain
     * ([AddedTemplates.SCHEME_18_SHELVES]), as the AFUL EMBER-01 needs. Nobody has measured an Octave: its tester (jtremblant) listens to the two profiles of OctaveShelfProfilesTest and says whether a shelf plays at twice its
     * register. A release sets it false unless that was confirmed: the Octave is then PEAK only again, as in 1.9.2; every other SchemeNo18 is PEAK only either way.
     */
    const val OCTAVE_SHELF_TESTER = false

    /** The NiceHCK Octave (3302:39C3, USB name "Octave"). */
    const val OCTAVE_PID = 0x39C3

    @Volatile private var all: List<AddedDac> = emptyList()

    /** The added DACs the app keeps (it sets the list at start and after every change). */
    fun set(list: List<AddedDac>) { all = list }
    fun list(): List<AddedDac> = all

    /**
     * REVIEW HOOK ONLY (perf builds, `--es simulate unknown-real`): while true, the device RECORDS are ignored in recognition ([DeviceTarget.findRecord]) and in [templateFor], and the stand-ins below count, so a SUPPORTED DAC of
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
    private fun standIn(scheme: Int, pid: Int, bands: Int): Boolean = recordsIgnored && when (scheme) {
        11 -> pid == DeviceTarget.ECHO_A.caps.productId && bands == DeviceTarget.ECHO_A.caps.bands
        else -> (pid == DeviceTarget.MAX.caps.productId && bands == DeviceTarget.MAX.caps.bands) || (pid == DeviceTarget.SPACE_2.caps.productId && bands == DeviceTarget.SPACE_2.caps.bands)
    }

    /** The added DAC with exactly this identity, or null. */

    fun find(vid: Int, pid: Int, name: String?): AddedDac? = all.firstOrNull { it.vid == vid && it.pid == pid && it.name == name }

    /** True when a device record of this Contour supports the identity: then the record wins and an added entry is dropped. */
    fun supportedByRecord(vid: Int, pid: Int, name: String?): Boolean = DeviceTarget.findRecord(vid, pid, name) != null // false for everything while [recordsIgnored]

    /**
     * The template a DAC that passed TEST EQ may be added with, or null (report only): a WalkPlay DAC of VID 0x3302 whose product id both devicePEQ and FreeDSP-Studio list under SchemeNo11, 15, 16 or 18 ([AddableDacs]),
     * with the band count its template drives (8 for the Echo-A's path and SchemeNo15, 10 for the Max's); a FiiO of [native.FiioUserSlots] with the Tiny A's band count (10). Moondrop gen 1 and a Moondrop VID 0x35D8 are
     * report only (the FreeDSP Mini's path needs frames of its own that data alone does not give). KT Micro is offered at the rate [KtDesignRates.rateFor] decides (the rate cannot be found by an acoustic check on an unsaved band): that of its row of the table, or - while [KtDesignRates.KT_RATE_TESTER] - an assumed one for a unit whose product is not known, to be settled by a tone probe; anything else on KT Micro is the test and the report only, and so is a unit whose own bands contradict the rate ([KtDesignRates.contradiction]). [ktRateTester] and [u3Tester] are those switches (the tests give them).
     * Two tester switches widen the WalkPlay offer: [scheme15] ([SCHEME15_TESTER]) SchemeNo15, and [inferred] ([InferredAddableDacs.WALKPLAY_INFERRED_TESTER]) the hand-written ids of [InferredAddableDacs]; false = report only, as in 1.9.2.
     */
    fun templateFor(
        read: UnknownRead.Result, plan: UnknownProbe.Plan, productName: String?, pid: Int,
        ktRateTester: Boolean = KtDesignRates.KT_RATE_TESTER, u3Tester: Boolean = KtDesignRates.U3_TESTER,
        scheme15: Boolean = SCHEME15_TESTER, inferred: Boolean = InferredAddableDacs.WALKPLAY_INFERRED_TESTER,
    ): AddedDac? {
        val name = productName?.takeIf { it.isNotBlank() } ?: return null
        if (plan.positionRead) return null // the MOONDROP Position (issue 66) is read only, whatever any switch says
        if (supportedByRecord(plan.vid, pid, name)) return null
        val scheme11 = pid in AddableDacs.SCHEME_11 || (inferred && pid in InferredAddableDacs.SCHEME_11)
        val maxPath = pid in AddableDacs.SCHEME_16 || pid in AddableDacs.SCHEME_18 || (inferred && (pid in InferredAddableDacs.SCHEME_16 || pid in InferredAddableDacs.SCHEME_18))
        return when (plan.family) {
            UnknownProbe.Family.WALKPLAY -> when {
                plan.vid != 0x3302 -> null
                (scheme11 && read.bands.size == DeviceProtocol.MICRO.caps.bands) || standIn(11, pid, read.bands.size) -> AddedDac(AddedDac.Kind.WALKPLAY_ECHO, plan.vid, pid, name, read.bands.size)
                scheme15 && pid in AddableDacs.SCHEME_15 && read.bands.size == DeviceProtocol.SCHEME_15.caps.bands -> AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, plan.vid, pid, name, read.bands.size)
                (maxPath && read.bands.size == DeviceProtocol.MAX.caps.bands) || standIn(16, pid, read.bands.size) -> AddedDac(AddedDac.Kind.WALKPLAY_MAX, plan.vid, pid, name, read.bands.size)
                else -> null
            }
            UnknownProbe.Family.FIIO -> if (FiioUserSlotsLookup.has(name) && read.bands.size == GeneratedDevices.SNOWSKY_TINY_A.maxFilters) AddedDac(AddedDac.Kind.FIIO_TINY, plan.vid, pid, name, read.bands.size) else null
            // a KT chip whose bands are not at 0x26 (KT_1132L, KT_3016L) is report only: the test and the template write register 0x26 and up (the S-Link, KT_3016L, while its plan has the map of its own: [UnknownProbe.Plan.kt3016]); the rate is [KtDesignRates.rateFor]'s (null = report only)
            UnknownProbe.Family.KT_MICRO -> if (UnknownTest.ktLayoutRefused(plan, pid) || ktGainUnknown(read) || !read.complete) null // a read without its five bands (a unit whose registers hold text) is never a template
                else KtDesignRates.rateFor(plan.vid, pid, name, read.bands.map { b -> b.f.toInt() }, ktRateTester, u3Tester, plan.kt3016)?.let { AddedDac(AddedDac.Kind.KT_MICRO, plan.vid, pid, name, read.bands.size, it.hz) }
            UnknownProbe.Family.MOONDROP_GEN1, UnknownProbe.Family.SYNAPTICS_CAPE, UnknownProbe.Family.MOONDROP_GEN2_READ -> null
        }
    }

    /** A KT unit whose digital DAC gain is not known (no channel flags, 0x66 not zero): every send would be refused, so it is not added; SEND REPORT, with the reason in the notes of the read. */
    private fun ktGainUnknown(read: UnknownRead.Result): Boolean = (read.backup as? UnknownRead.KtBackup)?.registers?.toMap()?.let { UnknownRead.ktGainUnknown(it) } == true

    internal fun tinyConfig(a: AddedDac) = GeneratedDevices.SNOWSKY_TINY_A.copy(
        productName = a.name,
        capture = FiioCaptureIdentity(a.vid, a.pid, a.name, "added"),
        // The READ decodes every type of the Tiny A's own config (0-6): a slot that holds a pass filter shows as it is, never as a PEAK. The offer is PEAK, LOW SHELF and HIGH SHELF ([AddedDac.OFFERED_TYPES] in [DeviceTarget.caps] and the early check of [DeviceTarget.issues],
        // which every send passes before a frame is planned), written as the Tiny A writes them (register Q x 1.41 for a shelf); the test proved the band write on a USER slot No names, no settings; the rest is the Tiny A's own config (report 7, USER1-3 = 160-162, Close EQ 240, its pacing)
        userSlotNames = false, nameBySlotId = false,
        settings = emptyList(), info = emptyList(), settingsPreview = emptyMap(),
        hardwareVerified = true,
        maxFilters = a.bands,
    )
}
