package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.core.ApoText
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DacImport
import io.github.chronosauros.contour.core.EqByEarJson
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ImportedEq
import io.github.chronosauros.contour.core.DeviceFit
import io.github.chronosauros.contour.core.DeviceProtocol
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.LibraryFile
import io.github.chronosauros.contour.core.Preamp
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.isPass
import io.github.chronosauros.contour.core.isShelf
import io.github.chronosauros.contour.core.WalkPlay
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.coreTexts
import kotlin.math.roundToLong

internal fun round1(x: Double) = (x * 10).roundToLong() / 10.0
internal fun round2(x: Double) = (x * 100).roundToLong() / 100.0

private fun Band.validForLibrary() = freqHz.isFinite() && freqHz > 0.0 && q.isFinite() && q > 0.0 && gainDb.isFinite()

/** Import rules: device ranges, supported types, the selected device slot count. Returns the bands and a one-line report. */
object Importer {
    /** [fitDevice] plus what the reader already did to the file (channel chosen, empty filters skipped), as one line. */
    fun fit(eq: ImportedEq, protocol: DeviceTarget = DeviceTarget.MICRO): Pair<ImportedEq, UiText?> {
        val parts = ArrayList<UiText>()
        eq.notes.mapTo(parts) { UiText.Core(it) }
        val (valid, invalid) = eq.bands.partition { it.validForLibrary() }
        val padding = invalid.count(ApoText::doesNothing)
        emptyNote(padding)?.let { parts += it }
        val refused = invalid.size - padding
        if (refused > 0) parts += UiText.plural(R.plurals.import_unsupported_filters_dropped, refused, refused)
        val clean = if (invalid.isEmpty()) eq else eq.copy(bands = valid)
        val (fitted, note) = if (valid.isEmpty()) clean to null else fitDevice(clean, protocol)
        if (note != null) parts += note
        val report = if (parts.isEmpty()) null else UiText.Joined(parts)
        return fitted to report
    }

    /** Keep extra active bands for send-time fitting, up to the limit RESTORE accepts. */
    private fun limit(bands: List<Band>, notes: MutableList<UiText>): List<Band> {
        val over = bands.size - LibraryFile.MAX_BANDS
        if (over <= 0) return bands
        notes += UiText.plural(R.plurals.import_bands_over_dropped, over, over, LibraryFile.MAX_BANDS)
        // An OFF filter near the start must not displace a playing one near the end.
        var offSlots = LibraryFile.MAX_BANDS - bands.count { it.enabled }
        return bands.asSequence().filter { it.enabled || offSlots-- > 0 }.take(LibraryFile.MAX_BANDS).toList()
    }

    private fun fitDevice(eq: ImportedEq, protocol: DeviceTarget): Pair<ImportedEq, UiText?> {
        // Micro/Max: the 1.3.x clamp-and-drop fit.
        if (protocol.usesWalkPlayRules) return fitWalkPlay(eq, protocol)
        // FiiO KA15: preserve file intent within the library limit (including fractional preamp).
        // The one exception is a filter that does nothing (0 dB): the file import keeps those, so they must not be what blocks the send.
        val (nonEmpty, emptyNote) = settleEmpty(eq.bands, protocol)
        val notes = ArrayList<UiText>()
        if (emptyNote != null) notes += emptyNote
        val settled = limit(nonEmpty, notes)
        val issues = DeviceFit.blockIssues(protocol, Profile("import", "import", bands = settled, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)).takeIf { it.isNotEmpty() }
        if (issues != null) notes += UiText.res(R.string.import_preserved_send_blocked, coreTexts(issues))
        return (if (settled == eq.bands) eq else eq.copy(bands = settled)) to (if (notes.isEmpty()) null else UiText.Joined(notes))
    }

    /**
     * The file import keeps the filters at 0 dB, but a DAC has so many bands and so many types: for a native DAC (not the WalkPlay fit, which has its own rules) the
     * ones that do nothing are made to fit, because leaving them out or moving them changes no sound. A 0 dB filter of a type the DAC does not offer is left out; the others are moved into
     * the DAC's frequency and Q range; and when the file still has more filters than the DAC has bands, 0 dB ones are left out, last first, only as many as it takes ([ApoText.dropEmptyToFit]).
     * Filters with gain are never touched. Returns the bands and a note when any filter was left out.
     */
    private fun settleEmpty(bands: List<Band>, protocol: DeviceTarget): Pair<List<Band>, UiText?> {
        val caps = protocol.caps
        var left = 0
        val fitted = bands.mapNotNull { b ->
            when {
                !ApoText.doesNothing(b) -> b
                b.type !in caps.types -> { left++; null }
                else -> b.copy(freqHz = b.freqHz.coerceIn(caps.freqMinHz, caps.freqMaxHz), q = b.q.coerceIn(protocol.qRange(b.type)))
            }
        }
        val (fits, over) = ApoText.dropEmptyToFit(fitted, caps.bands)
        return fits to emptyNote(left + over)
    }

    private fun emptyNote(n: Int): UiText? = if (n == 0) null else UiText.plural(R.plurals.import_empty_filters_skipped, n, n)

    /** Micro/Max rules: device ranges, supported types, the selected device slot count; the same rules for a writable Echo-A, held to its own caps. */
    private fun fitWalkPlay(eq: ImportedEq, protocol: DeviceTarget): Pair<ImportedEq, UiText?> {
        val caps = protocol.caps
        val notes = ArrayList<UiText>()
        var bands = eq.bands
        // a shelf the DAC lacks stays when it plays PEAK: the send plays it as a PEAK (EQ simplified); every other type the DAC does not take is dropped
        val playsAsPeak = { b: Band -> b.type.isShelf && b.type !in caps.types && FilterType.PEAK in caps.types }
        val unsupported = bands.count { it.type !in caps.types && !playsAsPeak(it) }
        if (unsupported > 0) {
            bands = bands.filter { it.type in caps.types || playsAsPeak(it) }
            notes += UiText.plural(R.plurals.import_unsupported_filters_dropped, unsupported, unsupported)
        }
        // The file import keeps the filters at 0 dB: they go first when the file has more filters than the DAC has bands.
        ApoText.dropEmptyToFit(bands, caps.bands).let { (fits, n) -> if (n > 0) { bands = fits; notes += emptyNote(n)!! } }
        // Then the filters the file has switched OFF, last first and only as many as it takes: an OFF filter among the first ones must not keep its place
        // while a filter that plays is cut off the end (a 10-filter file with two OFF lines fits an 8-band DAC whole).
        if (bands.size > caps.bands) {
            var extra = bands.size - caps.bands
            val out = HashSet<Int>()
            for (i in bands.indices.reversed()) {
                if (extra == 0) break
                if (!bands[i].enabled) { out += i; extra-- }
            }
            if (out.isNotEmpty()) {
                bands = bands.filterIndexed { i, _ -> i !in out }
                notes += UiText.plural(R.plurals.import_disabled_filters_skipped, out.size, out.size)
            }
        }
        // More filters with gain than the DAC has bands stay in the profile: the send simplifies them ([DeviceFit], EQ simplified) and the profile in the library is the file's.
        var clamped = 0
        bands = limit(bands, notes).map { b ->
            // Only pass filters need to move into range now. The send fits other out-of-range bands.
            val f = if (b.type.isPass) Math.round(b.freqHz.coerceIn(caps.freqMinHz, caps.freqMaxHz)).toDouble()
                else Math.round(b.freqHz).toDouble().coerceAtLeast(1.0)
            // down: boosts never grow. An emulated HIGH SHELF goes down to the preamp's grid, because its gain is folded into the preamp register (DeviceTarget.highShelfStepDb). A shelf played as a PEAK is held to the PEAK's gain range.
            val gainRange = caps.gainRange(if (playsAsPeak(b)) FilterType.PEAK else b.type)
            val g = Preamp.floorTo(b.gainDb.coerceIn(gainRange.start, gainRange.endInclusive), if (b.type == FilterType.HIGH_SHELF) protocol.highShelfStepDb ?: 0.1 else 0.1)
            val qRange = caps.qRange(b.type)
            // Q keeps the precision the file brought (0.707 stays 0.707); the family codec rounds it when it builds the register value.
            val q = b.q.coerceIn(qRange.start, qRange.endInclusive)
            if (f != b.freqHz || g != b.gainDb || q != b.q) clamped++
            b.copy(freqHz = f, gainDb = g, q = q)
        }
        if (clamped > 0) notes += UiText.plural(R.plurals.import_bands_clamped, clamped, clamped)
        // Nothing is clamped and nothing rounds up: the preamp goes down to 0.1 dB (quieter, never louder); only when that
        // would flip the planner's verdict is the exact file value kept. A refused value is refused with its number.
        val pre = eq.preampDb?.let { protocol.fitImportedPreamp(bands, it) }
        if (pre != null && !protocol.preampFits(bands, pre)) {
            val shown = if (pre == Math.rint(pre) && Math.abs(pre) < 1e15) pre.toLong().toString() else pre.toString()
            notes += UiText.res(R.string.import_preamp_kept, shown)
        }
        return ImportedEq(bands, pre) to (if (notes.isEmpty()) null else UiText.Joined(notes))
    }

    /**
     * APO / AutoEQ / squig.link / hangout text, else EQ by Ear JSON; null when nothing parseable. APO text whose filter or preamp lines were all unreadable comes back
     * with no bands and the notes that name them, so the import says why nothing came in instead of "no filters" (review 18.11.2026: the notes of the audit L15 fix
     * were lost exactly when every line was unreadable). Callers treat no bands as nothing to import.
     */
    fun parse(text: String?): ImportedEq? {
        if (text.isNullOrBlank()) return null
        val apo = runCatching { ApoText.parseImport(text) }.getOrNull()
        if (apo != null && apo.bands.isNotEmpty()) return apo
        val j = runCatching { EqByEarJson.parse(text) }.getOrNull()
        return j?.takeIf { it.bands.isNotEmpty() || it.notes.isNotEmpty() } ?: apo?.takeIf { it.notes.isNotEmpty() }
    }

    /** Exact DAC conversion; never pass through the lossy clipboard fitter. */
    fun fromDac(bands: List<WalkPlay.DeviceBand>, preampDb: Int, protocol: DeviceProtocol = DeviceProtocol.MICRO): DacImport =
        protocol.importExact(bands, preampDb)
}

