package io.github.chronosauros.contour.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** Keep these entries in library order and replace an entry when its fields change. */
@Serializable
class SearchProfile(val id: String, val name: String, val subtitle: String = "", val archived: Boolean = false) {
    @Transient internal val title = SearchField(name)
    @Transient internal val headphones = SearchField(subtitle)
}

/** Original UTF-16 offsets, end exclusive. */
@Serializable
data class SearchRange(val start: Int, val end: Int)

@Serializable
data class ProfileHit(
    val id: String,
    val rank: Int,
    val nameRanges: List<SearchRange>,
    val subtitleRanges: List<SearchRange>,
)

@Serializable
data class ProfileMatches(val active: List<ProfileHit>, val archived: List<ProfileHit>)

/** Null means no filter. Empty result lists mean the query matched nothing. */
fun searchProfiles(query: String, profiles: List<SearchProfile>): ProfileMatches? {
    val tokens = buildString {
        query.forEach { ch -> ch.folded().forEach { append(if (it.isWordChar()) it else ' ') } }
    }.split(' ').filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return null

    val prefix = tokens.joinToString("")
    val active = mutableListOf<ProfileHit>()
    val archived = mutableListOf<ProfileHit>()
    for (profile in profiles) {
        val hit = profile.match(tokens, prefix) ?: continue
        if (profile.archived) archived.add(hit) else active.add(hit)
    }
    return ProfileMatches(active.sortedBy { it.rank }, archived.sortedBy { it.rank })
}

private fun SearchProfile.match(tokens: List<String>, prefix: String): ProfileHit? {
    val names = mutableListOf<SearchRange>()
    val subtitles = mutableListOf<SearchRange>()
    var allAtStart = true
    for (token in tokens) {
        val a = title.find(token)
        val b = headphones.find(token)
        if (a < 0 && b < 0) return null
        if (a >= 0) {
            names.add(title.range(a, token.length))
            if (!title.wordStart[a]) allAtStart = false
        }
        if (b >= 0) subtitles.add(headphones.range(b, token.length))
    }
    val rank = when {
        names.size < tokens.size -> 3
        title.compact.startsWith(prefix) -> 0
        allAtStart -> 1
        else -> 2
    }
    return ProfileHit(id, rank, names.merged(), subtitles.merged())
}

private fun List<SearchRange>.merged(): List<SearchRange> {
    if (size < 2) return this
    val result = mutableListOf<SearchRange>()
    for (range in sortedBy { it.start }) {
        val last = result.lastOrNull()
        if (last != null && range.start < last.end) {
            result[result.lastIndex] = SearchRange(last.start, maxOf(last.end, range.end))
        } else result.add(range)
    }
    return result
}

internal class SearchField(private val text: String) {
    private val source = mutableListOf<Int>()
    val wordStart = mutableListOf<Boolean>()
    val compact = buildString {
        var previousDigit: Boolean? = null
        text.forEachIndexed { index, ch ->
            for (c in ch.folded()) {
                if (!c.isWordChar()) {
                    previousDigit = null
                    continue
                }
                val digit = if (c.isLetterOrDigit()) c.isDigit() else previousDigit ?: false
                wordStart.add(previousDigit != digit)
                previousDigit = digit
                source.add(index)
                append(c)
            }
        }
    }

    fun find(token: String): Int {
        val first = compact.indexOf(token)
        var at = first
        while (at >= 0) {
            if (wordStart[at]) return at
            at = compact.indexOf(token, at + 1)
        }
        return first
    }

    fun range(at: Int, length: Int): SearchRange {
        var end = source[at + length - 1] + 1
        while (end < text.length && text[end].isCombiningAccent()) end++
        return SearchRange(source[at], end)
    }
}

private fun Char.isWordChar() = isLetterOrDigit() || when (category) {
    CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK -> true
    else -> false
}

private fun Char.isCombiningAccent() = this in '\u0300'..'\u036f'

// ASCII-only NFKD after stripping marks in Latin U+00C0–024F and U+1E00–1EFF, plus explicit folds.
private fun Char.folded(): String {
    if (isCombiningAccent()) return ""
    val c = if (this in '！'..'～') this - 0xfee0 else this
    return when (c) {
        'À', 'Á', 'Â', 'Ã', 'Ä', 'Å', 'à', 'á', 'â', 'ã', 'ä', 'å', 'Ā', 'ā',
        'Ă', 'ă', 'Ą', 'ą', 'Ǎ', 'ǎ', 'Ǟ', 'ǟ', 'Ǡ', 'ǡ', 'Ǻ', 'ǻ', 'Ȁ', 'ȁ',
        'Ȃ', 'ȃ', 'Ȧ', 'ȧ', 'Ḁ', 'ḁ', 'Ạ', 'ạ', 'Ả', 'ả', 'Ấ', 'ấ', 'Ầ', 'ầ',
        'Ẩ', 'ẩ', 'Ẫ', 'ẫ', 'Ậ', 'ậ', 'Ắ', 'ắ', 'Ằ', 'ằ', 'Ẳ', 'ẳ', 'Ẵ', 'ẵ',
        'Ặ', 'ặ' -> "a"
        'Æ', 'æ' -> "ae"
        'Ḃ', 'ḃ', 'Ḅ', 'ḅ', 'Ḇ', 'ḇ' -> "b"
        'Ç', 'ç', 'Ć', 'ć', 'Ĉ', 'ĉ', 'Ċ', 'ċ', 'Č', 'č', 'Ḉ', 'ḉ' -> "c"
        'Ð', 'ð', 'Ď', 'ď', 'Đ', 'đ', 'Ḋ', 'ḋ', 'Ḍ', 'ḍ', 'Ḏ', 'ḏ', 'Ḑ', 'ḑ',
        'Ḓ', 'ḓ' -> "d"
        'Ǆ', 'ǅ', 'ǆ', 'Ǳ', 'ǲ', 'ǳ' -> "dz"
        'È', 'É', 'Ê', 'Ë', 'è', 'é', 'ê', 'ë', 'Ē', 'ē', 'Ĕ', 'ĕ', 'Ė', 'ė',
        'Ę', 'ę', 'Ě', 'ě', 'Ȅ', 'ȅ', 'Ȇ', 'ȇ', 'Ȩ', 'ȩ', 'Ḕ', 'ḕ', 'Ḗ', 'ḗ',
        'Ḙ', 'ḙ', 'Ḛ', 'ḛ', 'Ḝ', 'ḝ', 'Ẹ', 'ẹ', 'Ẻ', 'ẻ', 'Ẽ', 'ẽ', 'Ế', 'ế',
        'Ề', 'ề', 'Ể', 'ể', 'Ễ', 'ễ', 'Ệ', 'ệ' -> "e"
        'Ḟ', 'ḟ' -> "f"
        'Ĝ', 'ĝ', 'Ğ', 'ğ', 'Ġ', 'ġ', 'Ģ', 'ģ', 'Ǧ', 'ǧ', 'Ǵ', 'ǵ', 'Ḡ', 'ḡ' -> "g"
        'Ĥ', 'ĥ', 'Ħ', 'ħ', 'Ȟ', 'ȟ', 'Ḣ', 'ḣ', 'Ḥ', 'ḥ', 'Ḧ', 'ḧ', 'Ḩ', 'ḩ',
        'Ḫ', 'ḫ', 'ẖ' -> "h"
        'Ì', 'Í', 'Î', 'Ï', 'ì', 'í', 'î', 'ï', 'Ĩ', 'ĩ', 'Ī', 'ī', 'Ĭ', 'ĭ',
        'Į', 'į', 'İ', 'ı', 'Ǐ', 'ǐ', 'Ȉ', 'ȉ', 'Ȋ', 'ȋ', 'Ḭ', 'ḭ', 'Ḯ', 'ḯ',
        'Ỉ', 'ỉ', 'Ị', 'ị' -> "i"
        'Ĳ', 'ĳ' -> "ij"
        'Ĵ', 'ĵ', 'ǰ' -> "j"
        'Ķ', 'ķ', 'Ǩ', 'ǩ', 'Ḱ', 'ḱ', 'Ḳ', 'ḳ', 'Ḵ', 'ḵ' -> "k"
        'Ĺ', 'ĺ', 'Ļ', 'ļ', 'Ľ', 'ľ', 'Ł', 'ł', 'Ḷ', 'ḷ', 'Ḹ', 'ḹ', 'Ḻ', 'ḻ',
        'Ḽ', 'ḽ' -> "l"
        'Ǉ', 'ǈ', 'ǉ' -> "lj"
        'Ḿ', 'ḿ', 'Ṁ', 'ṁ', 'Ṃ', 'ṃ' -> "m"
        'Ñ', 'ñ', 'Ń', 'ń', 'Ņ', 'ņ', 'Ň', 'ň', 'Ǹ', 'ǹ', 'Ṅ', 'ṅ', 'Ṇ', 'ṇ',
        'Ṉ', 'ṉ', 'Ṋ', 'ṋ' -> "n"
        'Ǌ', 'ǋ', 'ǌ' -> "nj"
        'Ò', 'Ó', 'Ô', 'Õ', 'Ö', 'Ø', 'ò', 'ó', 'ô', 'õ', 'ö', 'ø', 'Ō', 'ō',
        'Ŏ', 'ŏ', 'Ő', 'ő', 'Ơ', 'ơ', 'Ǒ', 'ǒ', 'Ǫ', 'ǫ', 'Ǭ', 'ǭ', 'Ȍ', 'ȍ',
        'Ȏ', 'ȏ', 'Ȫ', 'ȫ', 'Ȭ', 'ȭ', 'Ȯ', 'ȯ', 'Ȱ', 'ȱ', 'Ṍ', 'ṍ', 'Ṏ', 'ṏ',
        'Ṑ', 'ṑ', 'Ṓ', 'ṓ', 'Ọ', 'ọ', 'Ỏ', 'ỏ', 'Ố', 'ố', 'Ồ', 'ồ', 'Ổ', 'ổ',
        'Ỗ', 'ỗ', 'Ộ', 'ộ', 'Ớ', 'ớ', 'Ờ', 'ờ', 'Ở', 'ở', 'Ỡ', 'ỡ', 'Ợ', 'ợ' -> "o"
        'Œ', 'œ' -> "oe"
        'Ṕ', 'ṕ', 'Ṗ', 'ṗ' -> "p"
        'Ŕ', 'ŕ', 'Ŗ', 'ŗ', 'Ř', 'ř', 'Ȑ', 'ȑ', 'Ȓ', 'ȓ', 'Ṙ', 'ṙ', 'Ṛ', 'ṛ',
        'Ṝ', 'ṝ', 'Ṟ', 'ṟ' -> "r"
        'Ś', 'ś', 'Ŝ', 'ŝ', 'Ş', 'ş', 'Š', 'š', 'ſ', 'Ș', 'ș', 'Ṡ', 'ṡ', 'Ṣ',
        'ṣ', 'Ṥ', 'ṥ', 'Ṧ', 'ṧ', 'Ṩ', 'ṩ', 'ẛ' -> "s"
        'ß', 'ẞ' -> "ss"
        'Ţ', 'ţ', 'Ť', 'ť', 'Ț', 'ț', 'Ṫ', 'ṫ', 'Ṭ', 'ṭ', 'Ṯ', 'ṯ', 'Ṱ', 'ṱ',
        'ẗ' -> "t"
        'Þ', 'þ' -> "th"
        'Ù', 'Ú', 'Û', 'Ü', 'ù', 'ú', 'û', 'ü', 'Ũ', 'ũ', 'Ū', 'ū', 'Ŭ', 'ŭ',
        'Ů', 'ů', 'Ű', 'ű', 'Ų', 'ų', 'Ư', 'ư', 'Ǔ', 'ǔ', 'Ǖ', 'ǖ', 'Ǘ', 'ǘ',
        'Ǚ', 'ǚ', 'Ǜ', 'ǜ', 'Ȕ', 'ȕ', 'Ȗ', 'ȗ', 'Ṳ', 'ṳ', 'Ṵ', 'ṵ', 'Ṷ', 'ṷ',
        'Ṹ', 'ṹ', 'Ṻ', 'ṻ', 'Ụ', 'ụ', 'Ủ', 'ủ', 'Ứ', 'ứ', 'Ừ', 'ừ', 'Ử', 'ử',
        'Ữ', 'ữ', 'Ự', 'ự' -> "u"
        'Ṽ', 'ṽ', 'Ṿ', 'ṿ' -> "v"
        'Ŵ', 'ŵ', 'Ẁ', 'ẁ', 'Ẃ', 'ẃ', 'Ẅ', 'ẅ', 'Ẇ', 'ẇ', 'Ẉ', 'ẉ', 'ẘ' -> "w"
        'Ẋ', 'ẋ', 'Ẍ', 'ẍ' -> "x"
        'Ý', 'ý', 'ÿ', 'Ŷ', 'ŷ', 'Ÿ', 'Ȳ', 'ȳ', 'Ẏ', 'ẏ', 'ẙ', 'Ỳ', 'ỳ', 'Ỵ',
        'ỵ', 'Ỷ', 'ỷ', 'Ỹ', 'ỹ' -> "y"
        'Ź', 'ź', 'Ż', 'ż', 'Ž', 'ž', 'Ẑ', 'ẑ', 'Ẓ', 'ẓ', 'Ẕ', 'ẕ' -> "z"
        else -> c.lowercase()
    }
}
