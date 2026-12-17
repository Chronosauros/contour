package io.github.chronosauros.contour.core

/** RFC 1951, one final block with fixed codes. Only used for bounded /add JSON links. */
internal class RawDeflate(private val data: ByteArray) {
    private val output = ByteArray(data.size * 2 + 16)
    private var bit = 0

    private fun bits(value: Int, count: Int) {
        repeat(count) { i ->
            if ((value ushr i) and 1 != 0) {
                val pos = bit ushr 3
                output[pos] = (output[pos].toInt() or (1 shl (bit and 7))).toByte()
            }
            bit++
        }
    }

    // Huffman codes go out most significant bit first, extra fields least significant first.
    private fun code(value: Int, size: Int) {
        for (i in size - 1 downTo 0) bits(value ushr i, 1)
    }

    private fun symbol(n: Int) = when {
        n < 144 -> code(n + 48, 8)
        n < 256 -> code(n - 144 + 400, 9)
        n < 280 -> code(n - 256, 7)
        else -> code(n - 280 + 192, 8)
    }

    private fun match(length: Int, distance: Int) {
        val l = lengths.indexOfLast { it <= length }
        symbol(257 + l)
        if (l < 28) bits(length - lengths[l], (l / 4 - 1).coerceAtLeast(0))
        val d = distances.indexOfLast { it <= distance }
        code(d, 5)
        bits(distance - distances[d], (d / 2 - 1).coerceAtLeast(0))
    }

    fun encode(): ByteArray {
        bits(3, 3)
        val head = IntArray(16384) { -1 }
        val previous = IntArray(data.size)
        fun insert(i: Int): Int {
            if (i + 2 >= data.size) return -1
            val h = ((data[i] * 257 + data[i + 1]) * 31 + data[i + 2]) and head.lastIndex
            previous[i] = head[h]
            head[h] = i
            return previous[i]
        }

        var i = 0
        while (i < data.size) {
            var candidate = insert(i)
            val limit = minOf(data.size - i, 258)
            var remaining = 128
            var best = 2
            var distance = 0
            while (candidate >= 0 && i - candidate <= 32768 && remaining-- > 0) {
                var n = 0
                while (n < limit && data[i + n] == data[candidate + n]) n++
                if (n > best) {
                    best = n
                    distance = i - candidate
                    if (best == limit) break
                }
                candidate = previous[candidate]
            }
            if (best < 3) symbol(data[i++].toInt() and 255)
            else {
                match(best, distance)
                for (j in 1 until best) insert(i + j)
                i += best
            }
        }
        symbol(256)
        return output.copyOf((bit + 7) / 8)
    }

    private companion object {
        val lengths = intArrayOf(3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258)
        val distances = intArrayOf(1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,
            1025,1537,2049,3073,4097,6145,8193,12289,16385,24577)
    }
}
