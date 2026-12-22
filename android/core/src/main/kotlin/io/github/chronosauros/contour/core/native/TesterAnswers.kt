package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.core.Discovery
import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Profile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the tester tells in the report (owner 09.12.2026, "W aplikacji"): the [model] as on the box, the [makerApp] with an EQ, and which of the three tones got quieter in the tone check ([tone]: "500", "1000", "2000" or "none" =
 * no difference). The key `answers` of the report (format v2, before `env`), live on the page contoureq.app/add/ and its API since 09.12.2026: they clean it again, a bad answer never rejects a report. The link goes through the browser before
 * the site sees it, so the app cleans every text with the rules of the site first ([cleanAnswer], the twin of `cleanAnswer` in `docs/shared/webhid-probe.js` and of `validateAnswers` in `docs/api/device-report.js`).
 * A null field is no answer.
 */
@Serializable
data class TesterAnswers(val model: String? = null, val makerApp: String? = null, val tone: String? = null) {
    /** No answer at all. */
    val isEmpty: Boolean get() = model.isNullOrEmpty() && makerApp.isNullOrEmpty() && tone.isNullOrEmpty()

    /** The answers as the site would keep them ([cleanAnswers]): texts cleaned, a tone that is not one of [TONES] dropped; null when nothing is left. */
    fun cleaned(): TesterAnswers? = cleanAnswers(this)

    /** The `answers` key: only the answers that are there, in the site's order (model, makerApp, tone); [cleaned] first. */
    fun toJson(): JsonObject? = cleaned()?.let { a ->
        buildJsonObject {
            a.model?.let { put("model", it) }
            a.makerApp?.let { put("makerApp", it) }
            a.tone?.let { put("tone", it) }
        }
    }

    companion object {
        /** The values of the tone check: the tone that got quieter, or none. */
        val TONES = listOf("500", "1000", "2000", "none")

        /** The longest answer the site keeps. */
        const val ANSWER_MAX = 80

        /** The site cuts the raw text to 1000 characters before cleaning it. */
        private const val RAW_MAX = 1000

        /** `ANSWER_STRIP` of webhid-probe.js: `@`, backticks, `<` and `>`, control characters (not tab, line feed and carriage return: they became spaces before), zero-width and bidi characters. */
        private val STRIP = Regex("[@`<>\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f\\u007f-\\u009f\\u200b-\\u200f\\u2028-\\u202e\\u2066-\\u2069\\ufeff]")

        /** JavaScript's `\s` (the Java one is ASCII only): collapsed to one space. */
        private val SPACE_RUN = Regex("[\\t\\n\\u000b\\u000c\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]+")

        private val LINK_LIKE = Regex("://|www\\.", RegexOption.IGNORE_CASE)

        /** Bound raw field input without cleaning it while typing. A previous cut may already have split a pair. */
        fun truncateAnswer(s: String): String = cut(s, ANSWER_MAX)

        private fun cut(s: String, max: Int): String = s.take(max).dropLastWhile { it.isHighSurrogate() }

        /**
         * One answer, the steps of the site in the site's order: the text cut to 1000 characters; tab, line feed and carriage return become spaces; the stripped characters go ([STRIP]); whitespace is collapsed and trimmed; every
         * space-separated token with `://` or `www.` (any case) goes; cut to [ANSWER_MAX]; trimmed. Null when nothing is left.
         */
        fun cleanAnswer(x: String?): String? {
            if (x == null) return null
            val text = cut(x, RAW_MAX).replace(Regex("[\\t\\n\\r]"), " ").replace(STRIP, "").replace(SPACE_RUN, " ").trim(' ')
            val kept = text.split(' ').filter { it.isNotEmpty() && !LINK_LIKE.containsMatchIn(it) }.joinToString(" ")
            return truncateAnswer(kept).trim(' ').ifEmpty { null }
        }

        /** [a] as the site keeps it: [cleanAnswer] of the two texts, the tone only when it is one of [TONES]; null when nothing is left (empty = absent). */
        fun cleanAnswers(a: TesterAnswers?): TesterAnswers? {
            if (a == null) return null
            val out = TesterAnswers(cleanAnswer(a.model), cleanAnswer(a.makerApp), a.tone?.takeIf { it in TONES })
            return if (out.isEmpty) null else out
        }
    }
}

/**
 * The tone check (owner 09.12.2026): the band the tester sent is 1000 Hz, -12 dB, Q 3 (PEAK), alone on the DAC; the three tones 500, 1000 and 2000 Hz are played through the DAC and the one that got clearly quieter shows the filter is
 * really there. The question only makes sense when that band is what the DAC held after the send, so it is asked only then: read on the read-back TestWatch keeps ([ReplugWatch.reference], a [Profile] as JSON).
 */
object ToneCheck {
    const val FREQ_HZ = 1000.0
    const val GAIN_DB = -12.0
    const val Q = 3.0

    /**
     * The tolerances of the read-back: the frequency +-3 %, the Q +-0.15 (the DACs round their registers), the gain from -12.6 dB up to -9.4 dB: -12 dB as sent, or the floor of a DAC whose
     * gain stops above it (the Protocol Micro clamps the band to -10 dB on import: on the Pixel, 09.12.2026, the tone section did not show; the owner: -10 or -12 dB makes no difference to the ear).
     */
    private const val FREQ_TOLERANCE = 0.03
    private const val GAIN_LOW_DB = -12.6
    private const val GAIN_HIGH_DB = -9.4
    private const val Q_TOLERANCE = 0.15

    /** True when the tone-check band is the only enabled band apart from fixed-count padding. The preamp does not count. */
    fun isToneBand(bands: List<Band>): Boolean {
        val on = bands.filter { it.enabled }
        val b = on.firstOrNull() ?: return false
        // Tiny read-backs keep FiioCodec.padToDeviceCount's enabled tail, including the one-hundredth Q drift.
        if (on.size > 1) {
            if (on.size != Discovery.bands("snowsky-tiny-a")) return false
            if (on.drop(1).any { it.type != FilterType.PEAK || it.freqHz != 100.0 || it.gainDb != 0.0 || it.q !in 0.99..1.01 }) return false
        }
        return b.type == FilterType.PEAK &&
            kotlin.math.abs(b.freqHz - FREQ_HZ) <= FREQ_HZ * FREQ_TOLERANCE + 1e-9 &&
            b.gainDb >= GAIN_LOW_DB - 1e-9 && b.gainDb <= GAIN_HIGH_DB + 1e-9 &&
            kotlin.math.abs(b.q - Q) <= Q_TOLERANCE + 1e-9
    }

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /** [isToneBand] of the profile text [reference] ([ReplugWatch.reference]); false when there is none or it is not a profile. */
    fun isToneReference(reference: String?): Boolean {
        if (reference.isNullOrBlank()) return false
        val p = runCatching { json.decodeFromString(Profile.serializer(), reference) }.getOrNull() ?: return false
        return isToneBand(p.bands)
    }

    /** The profile text the review hook (`--es testsheet kept-tone`) keeps as the read-back: the tone-check band alone. */
    fun referenceText(): String = json.encodeToString(Profile.serializer(), Profile("sent", "sent", bands = listOf(Band("b0", FilterType.PEAK, FREQ_HZ, GAIN_DB, Q)), preampDb = 0.0, createdAt = 0, updatedAt = 0))
}

/**
 * The five steps the TEST DAC page lists after ADD TO CONTOUR (owner 09.12.2026): READ THE EQ, TEST EQ, SEND A PROFILE WITH HOLD TO SEND, UNPLUG AND PLUG BACK IN, SEND THE REPORT. [done] is one flag per step, [current] the first step
 * that is not done (null = all done).
 */
class TestSteps(val done: List<Boolean>) {
    val current: Int? get() = done.indexOfFirst { !it }.takeIf { it >= 0 }

    companion object {
        const val COUNT = 5

        /**
         * READ THE EQ and TEST EQ are done for every added DAC (it was added after both). [sent] = a verified send was kept (the record's send state is saved, or a reference is kept) or a verdict exists; [verdict] = the unplug
         * test gave its answer; [reported] = a REPORT opened the page after the verdict.
         */
        fun of(sent: Boolean, verdict: Boolean, reported: Boolean): TestSteps = TestSteps(listOf(true, true, sent || verdict, verdict, verdict && reported))
    }
}
