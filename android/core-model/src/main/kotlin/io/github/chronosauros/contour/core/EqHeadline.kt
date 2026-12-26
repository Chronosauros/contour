package io.github.chronosauros.contour.core

/** The graph's short headline for the first refusal; the detailed planner reasons stay untouched. */
fun DeviceCapabilities.invalidEqHeadline(profile: Profile, reasons: List<String>, acceptsQ: (FilterType, Double, Double?) -> Boolean): String {
    // The graph shows this headline when it cannot draw the curve: that failure names its cause before any send blocker.
    val curveFailure = runCatching { Dsp.responseDb(profile.bands, dsp) }.exceptionOrNull()?.message
    val issue = (curveFailure ?: reasons.firstOrNull()).orEmpty().trim().lowercase()
    val band = Regex("""^band (\d+):""").find(issue)?.groupValues?.get(1)?.toIntOrNull()
        ?.let { profile.bands.getOrNull(it - 1) }
        ?: if ("no finite response" in issue) profile.bands.firstOrNull {
            it.enabled && (!it.freqHz.isFinite() || it.freqHz !in freqMinHz..freqMaxHz ||
                !it.gainDb.isFinite() || (!it.type.isPass && it.gainDb !in gainRange(it.type)) ||
                !acceptsQ(it.type, it.q, it.freqHz))
        } else null
    val cause = when {
        Regex("""^\d+ (enabled )?bands;""").containsMatchIn(issue) -> "band count"
        // A shelf without a real response also fails the preamp calculation: name the shelf, not the preamp.
        band == null && "no finite response" in issue &&
            profile.bands.any { it.enabled && (it.type == FilterType.LOW_SHELF || it.type == FilterType.HIGH_SHELF) } -> "shelf gain or Q"
        issue.startsWith("pregain") || issue.startsWith("preamp") || issue.startsWith("auto preamp") ||
            issue.startsWith("manual/auto attenuation") || issue.startsWith("this eq needs") -> "preamp"
        // Max/catalog refusals group the fields into one range reason. Resolve that reason from its band.
        band != null && (!band.freqHz.isFinite() || band.freqHz !in freqMinHz..freqMaxHz) -> "frequency"
        band != null && (!band.gainDb.isFinite() || (!band.type.isPass && band.gainDb !in gainRange(band.type))) -> "gain"
        band != null && !acceptsQ(band.type, band.q, band.freqHz) -> "Q"
        "shelf" in issue || (band?.type in setOf(FilterType.LOW_SHELF, FilterType.HIGH_SHELF) &&
            "non-finite biquad" in issue) -> "shelf gain or Q"
        " hz outside " in issue || issue.startsWith("frequency") -> "frequency"
        " db outside " in issue -> "gain"
        Regex("""\bq\b""").containsMatchIn(issue) && "outside" in issue -> "Q"
        else -> return "INVALID EQ - EDIT BAND"
    }
    return "INVALID EQ - adjust $cause"
}
