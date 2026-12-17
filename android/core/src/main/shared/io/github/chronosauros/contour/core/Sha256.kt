package io.github.chronosauros.contour.core

// SHA-256 (FIPS 180-4) for the existing simplified-profile fingerprint, one message at a time.
internal fun sha256(input: ByteArray): String {
    val state = intArrayOf(0x6a09e667u.toInt(), 0xbb67ae85u.toInt(), 0x3c6ef372u.toInt(), 0xa54ff53au.toInt(), 0x510e527fu.toInt(), 0x9b05688cu.toInt(), 0x1f83d9abu.toInt(), 0x5be0cd19u.toInt())
    val padded = input.copyOf((input.size + 72) / 64 * 64)
    padded[input.size] = 0x80.toByte()
    for (i in 0..7) padded[padded.lastIndex - i] = ((input.size * 8L) ushr (8 * i)).toByte()
    val words = IntArray(64)
    for (block in padded.indices step 64) {
        for (i in 0..15) {
            var value = 0
            for (j in 0..3) value = (value shl 8) or (padded[block + i * 4 + j].toInt() and 255)
            words[i] = value
        }
        for (i in 16..63) {
            val x = words[i - 15]
            val y = words[i - 2]
            val s0 = x.rotateRight(7) xor x.rotateRight(18) xor (x ushr 3)
            val s1 = y.rotateRight(17) xor y.rotateRight(19) xor (y ushr 10)
            words[i] = words[i - 16] + s0 + words[i - 7] + s1
        }
        val v = state.copyOf()
        for (i in words.indices) {
            val a = v[0]
            val e = v[4]
            val sum1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val choose = (e and v[5]) xor (e.inv() and v[6])
            val t1 = v[7] + sum1 + choose + ROUND[i] + words[i]
            val sum0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val majority = (a and v[1]) xor (a and v[2]) xor (v[1] and v[2])
            for (j in 7 downTo 1) v[j] = v[j - 1]
            v[4] += t1
            v[0] = t1 + sum0 + majority
        }
        for (i in state.indices) state[i] += v[i]
    }
    return state.joinToString("") { it.toHexString() }
}

private val ROUND = intArrayOf(
    0x428a2f98u.toInt(), 0x71374491u.toInt(), 0xb5c0fbcfu.toInt(), 0xe9b5dba5u.toInt(),
    0x3956c25bu.toInt(), 0x59f111f1u.toInt(), 0x923f82a4u.toInt(), 0xab1c5ed5u.toInt(),
    0xd807aa98u.toInt(), 0x12835b01u.toInt(), 0x243185beu.toInt(), 0x550c7dc3u.toInt(),
    0x72be5d74u.toInt(), 0x80deb1feu.toInt(), 0x9bdc06a7u.toInt(), 0xc19bf174u.toInt(),
    0xe49b69c1u.toInt(), 0xefbe4786u.toInt(), 0x0fc19dc6u.toInt(), 0x240ca1ccu.toInt(),
    0x2de92c6fu.toInt(), 0x4a7484aau.toInt(), 0x5cb0a9dcu.toInt(), 0x76f988dau.toInt(),
    0x983e5152u.toInt(), 0xa831c66du.toInt(), 0xb00327c8u.toInt(), 0xbf597fc7u.toInt(),
    0xc6e00bf3u.toInt(), 0xd5a79147u.toInt(), 0x06ca6351u.toInt(), 0x14292967u.toInt(),
    0x27b70a85u.toInt(), 0x2e1b2138u.toInt(), 0x4d2c6dfcu.toInt(), 0x53380d13u.toInt(),
    0x650a7354u.toInt(), 0x766a0abbu.toInt(), 0x81c2c92eu.toInt(), 0x92722c85u.toInt(),
    0xa2bfe8a1u.toInt(), 0xa81a664bu.toInt(), 0xc24b8b70u.toInt(), 0xc76c51a3u.toInt(),
    0xd192e819u.toInt(), 0xd6990624u.toInt(), 0xf40e3585u.toInt(), 0x106aa070u.toInt(),
    0x19a4c116u.toInt(), 0x1e376c08u.toInt(), 0x2748774cu.toInt(), 0x34b0bcb5u.toInt(),
    0x391c0cb3u.toInt(), 0x4ed8aa4au.toInt(), 0x5b9cca4fu.toInt(), 0x682e6ff3u.toInt(),
    0x748f82eeu.toInt(), 0x78a5636fu.toInt(), 0x84c87814u.toInt(), 0x8cc70208u.toInt(),
    0x90befffau.toInt(), 0xa4506cebu.toInt(), 0xbef9a3f7u.toInt(), 0xc67178f2u.toInt(),
)
