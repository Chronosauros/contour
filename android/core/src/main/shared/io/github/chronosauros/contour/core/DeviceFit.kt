package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.walkplay.exceedsShelfCeiling
import io.github.chronosauros.contour.family.walkplay.SendBlocked
import kotlin.math.abs

/**
 * "EQ simplified" at the point of a send: one rule above every DAC family. A profile that has more enabled bands than the DAC (10 on an 8-band Hi-MAX), or a shelf the DAC does not have where it has PEAK
 * (the Octave, the Allegro Mini, the Dawn Pro 2), stays as it is in the library and the editor; the send computes the closest bands the DAC takes ([EqSimplify]) and sends those. The planners and codecs
 * are untouched and still refuse a profile with too many bands - this sits above them. The band count always comes from [EqFitTarget.caps].
 */
object DeviceFit {
    /** A number in an issue text: whole values without decimals ("0", "25000"), others to one place. */
    internal fun num(x: Double): String =
        if (x.isFinite() && x == kotlin.math.round(x) && abs(x) < 1e9) x.toLong().toString() else Decimal.fixed(x, 1)
    private const val BLOCK_LABEL_MAX = 30 // as wide as the longest label HOLD TO SEND already shows
    private const val BLOCK_LABEL_GENERIC = "INVALID EQ - EDIT BAND"
    private val bandIssue = Regex("""^Band (\d+): (.*?)(?: outside .*)?$""")
    private val bandCountIssue = Regex("""^(\d+) bands; .* accepts (\d+);""")
    private val bandCountReason = Regex("""^\d+ (enabled )?bands; .+ (has|accepts) \d+""")
    private val bandRowReason = Regex("""^(?:Band )?(\d+): """)

    /**
     * True for a refusal that says only that the profile has more bands than the DAC: WalkPlay "N enabled bands; X has M" (WalkPlay planner) and the FiiO and 1.6 families'
     * "N bands; X accepts M; no truncation" (here). [DeviceFit] treats it as fixable: the band count is what the simplified profile changes.
     */
    fun isBandCountReason(issue: String): Boolean = bandCountReason.containsMatchIn(issue.trim())

    /**
     * The editor row (1-based) a refusal is about ("Band N: type unsupported", "Band N: freq ... outside", WalkPlay's "Band N: outside X supported types/ranges" and "N: SHELF is not supported by X"), or null for a refusal
     * that names no band (the band count, the preamp). [DeviceFit] judges the band itself, not the words of the text.
     */
    fun reasonRow(issue: String): Int? = bandRowReason.find(issue.trim())?.groupValues?.get(1)?.toIntOrNull()

    /**
     * The text HOLD TO SEND shows for the first of [issues] (short, uppercase), e.g. "BAND 10: FREQ 0 HZ - EDIT BAND"
     * or "PREAMP OUT OF RANGE". Anything it does not recognise, or that would not fit, stays the generic label.
     */
    fun blockLabel(issues: List<String>): String {
        val issue = issues.firstOrNull()?.trim() ?: return BLOCK_LABEL_GENERIC
        if (issue == "Read the DAC first") return "READ THE DAC FIRST"
        // an added KT Micro whose bands contradict the design rate of the table ([KtMicroCodec.Snapshot.writeBlocker]): read, never written
        if (issue.contains(Regex(""" is read only(:| in Contour$)"""))) return if (Proven.channel == BuildChannel.PERF) "READ ONLY - NOT VERIFIED" else "READ ONLY"
        // a DAC found under an identity its record never writes (the JIEZI in UAC 1.0): read only by design, not "not verified"
        if (issue.contains(" takes an EQ only in UAC 2.0:") || issue.endsWith(" takes an EQ from Contour only in UAC 2.0")) return "READ ONLY"
        if (issue.startsWith("Pregain") || issue.contains("preamp", ignoreCase = true)) return "PREAMP OUT OF RANGE"
        bandCountIssue.find(issue)?.let { return "${it.groupValues[1]} BANDS - MAX ${it.groupValues[2]}" }
        val m = bandIssue.find(issue) ?: return BLOCK_LABEL_GENERIC
        val base = "BAND ${m.groupValues[1]}: ${m.groupValues[2].uppercase()}"
        return when {
            "$base - EDIT BAND".length <= BLOCK_LABEL_MAX -> "$base - EDIT BAND"
            base.length <= BLOCK_LABEL_MAX -> base
            else -> BLOCK_LABEL_GENERIC
        }
    }

    /** What goes to the DAC for a profile. [profile] is the one to hand to the writer. */
    sealed interface Out {
        val profile: Profile

        /** The profile fits as it is: the same object, the same bytes as before. */
        data class AsIs(override val profile: Profile) : Out

        /** Over the DAC's band count only by disabled bands: the same profile without them; no message. */
        data class EnabledOnly(override val profile: Profile) : Out

        /** [profile] has the bands [EqSimplify] computed ([from] enabled bands of the original, [to] sent); the preamp setting is the original's. */
        data class Simplified(override val profile: Profile, val from: Int, val to: Int, val maxErrorDb: Double, val rmsErrorDb: Double) : Out

        /** Not sent. [issues] are the reasons of the original profile, or of the simplified one when that was refused (its band numbers are not the editor's rows). */
        data class Refused(override val profile: Profile, val issues: List<String>) : Out
    }

    /** A shelf the DAC does not play on a DAC that plays PEAK: sent as a PEAK ([EqSimplify]). */
    private fun swappable(b: Band, caps: DeviceCapabilities): Boolean = b.enabled && b.type.isShelf && b.type !in caps.types && FilterType.PEAK in caps.types

    /** A band that is not a pass filter with a frequency the DAC does not take: it is moved into the range ([EqSimplify]); gain and Q outside the limits are not fixed that way. */
    private fun freqOut(b: Band, caps: DeviceCapabilities): Boolean =
        b.enabled && !b.type.isPass && EqSimplify.validFrequency(b.freqHz) && b.freqHz !in caps.freqMinHz..caps.freqMaxHz

    /** What the fit changes about [b] on its own: a shelf that becomes a PEAK, a frequency moved into the range. */
    private fun adjustable(b: Band, caps: DeviceCapabilities): Boolean = swappable(b, caps) || freqOut(b, caps)

    /** Why [profile] is refused, split into what the simplified profile can change (the band count, a shelf that becomes a PEAK) and the rest. */
    private class Reasons(val all: List<String>, val others: List<String>)

    private fun reasons(target: EqFitTarget, profile: Profile): Reasons {
        val all = target.issues(profile)
        val caps = target.caps
        // Pass filters are immutable. If they use every slot there is nowhere to fit the remaining bands.
        if (all.any { DeviceFit.isBandCountReason(it) } && profile.bands.count { it.enabled } > caps.bands &&
            profile.bands.count { it.enabled && it.type.isPass } >= caps.bands) return Reasons(all, all)
        // a reason about a band is the fit's to fix when that band, looked at itself, breaks nothing but the frequency and/or is a shelf to play as a PEAK (the wording of the planner's text does not matter)
        val others = all.filterNot { issue ->
            DeviceFit.isBandCountReason(issue) ||
                DeviceFit.reasonRow(issue)?.let { row -> profile.bands.getOrNull(row - 1)?.let { adjustable(it, caps) && hardProblems(target, row, it).isEmpty() } } == true
        }
        return Reasons(all, others)
    }

    /**
     * What [b] (editor row [n]) breaks that the fit cannot fix, in the wording of the FiiO block: a type the DAC does not play (a shelf that becomes a PEAK is fine), a gain outside the range of the type it is played as
     * (a shelf played as a PEAK: the PEAK's), a Q outside the range (not for a shelf played as a PEAK: its Q is free), a value that is not a finite number, a pass filter outside the frequency range. Not the frequency of a band the fit moves.
     */
    private fun hardProblems(target: EqFitTarget, n: Int, b: Band): List<String> {
        val caps = target.caps
        val found = ArrayList<String>()
        if (!b.enabled) return found
        val swapped = swappable(b, caps)
        if (b.type !in caps.types && !swapped) found += "Band $n: type unsupported"
        if (!EqSimplify.validFrequency(b.freqHz) || (b.type.isPass && b.freqHz !in caps.freqMinHz..caps.freqMaxHz))
            found += "Band $n: freq ${DeviceFit.num(b.freqHz)} Hz outside ${DeviceFit.num(caps.freqMinHz)}-${DeviceFit.num(caps.freqMaxHz)} Hz"
        val played = if (swapped) FilterType.PEAK else b.type
        val gr = caps.gainRange(played)
        if (!b.gainDb.isFinite() || (!played.isPass && b.gainDb !in gr))
            found += "Band $n: gain ${DeviceFit.num(b.gainDb)} dB outside ${DeviceFit.num(gr.start)}..${DeviceFit.num(gr.endInclusive)} dB"
        val qr = caps.qRange(b.type, b.freqHz)
        if (!swapped && !target.acceptsQ(b.type, b.q, b.freqHz))
            found += "Band $n: ${if (caps.qScale(b.type) != 1.0) (if (b.type.isShelf) "shelf " else "peak ") else ""}Q ${Decimal.fixed(b.q, 2)} outside ${Decimal.fixed(qr.start, 2)}-${Decimal.fixed(qr.endInclusive, 2)}"
        else if (b.exceedsShelfCeiling(caps.shelfForm)) found += SendBlocked.band(caps.name, n, b.type)
        return found
    }

    /** The limits the enabled bands of [profile] break that the fit cannot fix, with the editor's rows. */
    private fun bandProblems(target: EqFitTarget, profile: Profile): List<String> =
        profile.bands.flatMapIndexed { i, b -> hardProblems(target, i + 1, b) }

    private fun enabledOnly(profile: Profile): Profile = profile.copy(bands = profile.bands.filter { it.enabled })

    /** [issues]: what blocks HOLD TO SEND (empty = open). [simplifies]: the send will not write [profile] as it is (the DAC's planner would refuse it): it goes through [forSend]. */
    class Block(val issues: List<String>, val simplifies: Boolean)

    /**
     * What HOLD TO SEND is told about [profile]: [EqFitTarget.issues] as before, except that the band count (and a shelf the DAC lacks where it has PEAK) is not a reason when the profile can be simplified.
     * Cheap (no fit): a band over a limit of the DAC is reported with its editor row, anything else the planner says is returned as it is; empty = the send is open.
     */
    fun block(target: EqFitTarget, profile: Profile): Block {
        val r = reasons(target, profile)
        if (r.all.isEmpty()) return Block(r.all, false)
        if (r.others.size == r.all.size) return Block(r.all, false) // nothing a simplified profile changes
        if (r.others.isNotEmpty()) return Block(r.others, false)
        val caps = target.caps
        val enabled = profile.bands.filter { it.enabled }
        if (enabled.size <= caps.bands && enabled.none { adjustable(it, caps) }) return Block(target.issues(enabledOnly(profile)), true) // over only by disabled bands
        return Block(bandProblems(target, profile), true)
    }

    fun blockIssues(target: EqFitTarget, profile: Profile): List<String> = block(target, profile).issues

    /** The profile to write for [profile], see [Out]. Runs the fit when it has to ([EqSimplify], about 10-60 ms): call it off the UI thread. */
    fun forSend(target: EqFitTarget, profile: Profile): Out {
        val r = reasons(target, profile)
        if (r.all.isEmpty()) return Out.AsIs(profile)
        if (r.others.size == r.all.size) return Out.Refused(profile, r.all)
        if (r.others.isNotEmpty()) return Out.Refused(profile, r.others)
        val caps = target.caps
        val enabled = profile.bands.filter { it.enabled }
        if (enabled.size <= caps.bands && enabled.none { adjustable(it, caps) }) {
            val trimmed = enabledOnly(profile)
            val again = target.issues(trimmed)
            return if (again.isEmpty()) Out.EnabledOnly(trimmed) else Out.Refused(profile, again)
        }
        if (bandProblems(target, profile).isNotEmpty()) return Out.Refused(profile, bandProblems(target, profile))
        var budget = caps.bands
        var last: List<String> = emptyList()
        val limits = HashMap<String, EqSimplify.BandLimit>()
        var tries = 0
        while (budget >= 1 && tries++ < MAX_TRIES) {
            val s = EqSimplify.simplify(profile.bands, budget, caps, caps.dsp, limits, target::acceptsQ) ?: return Out.Refused(profile, r.all)
            val simplified = profile.copy(bands = s.bands)
            val issues = target.issues(simplified)
            if (issues.isEmpty()) return Out.Simplified(simplified, s.fromBands, s.toBands, s.maxErrorDb, s.rmsErrorDb)
            last = issues
            // the EMBER-01's AUTO preamp needs a band of its own for the cut: one more try with a band less
            if (budget == caps.bands && issues.any { it == SendBlocked.autoNoBand(caps.bands) }) { budget--; continue }
            // the fit made a band the DAC's own check will not send ("band N cannot be represented safely": a shelf too steep or too low for the coefficients): fit again with that band held back,
            // unless the profile's own band is refused too - that is the DAC's limit and the profile stays unsendable
            if (!tighten(target, profile, s.bands, issues, limits)) break
        }
        return Out.Refused(profile, last)
    }

    private const val MAX_TRIES = 14
    private val unsafeBand = Regex("""band (\d+) cannot be represented safely""")

    /**
     * Holds back the bands of [result] named by [issues] as not representable: first its Q goes no higher than the original band's, then a shelf's corner moves away from the middle by a third each time (a HIGH SHELF up,
     * a LOW SHELF down), a peak's Q comes down a fifth. False when there is nothing to tighten, or when the original band is refused on its own (the DAC's limit, not the fit's doing).
     */
    private fun tighten(target: EqFitTarget, profile: Profile, result: List<Band>, issues: List<String>, limits: MutableMap<String, EqSimplify.BandLimit>): Boolean {
        val rows = issues.mapNotNull { unsafeBand.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        if (rows.isEmpty() || rows.size != issues.size) return false
        for (row in rows) {
            val b = result.getOrNull(row - 1) ?: return false
            val src = profile.bands.firstOrNull { it.enabled && it.id == b.id } ?: return false
            if (target.issues(profile.copy(bands = listOf(src))).isNotEmpty()) return false
            val cur = limits[b.id] ?: EqSimplify.BandLimit()
            limits[b.id] = when {
                b.q > src.q + 1e-9 && cur.qHi > src.q + 1e-9 -> cur.copy(qHi = src.q)
                b.type == FilterType.HIGH_SHELF -> cur.copy(fLo = maxOf(cur.fLo, b.freqHz * 1.3))
                b.type == FilterType.LOW_SHELF -> cur.copy(fHi = minOf(cur.fHi, b.freqHz / 1.3))
                b.type == FilterType.PEAK -> cur.copy(qHi = minOf(cur.qHi, b.q / 1.25))
                else -> return false
            }
        }
        return true
    }

    /** What happens to the record of a simplified send once the write is over ([recordAfterSend]). */
    enum class RecordAfter {
        /** The record written before the write stays: the DAC holds that version (verified), or is about to show it (not yet confirmed). */
        KEEP,
        /** A send that went as it is: the DAC no longer holds a simplified version, the record is removed. */
        FORGET,
        /** The write was refused, failed or did not read back as written: the record that was there before comes back. */
        RESTORE,
        /** Nothing was written for a profile that needed no record: the record is left as it is. */
        NONE,
    }

    /**
     * The record of a simplified send is written BEFORE the write (the read-back is published to the screens while the send is still running). After it: [changed] = the profile went out as a different one
     * (simplified, enabled bands only); [verified] = the read-back matched; [notConfirmed] = the write ended at SAVE and the DAC has not been read back yet (Allegro Mini, FiiO JA11, DUSK-SP leave the bus): the DAC
     * probably holds the written version and the read that follows must find the record, so it stays. Only a refusal before the write, a write error or a read-back that differs puts the earlier record back.
     */
    fun recordAfterSend(changed: Boolean, verified: Boolean, notConfirmed: Boolean): RecordAfter {
        val landed = verified || notConfirmed
        return when {
            changed && landed -> RecordAfter.KEEP
            changed -> RecordAfter.RESTORE
            landed -> RecordAfter.FORGET
            else -> RecordAfter.NONE
        }
    }

    /**
     * What the DAC plays instead of a library profile after a simplified send: [from] enabled bands of the profile, [to] of the version on the DAC, and how far the two curves are apart ([EqSimplify.curveError]:
     * [maxErrorDb], [rmsErrorDb]). [fewer] = the band count went down ("SIMPLIFIED 10 TO 8 BANDS"); with the same count only a shelf became a PEAK or a frequency moved into the DAC's range.
     */
    data class Simplification(val from: Int, val to: Int, val maxErrorDb: Double, val rmsErrorDb: Double) {
        val fewer: Boolean get() = to < from
    }

    /**
     * [Simplification] of [original] by [onDac], the version a send stored ([contentKey] of the original). Null when the two send the same bands: a send of the enabled bands only
     * ([Out.EnabledOnly]) also leaves a record, and that is not a simplified curve. Pure; [dsp] is how the DAC plays a band, as the fit used it.
     */
    fun simplification(original: Profile, onDac: Profile, dsp: DacDsp): Simplification? {
        if (contentKey(onDac) == contentKey(original)) return null
        val (max, rms) = EqSimplify.curveError(original.bands, onDac.bands, dsp) ?: return null
        return Simplification(original.bands.count { it.enabled }, onDac.bands.count { it.enabled }, max, rms)
    }

    /** A stable fingerprint of what [profile] would send: the enabled bands (type, frequency, gain, Q, in order) and the preamp setting. Tells which original a stored simplified profile was made from. */
    fun contentKey(profile: Profile): String {
        val sb = StringBuilder()
        for (b in profile.bands) if (b.enabled) sb.append(b.type.name).append(' ').append(Decimal.key(b.freqHz)).append(' ').append(Decimal.key(b.gainDb)).append(' ').append(Decimal.key(b.q)).append('\n')
        sb.append("preamp ").append(profile.preampDb?.let(Decimal::key))
        return sha256(sb.toString().encodeToByteArray())
    }
}
