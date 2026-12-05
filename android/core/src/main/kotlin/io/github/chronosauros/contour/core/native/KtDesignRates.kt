package io.github.chronosauros.contour.core.native

/**
 * The rate a KT Micro DSP designs its biquads for, by VID and PID: a band plays at register frequency x stream rate / design rate, so a wrong rate puts every band an octave off. The rate cannot be found by an
 * acoustic check on an unsaved band: on the CHU II DSP (31B2:0113) a band written without SAVE is designed for another rate than the same band written with SAVE (measured in a 711 coupler, phone at 48 kHz, tones 1000 and
 * 2000 Hz at -30 dBFS: PEAK -12 dB at register 1000, Q 3, written without SAVE, lowers 2000 Hz by 12.1 dB and 1000 Hz by 0.5 dB; the same band sent by Contour with SAVE lowers 1000 Hz by about 12 dB and leaves 2000 Hz; dac-lab run
 * 2026-12-02-dac-check-01-phone). So a table is the only source: a KT Micro that is not in it is report only, with the test.
 *
 * Sources, per row: the maker's own tool (https://equalizer.kiwiears.com, bundle `/assets/index-DPU6K95a.js`, the list of devices that starts with "KT-0211L Allegro Mini": product id and description), and our measurements
 * ([measured]: the rate was measured on a unit with that product id; otherwise it is taken from the chip name the maker gives, which the measured units share). 3302:2043 is not in that tool: its maker's tool is WalkPlay's page, whose
 * catalogue and code name the chip and halve the frequency (PROTOCOL.md, "The MUSE HiFi U3").
 */
object KtDesignRates {
    /** [maker]: the description the maker's tool gives the product id; [source]: where the rate comes from. */
    class Row(val vid: Int, val pid: Int, val rateHz: Int, val measured: Boolean, val maker: String, val source: String)

    val TABLE: List<Row> = listOf(
        Row(0x31B2, 0x0111, 24000, true, "KT-0211L Allegro Mini", "measured on the Allegro Mini (run 2026-10-25-kiwi-ears-allegro-mini-05-phone-nothing) and the JCally JM12 (runs 2026-11-10-jcally-jm12-*)"),
        Row(0x31B2, 0x0117, 24000, false, "KT-0211L Allegro Nano", "chip name KT-0211L, as the Allegro Mini"),
        Row(0x31B2, 0x011B, 24000, false, "KT-0211L Kiwi Ears Coda", "chip name KT-0211L, as the Allegro Mini"),
        Row(0x3302, 0x20E3, 24000, true, "KT-0211L AD1", "measured on the Kiwi Ears AD1 (runs 2026-11-13-kiwi-ears-ad1-*)"),
        Row(0x3302, 0x2017, 24000, false, "KT-0211L USB DAC", "chip name KT-0211L, as the Allegro Mini and the AD1"),
        Row(0x3302, 0x2043, 24000, false, "KT02H20 MUSE HiFi U3", "WalkPlay's product catalogue (SchemeNo 17) and the code of its page for that scheme (class KT02H20, `setEqInfo`: register = frequency / 2, the same register is saved), as the AD1 (the same scheme, measured) and the JCally JM12 (USB name KT02H20, measured); research/protocol/PROTOCOL.md"),
        Row(0x31B2, 0x0113, 48000, true, "KT-0113L AD1 Pro", "measured on the Moondrop CHU II DSP (runs 2026-11-28-moondrop-chu-ii-dsp-*, the coupler run 2026-12-02-dac-check-01-phone)"),
    )

    fun find(vid: Int, pid: Int): Row? = TABLE.firstOrNull { it.vid == vid && it.pid == pid }

    /**
     * The highest band frequency register of [registersHz] that a DSP designing at [rateHz] cannot have, or null when every one fits: a biquad designed at 24 000 Hz has no band above 12 000 Hz. A unit that holds one does not design at the
     * rate of its row, whatever its product id says (issue 32: "CDS KTAudio", 31B2:0111, firmware "V01.", a band at register 15655), and an EQ written for that rate would play at other frequencies. Only added DACs are asked; a unit of the
     * table whose EQ another tool wrote above half the rate is held back too, until that band is changed there.
     */
    fun contradiction(rateHz: Int, registersHz: List<Int>): Int? = registersHz.filter { it > rateHz / 2 }.maxOrNull()

    /** The line of the report's notes: which rate was used and whether it is measured on this product id or taken from the chip name; for an id that is not in the table, that it is report only; for a unit whose bands ([registersHz], as read) contradict the table, that too. */
    fun note(vid: Int, pid: Int, registersHz: List<Int> = emptyList()): String = find(vid, pid)?.let { r ->
        contradiction(r.rateHz, registersHz)?.let { return "design rate ${r.rateHz} Hz does not fit this unit: a band is at register $it, above ${r.rateHz / 2}: report only" }
        "design rate ${r.rateHz} Hz: " + if (r.measured) "measured on this product id" else "from the chip name ${r.maker.substringBefore(' ')}, not measured on this product id"
    } ?: "design rate unknown for this product id: report only"
}
