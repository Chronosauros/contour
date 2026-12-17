package io.github.chronosauros.contour.core.oracle

/** Hex includes the HID report ID (or the entire GAIA frame). No padding is stripped. */
internal data class Tx(val hex: String, val delayAfterMs: Long = 0) {
    constructor(bytes: ByteArray, delayAfterMs: Long = 0) : this(bytes.toHexString(), delayAfterMs)
    constructor(reportId: Int, payload: ByteArray, delayAfterMs: Long = 0) :
        this(byteArrayOf(reportId.toByte()) + payload, delayAfterMs)

    init {
        require(hex.isNotEmpty() && delayAfterMs >= 0)
    }
}

internal data class Operation(val name: String, val frames: List<Tx>, val issues: List<String> = emptyList()) {
    init {
        require(frames.isEmpty() != issues.isEmpty()) { "$name needs either TX frames or a refusal" }
    }

    fun render(): String = buildString {
        val status = if (issues.isEmpty()) "READY" else "REJECTED"
        appendLine("[$name] $status issues=$issues")
        frames.forEachIndexed { index, tx ->
            appendLine("${index.toString().padStart(2, '0')}: ${tx.hex} +${tx.delayAfterMs}")
        }
    }
}

internal sealed interface Comparison
internal data object Match : Comparison
internal data class Mismatch(
    val deviceId: String,
    val operation: String,
    val frameIndex: Int,
    val expected: String,
    val actual: String,
    val detail: String,
) : Comparison {
    override fun toString() = "FAIL $deviceId/$operation frame $frameIndex: expected $expected actual $actual ($detail)"
}

/** Compare the complete lock, including order, metadata, whitespace and final LF. Only parse on failure. */
internal object FrameOracle {
    fun compare(device: String, expected: String, actual: String): Comparison =
        differences(device, expected, actual).firstOrNull() ?: Match

    private val frame = Regex("""(\d+): ([0-9a-f]+) \+(\d+)""")

    fun differences(device: String, expected: String, actual: String): List<Mismatch> {
        if (expected == actual) return emptyList()
        if (device == "identity") return rows(expected, actual)
        val left = expected.removeSuffix("\n").split("\n[")
        val right = actual.removeSuffix("\n").split("\n[")
        return buildList {
            if (expected.endsWith('\n') != actual.endsWith('\n')) {
                add(Mismatch(device, "metadata", 0, expected.endsWith('\n').toString(), actual.endsWith('\n').toString(), "final LF"))
            }
            for (i in 0 until maxOf(left.size, right.size)) {
                if (left.getOrNull(i) == right.getOrNull(i)) continue
                val a = left.getOrNull(i)?.split('\n').orEmpty()
                val b = right.getOrNull(i)?.split('\n').orEmpty()
                val op = if (i == 0) "metadata" else (a.firstOrNull() ?: b.first()).substringBefore(']')
                if (a.firstOrNull() != b.firstOrNull()) {
                    add(Mismatch(device, op, 0, a.firstOrNull() ?: "missing", b.firstOrNull() ?: "missing",
                        "operation, status or issues"))
                }
                val na = a.count { frame.matches(it) }
                val nb = b.count { frame.matches(it) }
                for (j in 1 until maxOf(a.size, b.size)) {
                    val x = a.getOrNull(j)
                    val y = b.getOrNull(j)
                    if (x == y) continue
                    val f = x?.let(frame::matchEntire)?.groupValues
                    val g = y?.let(frame::matchEntire)?.groupValues
                    val detail = when {
                        na != nb && (f == null || g == null) -> "frame count $na -> $nb"
                        f == null || g == null -> "lock format or metadata"
                        f[1] != g[1] -> "index ${f[1]} -> ${g[1]}"
                        f[2].length != g[2].length -> "length ${f[2].length / 2} -> ${g[2].length / 2} bytes"
                        f[2] != g[2] -> "byte ${f[2].indices.first { f[2][it] != g[2][it] } / 2}"
                        else -> "delayAfterMs ${f[3]} -> ${g[3]}"
                    }
                    add(Mismatch(device, op, j - 1, f?.get(2) ?: x.orMissing(), g?.get(2) ?: y.orMissing(), detail))
                }
            }
        }
    }

    private fun String?.orMissing() = if (isNullOrEmpty()) "missing" else this

    private fun rows(expected: String, actual: String): List<Mismatch> {
        val a = expected.split('\n')
        val b = actual.split('\n')
        return (0 until maxOf(a.size, b.size)).mapNotNull { i ->
            val x = a.getOrNull(i)
            val y = b.getOrNull(i)
            if (x == y) null else Mismatch((x ?: y).orMissing().substringBefore('\t'), "identity", i,
                x.orMissing(), y.orMissing(), "row")
        }
    }
}
