package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.*
import kotlin.math.*

/** Preserve the wording and ordering consumed by CoreText. Never alter the input bands. */
internal fun DeviceEditorSpec.nativeIssues(
    profile: Profile,
    codec: (Double?) -> List<String>,
    unsafe: (Int, Band) -> String?,
    checkCurveAfterBadRows: Boolean = false,
    curveFailure: () -> List<String> = { emptyList() },
): List<String> {
    fun pregain(db: Double) = "Pregain ${fixed(db, 1)} outside ${fixed(preampMin, 1)}..${fixed(preampMax, 1)} dB"
    if (profile.bands.size > caps.bands) {
        profile.preampDb?.let { if (!preampFits(profile.bands, it)) return listOf(pregain(it)) }
        return listOf("${profile.bands.size} bands; ${caps.name} accepts ${caps.bands}; no truncation")
    }
    val found = mutableListOf<String>()
    profile.bands.forEachIndexed { index, b ->
        if (!b.enabled) return@forEachIndexed
        val row = "Band ${index + 1}: "
        if (b.type !in caps.types) found += row + "type unsupported"
        if (!b.freqHz.isFinite() || b.freqHz !in caps.freqMinHz..caps.freqMaxHz)
            found += row + "freq ${num(b.freqHz)} Hz outside ${num(caps.freqMinHz)}-${num(caps.freqMaxHz)} Hz"
        val gain = caps.gainRange(b.type)
        if (!b.gainDb.isFinite() || (!b.type.isPass && b.gainDb !in gain))
            found += row + "gain ${num(b.gainDb)} dB outside ${num(gain.start)}..${num(gain.endInclusive)} dB"
        if (!acceptsQ(b.type, b.q, b.freqHz)) {
            val scale = if (caps.qScale(b.type) == 1.0) "" else if (b.type.isShelf) "shelf " else "peak "
            val r = caps.qRange(b.type, b.freqHz)
            val at = if (r == caps.qRange(b.type)) "" else " at ${num(b.freqHz)} Hz"
            found += row + scale + "Q ${fixed(b.q, 2)} outside ${fixed(r.start, 2)}-${fixed(r.endInclusive, 2)}$at"
        }
    }
    val gain = if (!hasPreamp) null else runCatching { profile.effectivePreampDb(dsp) }.getOrElse { e ->
        if (found.isNotEmpty() && !checkCurveAfterBadRows) return found
        return curveFailure().ifEmpty { listOf(e.message ?: "Unrepresentable EQ") }
    }
    if (gain != null && !(gain.isFinite() && gain in preampMin..preampMax)) found += pregain(gain)
    if (found.isNotEmpty()) return found
    val issues = codec(gain)
    if (issues.isNotEmpty() || shelfForm != ShelfForm.SLOPE) return issues
    return profile.bands.mapIndexedNotNull { i, b ->
        if (b.enabled && b.type.isShelf && b.q > 1.0) unsafe(i, b) else null
    }
}

private fun num(x: Double) = if (x == round(x) && abs(x) < 1e9) x.toLong().toString() else fixed(x, 1)

internal fun dbText(x: Double, stillRefused: (Double) -> Boolean = { true }): String {
    if (!x.isFinite()) return x.toString()
    val rounded = floor(x * 10000 + 0.5) / 10000.0
    val raw = abs(x) >= 1e9 || !stillRefused(rounded)
    val v = if (raw) x else rounded
    val text = abs(v).toString().uppercase()
    val mantissa = text.substringBefore('E')
    val digits = mantissa.replace(".", "")
    val point = mantissa.substringBefore('.').length + text.substringAfter('E', "0").toInt()
    val plain = when {
        point <= 0 -> "0." + "0".repeat(-point) + digits
        point >= digits.length -> digits.padEnd(point, '0')
        else -> digits.take(point) + "." + digits.drop(point)
    }
    return (if (v < 0) "-" else "") + if ('.' in plain) plain.trimEnd('0').trimEnd('.') else plain
}

internal fun fixed(value: Double, places: Int): String {
    if (!value.isFinite()) return value.toString()
    val sign = if (value.toBits() < 0) "-" else ""
    val text = kotlin.math.abs(value).toString().uppercase()
    val mantissa = text.substringBefore('E')
    val digits = mantissa.replace(".", "")
    val point = mantissa.substringBefore('.').length + text.substringAfter('E', "0").toInt()
    val end = point + places
    val scaled = if (end < 0) "0" else {
        val prefix = digits.take(end).padEnd(end, '0')
        if ((digits.getOrNull(end) ?: '0') < '5') prefix else {
            val head = prefix.trimEnd('9')
            val next = if (head.isEmpty()) "1" else head.dropLast(1) + (head.last() + 1)
            next + "0".repeat(prefix.length - head.length)
        }
    }
    val result = scaled.padStart(places + 1, '0')
    return sign + result.dropLast(places) + "." + result.takeLast(places)
}
