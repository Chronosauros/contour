package io.github.chronosauros.contour.core

import java.security.MessageDigest
import java.util.zip.Inflater
import kotlin.random.Random
import kotlin.test.*

class PortableBinaryTest {
    @Test fun compareToJvmCodecs() {
        val random = Random(157)
        val window = random.nextBytes(32768)
        val samples = listOf(ByteArray(0), ByteArray(1), ByteArray(1024), window + window,
            ByteArray(64000) { (it % 257).toByte() }) +
            listOf(55, 56, 63, 64, 65, 258, 1024, 16384).map { random.nextBytes(it) }
        for (sample in samples) {
            assertEquals(MessageDigest.getInstance("SHA-256").digest(sample).toHexString(), sha256(sample))
            val packed = RawDeflate(sample).encode()
            val inflater = Inflater(true)
            try {
                inflater.setInput(packed + byteArrayOf(0))
                val plain = ByteArray(sample.size + 1)
                val size = inflater.inflate(plain)
                assertTrue(inflater.finished())
                assertContentEquals(sample, plain.copyOf(size))
            } finally { inflater.end() }
        }
    }
}
