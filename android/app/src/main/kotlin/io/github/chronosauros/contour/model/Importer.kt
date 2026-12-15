package io.github.chronosauros.contour.model

import io.github.chronosauros.contour.core.ApoText
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DacImport
import io.github.chronosauros.contour.core.EqByEarJson
import io.github.chronosauros.contour.core.ImportedEq
import io.github.chronosauros.contour.core.DeviceFit
import io.github.chronosauros.contour.core.DeviceProtocol
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.LibraryFile
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.WalkPlay
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.coreTexts
import kotlin.math.roundToLong

internal fun round1(x: Double) = (x * 10).roundToLong() / 10.0
internal fun round2(x: Double) = (x * 100).roundToLong() / 100.0

private fun Band.validForLibrary() = freqHz.isFinite() && freqHz > 0.0 && q.isFinite() && q > 0.0 && gainDb.isFinite()

/** Preserve the file within the library format limits. Returns the bands and a one-line report. */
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
        // Keep the source profile intact. The last connected DAC is only a preview of send issues.
        val notes = ArrayList<UiText>()
        val source = if (protocol.usesWalkPlayRules) eq.bands else {
            // Retain the native importer's treatment of neutral padding.
            val (bands, note) = settleEmpty(eq.bands, protocol)
            if (note != null) notes += note
            bands
        }
        val settled = limit(source, notes)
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

    /** Exact DAC conversion; keep the original register checks. */
    fun fromDac(bands: List<WalkPlay.DeviceBand>, preampDb: Int, protocol: DeviceProtocol = DeviceProtocol.MICRO): DacImport =
        protocol.importExact(bands, preampDb)
}

