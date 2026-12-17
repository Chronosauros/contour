package io.github.chronosauros.contour.core

import kotlin.math.abs

/** Render shortest round-trip digits with an explicit decimal point position on both targets. */
object Decimal {
    fun plain(x: Double, min: Int, max: Int = Int.MAX_VALUE): String {
        require(x.isFinite() && min in 0..max)
        val raw = abs(x).toString().lowercase()
        val mantissa = raw.substringBefore('e')
        val digits = mantissa.replace(".", "")
        val point = mantissa.substringBefore('.').length + raw.substringAfter('e', "0").toInt()
        var whole = if (point <= 0) "0" else digits.padEnd(point, '0').take(point)
        var fraction = "0".repeat((-point).coerceAtLeast(0)) + digits.drop(point.coerceAtLeast(0))
        if (fraction.length > max) {
            // HALF_UP on decimal digits, without multiplying a binary half tie.
            if (fraction[max] >= '5') {
                val kept = whole + fraction.take(max)
                val carry = kept.indexOfLast { it != '9' }
                val rounded = if (carry < 0) "1" + "0".repeat(kept.length)
                    else kept.take(carry) + (kept[carry] + 1) + "0".repeat(kept.lastIndex - carry)
                whole = rounded.dropLast(max)
                fraction = rounded.takeLast(max)
            } else fraction = fraction.take(max)
        }
        fraction = fraction.trimEnd('0').padEnd(min, '0')
        val sign = if (x < 0 && (whole != "0" || fraction.any { it != '0' })) "-" else ""
        return sign + whole + if (fraction.isEmpty()) "" else ".$fraction"
    }

    fun fixed(x: Double, places: Int): String {
        if (!x.isFinite()) return x.toString()
        val sign = if (x.toBits() < 0) "-" else ""
        return sign + plain(abs(x), places, places)
    }

    /** Preserve the JVM spelling already hashed in simplified-send records, including signed zero. */
    fun key(x: Double): String {
        if (!x.isFinite()) return x.toString()
        if (x == 0.0) return fixed(x, 1)
        if (abs(x) >= 0.001 && abs(x) < 1e7) return plain(x, 1)
        val value = plain(abs(x), 0)
        val digits = value.replace(".", "")
        val start = digits.indexOfFirst { it != '0' }
        val exponent = value.substringBefore('.').length - start - 1
        val tail = digits.drop(start + 1).trimEnd('0').ifEmpty { "0" }
        return (if (x < 0) "-" else "") + "${digits[start]}.${tail}E$exponent"
    }
}
