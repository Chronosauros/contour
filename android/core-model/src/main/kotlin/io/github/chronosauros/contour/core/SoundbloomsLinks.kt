package io.github.chronosauros.contour.core

object SoundbloomsLinks {
    const val HOME = "https://soundblooms.com"
    const val DACS = "$HOME/dacs/"
    const val CONTOUR = "$HOME/contour"
    const val PROFILE = "$CONTOUR/p"

    fun dac(slug: String, ref: String = "") = withRef(DACS + slug, ref)

    fun profile(fragment: String) = "$PROFILE#" + fragment.removePrefix("#")

    fun withRef(url: String, ref: String): String {
        if (ref.isEmpty()) return url
        val base = url.substringBefore('#')
        val separator = if ('?' in base) '&' else '?'
        val value = buildString {
            for (byte in ref.encodeToByteArray()) {
                val c = (byte.toInt() and 255).toChar()
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-_.~") append(c)
                else append('%').append(byte.toHexString(HexFormat.UpperCase))
            }
        }
        return "$base${separator}ref=$value" + url.drop(base.length)
    }
}
