package io.github.chronosauros.contour.family.fiio

/** Canonical Latin decompositions with ASCII bases (including Vietnamese).
 * Combining marks fall out of the ASCII filter. Keep the historical Polish L exception. */
internal object FiioSlotNames {
    private val bases = buildMap<Char, String> {
        "ÅÀÁÂÃÄÅàáâãäåĀāĂăĄąǍǎǞǟǠǡǺǻȀȁȂȃȦȧḀḁẚẠạẢảẤấẦầẨẩẪẫẬậẮắẰằẲẳẴẵẶặ".forEach { put(it, "A") }
        "ḂḃḄḅḆḇ".forEach { put(it, "B") }
        "ÇçĆćĈĉĊċČčḈḉ".forEach { put(it, "C") }
        "ĎďḊḋḌḍḎḏḐḑḒḓ".forEach { put(it, "D") }
        "ÈÉÊËèéêëĒēĔĕĖėĘęĚěȄȅȆȇȨȩḔḕḖḗḘḙḚḛḜḝẸẹẺẻẼẽẾếỀềỂểỄễỆệ".forEach { put(it, "E") }
        "Ḟḟ".forEach { put(it, "F") }
        "ĜĝĞğĠġĢģǦǧǴǵḠḡ".forEach { put(it, "G") }
        "ĤĥȞȟḢḣḤḥḦḧḨḩḪḫẖ".forEach { put(it, "H") }
        "ÌÍÎÏìíîïĨĩĪīĬĭĮįİǏǐȈȉȊȋḬḭḮḯỈỉỊị".forEach { put(it, "I") }
        "Ĵĵǰ".forEach { put(it, "J") }
        "KĶķǨǩḰḱḲḳḴḵ".forEach { put(it, "K") }
        "ĹĺĻļĽľŁłḶḷḸḹḺḻḼḽ".forEach { put(it, "L") }
        "ḾḿṀṁṂṃ".forEach { put(it, "M") }
        "ÑñŃńŅņŇňŉǸǹṄṅṆṇṈṉṊṋ".forEach { put(it, "N") }
        "ÒÓÔÕÖòóôõöŌōŎŏŐőƠơǑǒǪǫǬǭȌȍȎȏȪȫȬȭȮȯȰȱṌṍṎṏṐṑṒṓỌọỎỏỐốỒồỔổỖỗỘộỚớỜờỞởỠỡỢợ".forEach { put(it, "O") }
        "ṔṕṖṗ".forEach { put(it, "P") }
        "ŔŕŖŗŘřȐȑȒȓṘṙṚṛṜṝṞṟ".forEach { put(it, "R") }
        "ŚśŜŝŞşŠšȘșṠṡṢṣṤṥṦṧṨṩẛ".forEach { put(it, "S") }
        "ŢţŤťȚțṪṫṬṭṮṯṰṱẗ".forEach { put(it, "T") }
        "ÙÚÛÜùúûüŨũŪūŬŭŮůŰűŲųƯưǓǔǕǖǗǘǙǚǛǜȔȕȖȗṲṳṴṵṶṷṸṹṺṻỤụỦủỨứỪừỬửỮữỰự".forEach { put(it, "U") }
        "ṼṽṾṿ".forEach { put(it, "V") }
        "ŴŵẀẁẂẃẄẅẆẇẈẉẘ".forEach { put(it, "W") }
        "ẊẋẌẍ".forEach { put(it, "X") }
        "ÝýÿŶŷŸȲȳẎẏẙỲỳỴỵỶỷỸỹ".forEach { put(it, "Y") }
        "ŹźŻżŽžẐẑẒẓẔẕ".forEach { put(it, "Z") }
    }

    fun encode(text: String, length: Int): String = buildString {
        for (c in text) append(bases[c] ?: c.uppercase())
    }.filter { it in 'A'..'Z' || it in '0'..'9' }.take(length)

    fun accepts(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            if (c.isHighSurrogate() && i < text.length && text[i].isLowSurrogate()) {
                val cp = 0x10000 + ((c.code - 0xd800) shl 10) + text[i++].code - 0xdc00
                if (cp !in 0x1f000..0x1faff && cp !in 0x10780..0x107ba && cp !in 0x1df00..0x1df2a) return false
            } else if (c.isLetter() && !latin(c.code)) return false
        }
        return true
    }

    private fun latin(cp: Int) = when (cp) {
        in 0x41..0x5a, in 0x61..0x7a, 0xaa, 0xba, in 0xc0..0x2b8, in 0x2e0..0x2e4,
        in 0x1d00..0x1d25, in 0x1d2c..0x1d5c, in 0x1d62..0x1d65, in 0x1d6b..0x1d77,
        in 0x1d79..0x1dbe, in 0x1e00..0x1eff, 0x2071, 0x207f, in 0x2090..0x209c,
        0x212a, 0x212b, 0x2132, 0x214e, in 0x2183..0x2184, in 0x2c60..0x2c7f,
        in 0xa722..0xa787, in 0xa78b..0xa7ff, in 0xab30..0xab5a, in 0xab5c..0xab64,
        in 0xab66..0xab69, in 0xfb00..0xfb06, in 0xff21..0xff3a, in 0xff41..0xff5a -> true
        else -> false
    }
}
