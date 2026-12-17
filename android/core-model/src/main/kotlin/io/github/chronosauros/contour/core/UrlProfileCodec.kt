package io.github.chronosauros.contour.core

import kotlin.math.roundToInt

/** Portable EQ only. An importer assigns fresh library IDs and dates after preview.
 * v1 big endian: version, flags (1 = manual preamp, 2 = Q shelves), optional i16 tenths,
 * u8 UTF-8 byte length, name, u8 count, then 7 bytes per band:
 * type | enabled bit 7, u16 Hz, i16 gain tenths, u16 Q thousandths.
 */
object UrlProfileCodec {
    data class Eq(val name: String, val preampDb: Double?, val shelfForm: ShelfForm, val bands: List<Band>)

    private val types = listOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF,
        FilterType.LOW_PASS, FilterType.HIGH_PASS, FilterType.BAND_PASS, FilterType.ALL_PASS,
        FilterType.NOTCH, FilterType.BAND_STOP)
    private const val PREFIX = "#eq1."
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private const val MAX_BYTES = 6 + 48 * 4 + 7 * LibraryFile.MAX_BANDS

    fun encode(profile: Profile, shelfForm: ShelfForm) =
        encode(Eq(profile.name, profile.preampDb, shelfForm, profile.bands))

    fun encode(eq: Eq): String? = runCatching {
        require(eq.bands.size in 1..LibraryFile.MAX_BANDS)
        val data = ByteArray(MAX_BYTES)
        var pos = 0
        fun byte(n: Int) { data[pos++] = n.toByte() }
        fun word(n: Int) { byte(n shr 8); byte(n) }
        byte(1)
        byte((if (eq.preampDb != null) 1 else 0) + (if (eq.shelfForm == ShelfForm.Q) 2 else 0))
        eq.preampDb?.let { require(it in -30.0..12.0); word((it * 10).roundToInt()) }
        val name = cleanName(eq.name).encodeToByteArray(throwOnInvalidSequence = true)
        byte(name.size)
        name.copyInto(data, pos)
        pos += name.size
        byte(eq.bands.size)
        for (band in eq.bands) {
            validate(band)
            byte(types.indexOf(band.type) or if (band.enabled) 128 else 0)
            word(band.freqHz.roundToInt())
            word((band.gainDb * 10).roundToInt())
            word((band.q * 1000).roundToInt())
        }
        SoundbloomsLinks.profile(PREFIX + base64(data.copyOf(pos)))
    }.getOrNull()

    fun decode(url: String): Eq? = runCatching {
        require(url.length <= 920)
        val fragment = when {
            url.startsWith(SoundbloomsLinks.PROFILE) -> url.removePrefix(SoundbloomsLinks.PROFILE)
            url.startsWith("contour://p") -> url.removePrefix("contour://p")
            else -> url
        }
        require(fragment.startsWith(PREFIX))
        val data = unbase64(fragment.removePrefix(PREFIX))
        var pos = 0
        fun byte(): Int { require(pos < data.size); return data[pos++].toInt() and 255 }
        fun word() = (byte() shl 8) or byte()
        require(byte() == 1)
        val flags = byte()
        require(flags in 0..3)
        val preamp = if (flags and 1 != 0) (word().toShort() / 10.0).also { require(it in -30.0..12.0) } else null
        val len = byte()
        require(len <= 192 && pos + len < data.size)
        val name = data.decodeToString(pos, pos + len, throwOnInvalidSequence = true)
        require(name == cleanName(name))
        pos += len
        val count = byte()
        require(count in 1..LibraryFile.MAX_BANDS && data.size == pos + count * 7)
        val bands = List(count) { i ->
            val tag = byte()
            val type = requireNotNull(types.getOrNull(tag and 127))
            Band("b$i", type, word().toDouble(), word().toShort() / 10.0, word() / 1000.0, tag >= 128)
                .also(::validate)
        }
        Eq(name, preamp, if (flags and 2 != 0) ShelfForm.Q else ShelfForm.SLOPE, bands)
    }.getOrNull()

    private fun validate(band: Band) {
        require(band.type in types && band.freqHz in 1.0..24000.0)
        require(band.gainDb in -60.0..60.0 && band.q in 0.001..60.0)
    }

    private fun cleanName(s: String): String = buildString {
        var count = 0
        for (c in s) {
            if (c.category == CharCategory.CONTROL || c.code in 0x202a..0x202e || c.code in 0x2066..0x2069) continue
            if (!c.isLowSurrogate() && ++count > 48) break
            append(c)
        }
    }

    private fun base64(data: ByteArray) = buildString {
        var bits = 0
        var n = 0
        for (b in data) {
            bits = (bits shl 8) or (b.toInt() and 255)
            n += 8
            while (n >= 6) {
                n -= 6
                append(ALPHABET[(bits ushr n) and 63])
            }
        }
        if (n > 0) append(ALPHABET[(bits shl (6 - n)) and 63])
    }

    private fun unbase64(s: String): ByteArray {
        require(s.length % 4 != 1 && s.length * 6 / 8 <= MAX_BYTES)
        val data = ByteArray(s.length * 6 / 8)
        var pos = 0
        var bits = 0
        var n = 0
        for (c in s) {
            val value = ALPHABET.indexOf(c)
            require(value >= 0)
            bits = (bits shl 6) or value
            n += 6
            if (n >= 8) {
                n -= 8
                data[pos++] = (bits ushr n).toByte()
            }
        }
        require(bits and ((1 shl n) - 1) == 0)
        return data
    }
}
