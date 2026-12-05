package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.devices.FlatBand
import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.devices.WalkPlayData
import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.FiioUserSlotsLookup
import io.github.chronosauros.contour.core.native.FiioCaptureIdentity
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
     * shelf may come out far too strong. It goes by the product id, so an entry stored by 1.9.0 or 1.9.1 follows it too. The read still shows every type ([DeviceProtocol.importExact]).
     */
    val offeredTypes: Set<FilterType> get() = if (kind == Kind.WALKPLAY_MAX && pid in AddableDacs.SCHEME_18) setOf(FilterType.PEAK) else OFFERED_TYPES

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
    private fun template(id: String, name: String, schemeNo: Int, bands: Int, flat: List<FlatBand>) = GeneratedDevices.CRINEAR_PROTOCOL_MAX.copy(
        id = id, name = name, productId = NO_PRODUCT_ID, usbName = null, schemeNo = schemeNo, bands = bands, gainMinDb = -10.0, gainMaxDb = 10.0, types = AddedDac.OFFERED_TYPES, factoryFlat = flat)
    /** A spare band is the one the KEYX holds: PEAK, 100 Hz, 0 dB, Q 1 (devicePEQ's `defaultResetFiltersValues`). The coefficients the KEYX holds are the Max's (RBJ at 96 000 Hz, [AddedKeyxTest]). */
    val SCHEME_15: WalkPlayData = template("scheme-15", "WalkPlay SchemeNo15", 15, 8, List(8) { FlatBand(100, 1.0) })
    /** The spare bands stay the Max's, as 1.9.0 and 1.9.1 sent them. */
    val SCHEME_16: WalkPlayData = template("scheme-16", "WalkPlay SchemeNo16", 16, GeneratedDevices.CRINEAR_PROTOCOL_MAX.bands, GeneratedDevices.CRINEAR_PROTOCOL_MAX.factoryFlat)
}

object AddedDacs {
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
     * report only (the FreeDSP Mini's path needs frames of its own that data alone does not give). KT Micro is offered when [KtDesignRates] has its VID and PID (the rate cannot be found by an acoustic check on an unsaved band): anything else on KT Micro is the test and the report only, and so is a unit whose own bands contradict the table ([KtDesignRates.contradiction]).
     */
    fun templateFor(read: UnknownRead.Result, plan: UnknownProbe.Plan, productName: String?, pid: Int): AddedDac? {
        val name = productName?.takeIf { it.isNotBlank() } ?: return null
        if (supportedByRecord(plan.vid, pid, name)) return null
        return when (plan.family) {
            UnknownProbe.Family.WALKPLAY -> when {
                plan.vid != 0x3302 -> null
                (pid in AddableDacs.SCHEME_11 && read.bands.size == DeviceProtocol.MICRO.caps.bands) || standIn(11, pid, read.bands.size) -> AddedDac(AddedDac.Kind.WALKPLAY_ECHO, plan.vid, pid, name, read.bands.size)
                pid in AddableDacs.SCHEME_15 && read.bands.size == DeviceProtocol.SCHEME_15.caps.bands -> AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, plan.vid, pid, name, read.bands.size)
                ((pid in AddableDacs.SCHEME_16 || pid in AddableDacs.SCHEME_18) && read.bands.size == DeviceProtocol.MAX.caps.bands) || standIn(16, pid, read.bands.size) -> AddedDac(AddedDac.Kind.WALKPLAY_MAX, plan.vid, pid, name, read.bands.size)
                else -> null
            }
            UnknownProbe.Family.FIIO -> if (FiioUserSlotsLookup.has(name) && read.bands.size == GeneratedDevices.SNOWSKY_TINY_A.maxFilters) AddedDac(AddedDac.Kind.FIIO_TINY, plan.vid, pid, name, read.bands.size) else null
            // a KT chip whose bands are not at 0x26 (KT_1132L, KT_3016L) is report only: the test and the template write register 0x26 and up
            UnknownProbe.Family.KT_MICRO -> if (UnknownTest.ktOtherLayout(pid) || ktGainUnknown(read)) null else KtDesignRates.find(plan.vid, pid)?.takeIf { KtDesignRates.contradiction(it.rateHz, read.bands.map { b -> b.f.toInt() }) == null }?.let { AddedDac(AddedDac.Kind.KT_MICRO, plan.vid, pid, name, read.bands.size, it.rateHz) }
            UnknownProbe.Family.MOONDROP_GEN1, UnknownProbe.Family.SYNAPTICS_CAPE -> null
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
