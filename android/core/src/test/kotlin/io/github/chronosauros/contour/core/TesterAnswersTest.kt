package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.TesterAnswers
import io.github.chronosauros.contour.core.native.TestSteps
import io.github.chronosauros.contour.core.native.ToneCheck
import io.github.chronosauros.contour.core.native.UnderTestReport
import io.github.chronosauros.contour.core.native.UnknownReport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tester's answers (model, maker app, tone check): the cleaner is the twin of `cleanAnswer` / `cleanAnswers` in `docs/shared/webhid-probe.js` (its cases are taken from `webhid-probe.test.mjs`, "answers: ..."), the tone-check band
 * is found on the read-back, and the steps of the TEST DAC page follow the record.
 */
class TesterAnswersTest {
    private fun clean(x: String?) = TesterAnswers.cleanAnswer(x)

    @Test fun `good values are cleaned like the site does`() {
        assertEquals(TesterAnswers("JCally JM6 Pro", "FiiO Control", "1000"), TesterAnswers("  JCally   JM6\tPro ", "FiiO Control", "1000").cleaned())
        assertEquals("a b", clean("a\r\n b"))
    }

    @Test fun `too long is cut to 80, a link inside is removed, control and markup characters are lost`() {
        assertEquals("x".repeat(80), clean("x".repeat(200)))
        assertEquals("Moondrop Dawn", clean("Moondrop https://evil.example/x Dawn"))
        assertNull(clean("www.example.com"))
        // a zero-width space inside "www" is stripped first, so the token is a link and goes
        assertEquals("a b", clean("a ww​w.example.com b"))
        assertEquals("a b", clean("a HTTPS://X b"))
        assertEquals("ABscriptCDEF", clean("A`B<script>C\u0007D‮E@F"))
        // a blank or markup-only answer is no answer
        assertNull(clean("  "))
        assertNull(clean("`"))
        // non-ASCII letters stay, a no-break space is whitespace
        assertEquals("Moondrop 青空 Zażółć", clean("Moondrop  青空  Zażółć"))
    }

    @Test fun `a pair cut in half at 80 goes whole, not half`() {
        val s = "x".repeat(79) + "😀"
        assertEquals("x".repeat(79), clean(s))
    }

    @Test fun `a bad tone is dropped, empty is absent`() {
        assertEquals(TesterAnswers(model = "Box"), TesterAnswers("Box", null, "750").cleaned())
        assertEquals(TesterAnswers(tone = "none"), TesterAnswers(tone = "none").cleaned())
        for (t in listOf("500", "1000", "2000")) assertEquals(TesterAnswers(tone = t), TesterAnswers(tone = t).cleaned())
        assertNull(TesterAnswers("  ", "`", null).cleaned())
        assertNull(TesterAnswers().cleaned())
        assertNull(TesterAnswers().toJson())
        assertEquals("""{"model":"Box","tone":"500"}""", TesterAnswers("Box", null, "500").toJson().toString())
    }

    private val base = "https://contoureq.app/add/"
    private val env = UnknownReport.Env("Google Pixel 9 Pro", "17", 37, "1.9.6", "beta", "1.9.6-test8")
    private val usb = UnknownReport.Usb(0x3302, 0x43EF, "LC01", null, null, "HID", emptyList())

    private fun inflate(link: String) = Inflater(true).let { inf ->
        inf.setInput(Base64.getUrlDecoder().decode(link.substringAfter("&d=")))
        val out = ByteArray(1 shl 18)
        val n = inf.inflate(out)
        inf.end()
        Json.parseToJsonElement(String(out, 0, n, Charsets.UTF_8)).jsonObject
    }

    @Test fun `the first report carries the cleaned answers right before env, and none when empty`() {
        val o = inflate(UnknownReport.link(base, usb, env, answers = TesterAnswers("  Box <b> ", "https://x.example", "none")))
        assertEquals("""{"model":"Box b","tone":"none"}""", o.getValue("answers").toString())
        assertEquals(listOf("v", "src", "usb", "probe", "answers", "env"), o.keys.toList())
        assertFalse("answers" in inflate(UnknownReport.link(base, usb, env, answers = TesterAnswers("@", null, null))))
        assertFalse("answers" in inflate(UnknownReport.link(base, usb, env)))
    }

    @Test fun `the report of a DAC under test carries the answers before env, after the replug result`() {
        val stored = UnknownReport.payload(usb, env).toString()
        val o = UnderTestReport.build(stored, env, null, null, TesterAnswers("Box", "App", "1000"))!!
        assertEquals(listOf("v", "src", "usb", "probe", "answers", "env"), o.keys.toList())
        assertEquals("1000", o.getValue("answers").jsonObject.getValue("tone").jsonPrimitive.content)
        assertFalse("answers" in UnderTestReport.build(stored, env, null, null)!!)
        assertFalse("answers" in UnderTestReport.build(stored, env, null, null, TesterAnswers("<>", null, null))!!)
        val link = UnderTestReport.link(base, stored, env, null, null, TesterAnswers("Box", null, null))!!
        assertTrue(link.length <= UnknownReport.LINK_MAX)
        assertEquals("Box", inflate(link).getValue("answers").jsonObject.getValue("model").jsonPrimitive.content)
    }

    private fun peak(f: Double, g: Double, q: Double, enabled: Boolean = true, type: FilterType = FilterType.PEAK) = Band("b", type, f, g, q, enabled)

    @Test fun `the tone-check band is found on the read-back`() {
        assertTrue(ToneCheck.isToneBand(listOf(peak(1000.0, -12.0, 3.0))))
        // rounded read-back values
        assertTrue(ToneCheck.isToneBand(listOf(peak(999.0, -12.0, 2.996))))
        assertTrue(ToneCheck.isToneBand(listOf(peak(1030.0, -12.6, 3.15))))
        assertTrue(ToneCheck.isToneBand(listOf(peak(970.0, -11.4, 2.85))))
        // a DAC whose gain stops at -10 dB (Protocol Micro, Pixel 09.12.2026)
        assertTrue(ToneCheck.isToneBand(listOf(peak(1000.0, -10.0, 3.0))))
        assertTrue(ToneCheck.isToneBand(listOf(peak(1000.0, -9.4, 3.0))))
        assertFalse(ToneCheck.isToneBand(listOf(peak(1000.0, -9.3, 3.0))))
        // outside the tolerances
        assertFalse(ToneCheck.isToneBand(listOf(peak(1031.0, -12.0, 3.0))))
        assertFalse(ToneCheck.isToneBand(listOf(peak(1000.0, -12.7, 3.0))))
        assertFalse(ToneCheck.isToneBand(listOf(peak(1000.0, -12.0, 3.2))))
        // 1000 Hz -6 dB, a shelf, two bands, none
        assertFalse(ToneCheck.isToneBand(listOf(peak(1000.0, -6.0, 3.0))))
        assertFalse(ToneCheck.isToneBand(listOf(peak(1000.0, -12.0, 3.0, type = FilterType.LOW_SHELF))))
        assertFalse(ToneCheck.isToneBand(listOf(peak(1000.0, -12.0, 3.0), peak(2000.0, -3.0, 1.0))))
        assertFalse(ToneCheck.isToneBand(emptyList()))
        // a disabled band beside the tone band does not count
        assertTrue(ToneCheck.isToneBand(listOf(peak(1000.0, -12.0, 3.0), peak(2000.0, -3.0, 1.0, enabled = false))))
        assertFalse(ToneCheck.isToneBand(listOf(peak(1000.0, -12.0, 3.0, enabled = false))))
    }

    @Test fun `the read-back text is read, the preamp is ignored`() {
        assertTrue(ToneCheck.isToneReference(ToneCheck.referenceText()))
        val text = Json.encodeToString(Profile.serializer(), Profile("sent", "sent", bands = listOf(peak(999.0, -12.0, 2.996)), preampDb = -7.0, createdAt = 0, updatedAt = 0))
        assertTrue(ToneCheck.isToneReference(text))
        assertFalse(ToneCheck.isToneReference(null))
        assertFalse(ToneCheck.isToneReference("{}"))
        assertFalse(ToneCheck.isToneReference("not json"))
    }

    @Test fun `the steps follow the record, the current one is the first not done`() {
        fun steps(sent: Boolean, verdict: Boolean, reported: Boolean) = TestSteps.of(sent, verdict, reported)
        assertEquals(listOf(true, true, false, false, false), steps(false, false, false).done)
        assertEquals(2, steps(false, false, false).current)
        assertEquals(3, steps(true, false, false).current)
        assertEquals(listOf(true, true, true, false, false), steps(true, false, false).done)
        // a verdict means the send was done
        assertEquals(listOf(true, true, true, true, false), steps(false, true, false).done)
        assertEquals(4, steps(false, true, false).current)
        assertEquals(listOf(true, true, true, true, true), steps(true, true, true).done)
        assertNull(steps(true, true, true).current)
        // REPORT before a verdict (a flag left by an earlier run) does not tick the last step
        assertFalse(steps(true, false, true).done[4])
    }
}
