package io.github.chronosauros.contour.family.fosi

internal fun u(p: ByteArray, i: Int) = p[i].toInt() and 255

// Signed gain and raw IEEE 754 words share the same little-endian layout.
internal fun int32(p: ByteArray, i: Int) =
    u(p, i) or (u(p, i + 1) shl 8) or (u(p, i + 2) shl 16) or (u(p, i + 3) shl 24)

internal fun ByteArray.putInt(i: Int, value: Int) {
    for (n in 0..3) this[i + n] = (value ushr (8 * n)).toByte()
}

/** Locale-independent, decimal half-up rendering for refusal messages only. */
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
