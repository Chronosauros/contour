package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay
import io.github.chronosauros.contour.core.Discovery
import io.github.chronosauros.contour.core.FeatureGates

/**
 * The rate a KT Micro DSP designs its biquads for, by VID and PID: a band plays at register frequency x stream rate / design rate, so a wrong rate puts every band an octave off. The rate cannot be found by an
 * acoustic check on an unsaved band: on the CHU II DSP (31B2:0113) a band written without SAVE is designed for another rate than the same band written with SAVE (measured in a 711 coupler, phone at 48 kHz, tones 1000 and
 * 2000 Hz at -30 dBFS: PEAK -12 dB at register 1000, Q 3, written without SAVE, lowers 2000 Hz by 12.1 dB and 1000 Hz by 0.5 dB; the same band sent by Contour with SAVE lowers 1000 Hz by about 12 dB and leaves 2000 Hz; dac-lab run
 * 2026-12-02-dac-check-01-phone). So a table is the source: a KT Micro that is not in it is report only, with the test, unless [ktRateEnabled] opens it for a tone probe with an assumed rate.
 *
 * Sources, per row: the maker's own tool (https://equalizer.kiwiears.com, bundle `/assets/index-DPU6K95a.js`, the list of devices that starts with "KT-0211L Allegro Mini": product id and description), and our measurements
 * ([measured]: the rate was measured on a unit with that product id; otherwise it is taken from the chip name the maker gives, which the measured units share). 3302:2043 is not in that tool: its maker's tool is WalkPlay's page, whose
 * catalogue and code name the chip and halve the frequency (PROTOCOL.md, "The MUSE HiFi U3").
 */
object KtDesignRates {
    /**
     * THE switch of the tone probe: the Beta is built with true, and the release switches it to false when nobody has confirmed a rate. true = a KT unit with the register layout from 0x26 that passed TEST EQ and whose design rate is not known for its product - 31B2:0111 under a USB
     * name other than the Allegro Mini's and the JM12's ([Row.names]), a product id outside the table (31B2:0021 of issue 37) - is added (ADD TO CONTOUR) as TEST with an ASSUMED rate ([rateFor]), so that its owner makes a tone probe through the plain Tune and HOLD TO SEND (with SAVE): 24 000 Hz,
     * or 48 000 Hz when the bands it holds say it is not 24 000 ([contradiction]). The probe settles the rate: with PEAK -12 dB at register 1000, at an assumed 24 000 Hz the tone that goes quiet is 1000 Hz when the rate is right and 500 Hz when the unit designs for 48 000 Hz; at an assumed
     * 48 000 Hz it is 1000 Hz when right and 2000 Hz when the unit designs for 24 000 Hz. false = such a unit is the test and the report only, as in 1.9.2. Who confirms it: the reporters of
     * https://github.com/Chronosauros/contour/issues/39, https://github.com/Chronosauros/contour/issues/50, https://github.com/Chronosauros/contour/issues/32 (a band at register 15655, so 48 000 Hz) and https://github.com/Chronosauros/contour/issues/37, each by a tone probe.
     * An entry added while it was true keeps its assumed rate ([io.github.chronosauros.contour.core.AddedDac.designRateHz]) when the switch is false: a stored entry is not asked again.
     */
    internal val ktRateEnabled: Boolean get() = FeatureGates.isEnabled("kt-rate")

    /**
     * Whether the MUSE HiFi U3 (3302:2043, https://github.com/Chronosauros/contour/issues/25) has its row in the table ([rateFor]). A new family opened for the beta only (owner's decision, 06.12.2026): nobody has confirmed a send to a U3 with Contour, and its rate comes from WalkPlay's
     * catalogue and page, not from a measurement. true = the Beta builds with the row, so the U3 is added at 24 000 Hz ("from the chip name"); false = no row: the U3 is report only, unless [ktRateEnabled] opens it as a unit whose rate is not known. The reporter of issue 25 confirms it.
     */
    internal val u3Enabled: Boolean get() = FeatureGates.isEnabled("u3")

    /**
     * [maker]: the description the maker's tool gives the product id; [source]: where the rate comes from. [names]: the exact USB product names the rate holds under, or null when the product id alone decides (every row but two): 31B2:0111, which several makers' products share
     * under their own names, is measured under two names only; 3302:2017 is known from the chip name alone, and nobody has reported a unit of it, so its set is empty (any name is a unit nobody has reported: report only, or an assumed rate while [ktRateEnabled]).
     * [nameNote]: what the note says for a unit whose name is not in [names] (the beginning of "design rate: ...: report only").
     */
    class Row(val vid: Int, val pid: Int, val rateHz: Int, val measured: Boolean, val maker: String, val source: String, val names: Set<String>? = null, val nameNote: String? = null)

    /** Where a rate comes from: [MEASURED] on this product id, [CHIP_NAME] taken from the chip the maker names (not measured on this product id), [ASSUMED] for the tone probe, known for no row. */
    enum class Basis { MEASURED, CHIP_NAME, ASSUMED }

    /** The rate [rateFor] decided on and where it comes from. */
    class Rate(val hz: Int, val basis: Basis)

    /** The USB names 31B2:0111 was measured under: the Allegro Mini's (its name and aliases) and the JCally JM12's, from their records. */
    private val NAMES_0111 = Discovery.usb("kiwi-ears-allegro-mini").let {
        it.nameAliases + requireNotNull(it.productName) + requireNotNull(Discovery.usb("jcally-jm12").productName)
    }

    // Kiwi's index-DPU6K95a.js assigns 0BDA:0023 the Allegro Mini's KT_0211L configuration (issue #80).
    internal val allegroBal = Row(0x0BDA, 0x0023, 24000, false, "KT-0211L Allegro BAL",
        "equalizer.kiwiears.com/assets/index-DPU6K95a.js, 0BDA:0023 KT_0211L", setOf("KiwiEars Allegro BAL"))

    private val baseRows = listOf(
        Row(0x31B2, 0x0111, 24000, true, "KT-0211L Allegro Mini", "measured on the Allegro Mini (run 2026-10-25-kiwi-ears-allegro-mini-05-phone-nothing) and the JCally JM12 (runs 2026-11-10-jcally-jm12-*), and under those two USB names only", NAMES_0111, "31B2:0111 is measured on the Allegro Mini and the JCally JM12 only"),
        Row(0x31B2, 0x0117, 24000, false, "KT-0211L Allegro Nano", "chip name KT-0211L, as the Allegro Mini"),
        Row(0x31B2, 0x011B, 24000, false, "KT-0211L Kiwi Ears Coda", "chip name KT-0211L, as the Allegro Mini"),
        Row(0x3302, 0x20E3, 24000, true, "KT-0211L AD1", "measured on the Kiwi Ears AD1 (runs 2026-11-13-kiwi-ears-ad1-*)"),
        Row(0x3302, 0x2017, 24000, false, "KT-0211L USB DAC", "chip name KT-0211L, as the Allegro Mini and the AD1, for no reported USB product name yet", emptySet(), "3302:2017 is known from the chip name for no reported product name"),
        Row(0x3302, 0x2043, 24000, false, "KT02H20 MUSE HiFi U3", "WalkPlay's product catalogue (SchemeNo 17) and the code of its page for that scheme (class KT02H20, `setEqInfo`: register = frequency / 2, the same register is saved), as the AD1 (the same scheme, measured) and the JCally JM12 (USB name KT02H20, measured); research/protocol/PROTOCOL.md"),
        Row(0x31B2, 0x0113, 48000, true, "KT-0113L AD1 Pro", "measured on the Moondrop CHU II DSP (runs 2026-11-28-moondrop-chu-ii-dsp-*, the coupler run 2026-12-02-dac-check-01-phone)"),
    )

    val TABLE: List<Row> get() = if (ktRateEnabled) baseRows + allegroBal else baseRows

    fun find(vid: Int, pid: Int, ktRateTester: Boolean = ktRateEnabled): Row? =
        if (vid == allegroBal.vid) allegroBal.takeIf { ktRateTester && it.pid == pid }
        else baseRows.firstOrNull { it.vid == vid && it.pid == pid }

    /**
     * The highest band frequency register of [registersHz] that a DSP designing at [rateHz] cannot have, or null when every one fits: a biquad designed at 24 000 Hz has no band above 12 000 Hz. A unit that holds one does not design at the
     * rate of its row, whatever its product id says (issue 32: "CDS KTAudio", 31B2:0111, firmware "V01.", a band at register 15655), and an EQ written for that rate would play at other frequencies. Only added DACs are asked; a unit of the
     * table whose EQ another tool wrote above half the rate is held back too, until that band is changed there.
     */
    fun contradiction(rateHz: Int, registersHz: List<Int>): Int? = io.github.chronosauros.contour.family.ktmicro.KtCodec.contradiction(rateHz, registersHz)

    /**
     * The rate Contour designs an added KT unit's bands for, or null (report only), with where it comes from. [name] is the USB product name, [registersHz] the band registers as read. In this order: a row of the table gives its rate (an id whose [Row.names] do not include [name] has no row
     * for this unit; the MUSE U3 has none unless [u3Tester]) unless a band is above half of it ([contradiction]: then report only); a unit without a row is report only unless [ktRateTester], which gives it 24 000 Hz, or 48 000 Hz when its bands contradict 24 000 Hz (issue 32: a band at register 15655),
     * and none when they contradict both. A chip of another register layout ([UnknownTest.ktOtherLayout]) is given no assumed rate, but the S-Link (31B2:3016) while [kt3016Tester] ([UnknownProbe.kt3016Enabled]) and [ktRateTester] are both on; the other gates of the test ([UnknownTest.ktBandsPlausible]) and of the gain stay with the callers.
     */
    fun rateFor(vid: Int, pid: Int, name: String?, registersHz: List<Int> = emptyList(), ktRateTester: Boolean = ktRateEnabled, u3Tester: Boolean = u3Enabled, kt3016Tester: Boolean = UnknownProbe.kt3016Enabled): Rate? = verdict(vid, pid, name, registersHz, ktRateTester, u3Tester, kt3016Tester).rate

    /** The line of the report's notes: which rate was used and where it comes from (measured on this product id, taken from the chip name, or assumed for the tone probe); for a unit without a rate, why it is report only ([rateFor] decides, this says). */
    fun note(vid: Int, pid: Int, name: String?, registersHz: List<Int> = emptyList(), ktRateTester: Boolean = ktRateEnabled, u3Tester: Boolean = u3Enabled, kt3016Tester: Boolean = UnknownProbe.kt3016Enabled): String = verdict(vid, pid, name, registersHz, ktRateTester, u3Tester, kt3016Tester).note

    private class Verdict(val rate: Rate?, val note: String)

    private fun verdict(vid: Int, pid: Int, name: String?, registersHz: List<Int>, ktRateTester: Boolean, u3Tester: Boolean, kt3016Tester: Boolean): Verdict {
        val listed = find(vid, pid, ktRateTester)?.takeIf { it.vid != 0x3302 || it.pid != 0x2043 || u3Tester }
        val row = listed?.takeIf { it.names == null || name in it.names }
        if (row != null) {
            contradiction(row.rateHz, registersHz)?.let { return Verdict(null, "design rate ${row.rateHz} Hz does not fit this unit: a band is at register $it, above ${row.rateHz / 2}: report only") }
            return Verdict(Rate(row.rateHz, if (row.measured) Basis.MEASURED else Basis.CHIP_NAME),
                "design rate ${row.rateHz} Hz: " + if (row.measured) "measured on this product id" else "from the chip name ${row.maker.substringBefore(' ')}, not measured on this product id")
        }
        // The two exact-name probes never fall through to an assumed rate.
        if (vid == allegroBal.vid || vid == UnknownProbe.CM991_VID) return Verdict(null, "design rate unknown for this product id: report only")
        // a chip with another register layout is never offered a write, so no rate is assumed for it (the note says what a report-only unit is: unknown); the S-Link has a map of its own ([KtRegisterMap.kt3016]) while [UnknownProbe.kt3016Enabled]
        if (ktRateTester && (!UnknownTest.ktOtherLayout(pid) || (kt3016Tester && UnknownProbe.is3016(vid, pid)) || UnknownProbe.pj3Matches(vid, pid, name))) {
            for (hz in listOf(24000, 48000)) if (contradiction(hz, registersHz) == null) return Verdict(Rate(hz, Basis.ASSUMED), "design rate $hz Hz assumed for the tone probe: not known for this product")
        }
        val byName = listed?.takeIf { it.names != null }
        return Verdict(null, if (byName != null) "design rate: ${byName.nameNote}: report only" else "design rate unknown for this product id: report only")
    }
}
