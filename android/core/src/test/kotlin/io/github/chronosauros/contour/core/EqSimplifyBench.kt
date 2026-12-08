package io.github.chronosauros.contour.core

import java.io.File
import java.util.Random
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test

/**
 * Quality and time benchmark of [EqSimplify], no thresholds: it prints, and writes bench.md and curves.html to the folder in the environment variable EQ_SIMPLIFY_BENCH_OUT. Without it the test does nothing,
 * so a plain `:core:test` is not affected. A fixed random seed makes the corpus repeatable. Run: EQ_SIMPLIFY_BENCH_OUT=<dir> mac-build.sh ... :core:cleanTest :core:test --tests '*EqSimplifyBench'
 */
class EqSimplifyBench {
    private class Profile(val name: String, val bands: List<Band>)
    private class Row(val profile: Profile, val result: EqSimplify.Result?, val maxErr: Double, val rms: Double, val maxErr16: Double, val rms16: Double, val timeMs: Double)
    private class Variant(val name: String, val caps: DeviceCapabilities, val maxBands: Int, val groups: Set<String>? = null)

    @Test fun bench() {
        val outDir = System.getenv("EQ_SIMPLIFY_BENCH_OUT")?.takeIf { it.isNotBlank() } ?: return
        val hi = DeviceTarget.HI_MAX.caps
        val ja11 = DeviceTarget.FIIO_JA11.caps
        val variants = listOf(
            Variant("Hi-MAX / Protocol Micro, 8 bands (slope shelves, +-10 dB, Q 0.1-10)", hi, 8),
            Variant("9-band DAC (same limits as the Hi-MAX), 10 -> 9", hi.copy(bands = 9), 9),
            Variant("5-band DAC with PEAK and shelves (FiiO JA11 caps: +-12 dB, Q 0.1-10, Q-form shelves), 10 -> 5 and 11-12 -> 5", ja11, 5),
            Variant("5-band DAC, PEAK only (Kiwi Ears Allegro Mini caps: +-12 dB, Q 0.1-10), peak10 10 -> 5 and autoeq10 10 -> 5 with the shelves fitted as peaks", DeviceTarget.ALLEGRO_MINI.caps, 5, setOf("peak10", "autoeq10")),
            Variant("Moondrop Dawn Pro 2, 8 bands, PEAK only (-18..+12 dB, Q 0.1-10), peak10 10 -> 8 and autoeq10 10 -> 8 with the shelves fitted as peaks", DeviceTarget.DAWN_PRO_2.caps, 8, setOf("peak10", "autoeq10")),
            Variant("NiceHCK Octave, 10 bands, PEAK only (release caps): autoeq10 10 -> 10, the two shelves become peaks", DeviceTarget.NICEHCK_OCTAVE.caps, 10, setOf("autoeq10")),
        )
        val corpus = corpus()

        // warm up the JIT with one full pass, then time a second one
        for (v in variants) for ((g, ps) in corpus) if (v.groups == null || g in v.groups) for (p in ps) if (p.bands.size > v.maxBands) EqSimplify.simplify(p.bands, v.maxBands, v.caps, v.caps.shelfForm)
        val rows = LinkedHashMap<String, LinkedHashMap<String, List<Row>>>()
        for (v in variants) {
            val perGroup = LinkedHashMap<String, List<Row>>()
            for ((group, ps) in corpus) if (v.groups == null || group in v.groups) perGroup[group] = ps.map { measure(it, v) }
            rows[v.name] = perGroup
        }

        val md = StringBuilder()
        md.append("# EqSimplify: benchmark of quality and time\n\n")
        md.append("Run: ${java.time.LocalDateTime.now().withNano(0)} on ${System.getProperty("os.name")} ${System.getProperty("os.arch")}, JVM ${System.getProperty("java.version")}, ${Runtime.getRuntime().availableProcessors()} CPUs; second pass after one warm-up pass; fixed random seed ($SEED), so the corpus is the same every run.\n\n")
        md.append("## How it is measured\n\n")
        md.append("- Target: the response in dB of all enabled input bands on a 128-point log grid, 20 Hz - 20 kHz, Dsp in the DAC's shelf form (slope for the Hi-MAX, Q form for the FiiO JA11 and the PEAK-only DACs). Error = |simplified - target| in dB per grid point; max and RMS over the grid. Absolute curve, no offset (preamp is outside).\n")
        md.append("- Errors are taken after rounding (1 Hz, 0.1 dB, Q 0.01). Two ranges: 20 Hz - 20 kHz (the whole grid, what Result reports) and 20 Hz - 16 kHz (the grid points up to 16 kHz, where hearing matters more).\n")
        md.append("- Each cell is median / p90 / max over the profiles of the group (p90 = nearest rank). Time = wall time of one `EqSimplify.simplify` call on this JVM (desktop, warm); a phone is several times slower.\n")
        md.append("- Algorithm: greedy removal of one band per step; candidates = remove each band, merge each same-type neighbour pair; Levenberg-Marquardt on ln f, gain, ln Q of all remaining bands inside the DAC's limits; 12 iterations for every candidate, 60 more for the best 3, 80 final.\n\n")
        md.append("## Corpus\n\n")
        for ((group, ps) in corpus) md.append("- `$group`: ${ps.size} profile(s), ${ps.map { it.bands.size }.distinct().sorted().joinToString("/")} bands. ${GROUP_INFO[group]}\n")
        md.append("\nThe Protocol Micro has the same limits and shelf form as the Hi-MAX (it adds LOW/HIGH PASS, which the corpus does not use), so its numbers are the Hi-MAX's.\n")
        for ((vname, perGroup) in rows) {
            val vv = variants.first { it.name == vname }
            md.append("\n## $vname\n\n")
            md.append("Grid 20 - 20000 Hz for every DAC (the 16 kHz table is the grid points up to 16 kHz). The result's bands stay inside the DAC's frequency range (${"%.0f".format(java.util.Locale.ROOT, max(20.0, vv.caps.freqMinHz))} - ${"%.0f".format(java.util.Locale.ROOT, min(20000.0, vv.caps.freqMaxHz))} Hz); a band of the profile outside it is fitted into it. A profile with a gain or Q outside the DAC's limits is not simplified (null) and is left out: " +
                perGroup.entries.joinToString(", ") { (g, rs) -> "$g ${rs.count { it.result != null }}/${rs.size}" } + " profiles measured.\n\n")
            for (range in listOf("20 Hz - 20 kHz" to false, "20 Hz - 16 kHz" to true)) {
                md.append("### Error, ${range.first} (dB, median / p90 / max)\n\n")
                md.append("| group | profiles | bands | max error | RMS error |\n|---|---|---|---|---|\n")
                for ((group, rs) in perGroup) {
                    val ok = rs.filter { it.result != null }
                    if (ok.isEmpty()) continue
                    val mx = ok.map { if (range.second) it.maxErr16 else it.maxErr }
                    val rm = ok.map { if (range.second) it.rms16 else it.rms }
                    md.append("| $group | ${ok.size} | ${ok.map { it.profile.bands.size }.distinct().sorted().joinToString("/")} to ${variants.first { it.name == vname }.maxBands} | ${stats(mx)} | ${stats(rm)} |\n")
                }
                md.append("\n")
            }
            md.append("### Time per profile (ms, median / p90 / max)\n\n| group | time |\n|---|---|\n")
            for ((group, rs) in perGroup) {
                val ok = rs.filter { it.result != null }
                if (ok.isEmpty()) continue
                md.append("| $group | ${stats(ok.map { it.timeMs }, 1)} |\n")
            }
            md.append("\n")
        }
        md.append(refusalSection(corpus))
        val dir = File(outDir)
        dir.mkdirs()
        File(dir, "bench.md").writeText(md.toString())
        println(md)

        val main = rows.values.first()
        val ja = rows[variants[2].name]!!
        val extra = listOf("autoeq10").flatMap { g ->
            val sorted = ja.getValue(g).filter { it.result != null }.sortedBy { it.maxErr }
            listOf("JA11 5 bands, $g, median case" to sorted[sorted.size / 2], "JA11 5 bands, $g, worst case" to sorted.last())
        }
        val oct = rows[variants.last().name]!!.getValue("autoeq10").filter { it.result != null }.sortedBy { it.maxErr }
        val octCases = listOf("Octave 10 bands, shelves as peaks, autoeq10, median case" to oct[oct.size / 2], "Octave 10 bands, shelves as peaks, autoeq10, worst case" to oct.last())
        File(dir, "curves.html").writeText(curvesHtml(main, hi.shelfForm, hi, variants.first().maxBands, extra, ja11.shelfForm, octCases, DeviceTarget.NICEHCK_OCTAVE.caps.shelfForm))
    }

    private fun measure(p: Profile, v: Variant): Row {
        val form = v.caps.shelfForm
        val t0 = System.nanoTime()
        val r = EqSimplify.simplify(p.bands, v.maxBands, v.caps, form)
        val ms = (System.nanoTime() - t0) / 1e6
        if (r == null) return Row(p, null, 0.0, 0.0, 0.0, 0.0, ms)
        val grid = Dsp.FreqGrid(Dsp.logFreqs(128)) // the grid simplify itself uses: always 20 Hz - 20 kHz
        val target = Dsp.responseDb(p.bands, form, grid)
        val got = Dsp.responseDb(r.bands, form, grid)
        var m16 = 0.0
        var s16 = 0.0
        var c16 = 0
        for (i in 0 until grid.size) if (grid.freqs[i] <= 16000.0) {
            val e = abs(got[i] - target[i])
            m16 = max(m16, e); s16 += e * e; c16++
        }
        return Row(p, r, r.maxErrorDb, r.rmsErrorDb, m16, sqrt(s16 / c16), ms)
    }

    private fun stats(xs: List<Double>, decimals: Int = 2): String {
        val s = xs.sorted()
        val n = s.size
        val median = if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
        val p90 = s[ceil(0.9 * n).toInt() - 1]
        fun f(x: Double) = "%.${decimals}f".format(java.util.Locale.ROOT, x)
        return "${f(median)} / ${f(p90)} / ${f(s.last())}"
    }

    // ---- what DeviceFit.forSend refuses -------------------------------------------------------------------------------------

    /** The corpus through [DeviceFit.forSend] for the targets of every family, with the preamp on AUTO and with a manual preamp (the AUTO value of the original, whole dB); the refusals counted by reason. */
    private fun refusalSection(corpus: Map<String, List<Profile>>): String {
        val targets = listOf(
            Triple("MICRO", DeviceTarget.MICRO, null as Set<String>?), Triple("HI_MAX", DeviceTarget.HI_MAX, null), Triple("FREEDSP_MINI", DeviceTarget.FREEDSP_MINI, null),
            Triple("FIIO_JA11", DeviceTarget.FIIO_JA11, null), Triple("ALLEGRO_MINI", DeviceTarget.ALLEGRO_MINI, null), Triple("MOONDROP_DUSK", DeviceTarget.MOONDROP_DUSK, null),
            Triple("KA15 (11-12 band profiles)", DeviceTarget.KA15, setOf("extra11-12")),
        )
        val number = Regex("-?\\d+(\\.\\d+)?")
        val sb = StringBuilder("\n## What DeviceFit.forSend refuses\n\n")
        sb.append("The same corpus (every group, hangout included; KA15: only the 11-12 band profiles, it has 10 bands) through `DeviceFit.forSend(target, profile)`, i.e. what a send of such a profile does. ")
        sb.append("Preamp AUTO (`preampDb = null`) and MANUAL (the AUTO preamp of the original profile, whole dB, as a stored value); MANUAL only where the DAC has a preamp. ")
        sb.append("Refused = the send is not made. Reasons are the first reason of the refusal with numbers replaced by N, first 9 words, with the count.\n\n")
        sb.append("| target | preamp | profiles | simplified | enabled only | as is | refused | refusal reasons |\n|---|---|---|---|---|---|---|---|\n")
        for ((name, target, only) in targets) {
            val profiles = corpus.filterKeys { only == null || it in only }.values.flatten()
            if (target.readOnly) { sb.append("| $name | - | ${profiles.size} | read only in this build: every profile is refused with the DAC's read-only text, not measured | | | | |\n"); continue }
            for (mode in listOf("AUTO", "MANUAL")) {
                if (mode == "MANUAL" && !target.hasPreamp) continue
                var simplified = 0; var enabledOnly = 0; var asIs = 0; var refused = 0
                val reasons = LinkedHashMap<String, Int>()
                val groups = LinkedHashMap<String, Int>()
                for (p in profiles) {
                    val prof = Profile(p.name, p.name, bands = p.bands, preampDb = if (mode == "MANUAL") Preamp.auto(p.bands, target.shelfForm).toDouble() else null, createdAt = 0, updatedAt = 0)
                    when (val out = DeviceFit.forSend(target, prof)) {
                        is DeviceFit.Out.Simplified -> simplified++
                        is DeviceFit.Out.EnabledOnly -> enabledOnly++
                        is DeviceFit.Out.AsIs -> asIs++
                        is DeviceFit.Out.Refused -> {
                            refused++
                            groups[p.name.substringBeforeLast('-')] = (groups[p.name.substringBeforeLast('-')] ?: 0) + 1
                            val key = out.issues.firstOrNull().orEmpty().replace(number, "N").split(' ').take(9).joinToString(" ")
                            reasons[key] = (reasons[key] ?: 0) + 1
                        }
                    }
                }
                val pct = "%.1f".format(java.util.Locale.ROOT, 100.0 * refused / profiles.size)
                sb.append("| $name | $mode | ${profiles.size} | $simplified | $enabledOnly | $asIs | $refused ($pct %) | ${if (reasons.isEmpty()) "-" else reasons.entries.joinToString("; ") { "`${it.key}` x${it.value}" } + " (profiles: " + groups.entries.joinToString(", ") { "${it.key} ${it.value}" } + ")"} |\n")
            }
        }
        return sb.toString()
    }

    // ---- corpus ----------------------------------------------------------------------------------------------------------

    private fun corpus(): LinkedHashMap<String, List<Profile>> {
        val rng = Random(SEED)
        val out = LinkedHashMap<String, List<Profile>>()
        val text = checkNotNull(javaClass.getResource("/txt/hangout-10-filters.txt")).readText()
        out["hangout"] = listOf(Profile("hangout-10-filters", ApoText.parseImport(text).bands))
        out["autoeq10"] = List(100) { Profile("autoeq10-${it + 1}", autoEq(rng, 8)) }
        out["peak10"] = List(100) { Profile("peak10-${it + 1}", peaks(rng)) }
        out["hard"] = List(30) { Profile("hard-${it + 1}", hard(rng)) }
        out["extra11-12"] = List(6) { Profile("extra-${if (it < 3) 11 else 12}-${it % 3 + 1}", autoEq(rng, if (it < 3) 9 else 10)) }
        return out
    }

    private fun r1(x: Double) = Math.round(x * 10) / 10.0
    private fun r2(x: Double) = Math.round(x * 100) / 100.0
    private fun logUniform(rng: Random, a: Double, b: Double) = a * (b / a).pow(rng.nextDouble())
    private fun uniform(rng: Random, a: Double, b: Double) = a + (b - a) * rng.nextDouble()

    /** AutoEQ style: low shelf, [peaks] peaks 30 Hz - 12 kHz (some deliberately close), high shelf. */
    private fun autoEq(rng: Random, peaks: Int): List<Band> {
        val fs = ArrayList<Double>()
        for (i in 0 until peaks) {
            val f = if (i > 0 && rng.nextDouble() < 0.3) min(12000.0, fs.last() * 2.0.pow(uniform(rng, 0.15, 0.45))) else logUniform(rng, 30.0, 12000.0)
            fs += Math.round(f).toDouble()
        }
        fs.sort()
        val bands = ArrayList<Band>()
        bands += Band("b0", FilterType.LOW_SHELF, Math.round(uniform(rng, 80.0, 120.0)).toDouble(), r1(uniform(rng, -3.0, 8.0)), 0.7)
        for (f in fs) bands += Band("b${bands.size}", FilterType.PEAK, f, r1(uniform(rng, -6.0, 6.0)), r2(logUniform(rng, 0.5, 4.0)))
        bands += Band("b${bands.size}", FilterType.HIGH_SHELF, Math.round(uniform(rng, 8000.0, 12000.0)).toDouble(), r1(uniform(rng, -6.0, 6.0)), 0.7)
        return bands
    }

    /** squig.link style: 10 peaks 20 Hz - 16 kHz. */
    private fun peaks(rng: Random): List<Band> {
        val fs = List(10) { Math.round(logUniform(rng, 20.0, 16000.0)).toDouble() }.sorted()
        return fs.mapIndexed { i, f -> Band("b$i", FilterType.PEAK, f, r1(uniform(rng, -6.0, 6.0)), r2(logUniform(rng, 0.5, 5.0))) }
    }

    /** Hard: 10 narrow peaks (Q 4-8), spread out, 2-6 dB either way. */
    private fun hard(rng: Random): List<Band> {
        val lo = ln(40.0)
        val span = ln(14000.0 / 40.0)
        return List(10) { i ->
            val c = lo + span * (i + uniform(rng, -0.15, 0.15)) / 9
            val g = uniform(rng, 2.0, 6.0) * if (rng.nextBoolean()) 1 else -1
            Band("b$i", FilterType.PEAK, Math.round(kotlin.math.exp(c.coerceIn(lo, lo + span))).toDouble(), r1(g), r2(uniform(rng, 4.0, 8.0)))
        }
    }

    // ---- curves.html -----------------------------------------------------------------------------------------------------

    private fun curvesHtml(perGroup: Map<String, List<Row>>, form: ShelfForm, caps: DeviceCapabilities, maxBands: Int, extraCases: List<Pair<String, Row>>, extraForm: ShelfForm, octCases: List<Pair<String, Row>>, octForm: ShelfForm): String {
        val cases = ArrayList<Pair<String, Row>>()
        perGroup["hangout"]?.firstOrNull { it.result != null }?.let { cases += "hangout (fixture)" to it }
        for (g in listOf("autoeq10", "peak10", "hard")) {
            val sorted = perGroup.getValue(g).filter { it.result != null }.sortedBy { it.maxErr }
            cases += "$g, median case" to sorted[sorted.size / 2]
            cases += "$g, worst case" to sorted.last()
        }
        perGroup["extra11-12"]?.filter { it.result != null }?.maxByOrNull { it.maxErr }?.let { cases += "extra11-12, worst case" to it }
        val formOf = HashMap<Row, ShelfForm>()
        for ((_, r) in extraCases) formOf[r] = extraForm
        cases += extraCases
        for ((_, r) in octCases) formOf[r] = octForm
        cases += octCases
        val sb = StringBuilder()
        sb.append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>EqSimplify curves</title>\n<style>\n")
        sb.append("body{margin:0;background:#14161a;color:#d4d8de;font:14px/1.45 -apple-system,Helvetica,Arial,sans-serif;padding:24px}\n")
        sb.append("h1{font-size:20px;margin:0 0 4px}h2{font-size:15px;margin:0 0 6px;font-weight:600}.sub{color:#8d949e;margin:0 0 24px}\n")
        sb.append(".case{background:#1b1e24;border:1px solid #2a2e35;border-radius:6px;padding:14px 16px;margin:0 0 18px;max-width:920px}\n")
        sb.append(".tabs{display:flex;gap:24px;flex-wrap:wrap;margin-top:8px}table{border-collapse:collapse;font-size:12px;font-variant-numeric:tabular-nums}\n")
        sb.append("th,td{padding:2px 10px 2px 0;text-align:right}th:first-child,td:first-child{text-align:left}th{color:#8d949e;font-weight:500}\n")
        sb.append(".leg{font-size:12px;color:#8d949e;margin:0 0 6px}.o{color:#aeb4bd}.s{color:#F07A3A}svg{display:block;width:100%;height:auto}\n</style></head><body>\n")
        sb.append("<h1>EqSimplify: original and simplified curve</h1>\n")
        sb.append("<p class=\"sub\">Hi-MAX caps (${caps.bands} bands, slope shelves), target ${maxBands} bands; then two charts of the FiiO JA11 (5 bands, Q-form shelves) and two of the NiceHCK Octave (PEAK only: the original's shelves are played as peaks). <span class=\"o\">Grey</span> = original, <span class=\"s\">orange</span> = simplified. Curves drawn on 512 points, errors measured on the 128-point target grid.</p>\n")
        for ((title, row) in cases) {
            val r = checkNotNull(row.result)
            val rowForm = formOf[row] ?: form
            val orig = Dsp.responseDb(row.profile.bands, rowForm)
            val simp = Dsp.responseDb(r.bands, rowForm)
            sb.append("<div class=\"case\"><h2>${esc(title)}: ${r.fromBands} &rarr; ${r.toBands} bands, max error ${"%.2f".format(java.util.Locale.ROOT, r.maxErrorDb)} dB, RMS ${"%.2f".format(java.util.Locale.ROOT, r.rmsErrorDb)} dB (${esc(row.profile.name)})</h2>\n")
            sb.append(chart(orig, simp))
            sb.append("<div class=\"tabs\">${bandTable("Original", row.profile.bands)}${bandTable("Simplified", r.bands)}</div></div>\n")
        }
        sb.append("</body></html>\n")
        return sb.toString()
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")

    private fun bandTable(title: String, bands: List<Band>): String {
        val sb = StringBuilder("<table><tr><th>$title</th><th>type</th><th>f Hz</th><th>gain dB</th><th>Q</th></tr>")
        for (b in bands.filter { it.enabled }) {
            val t = when (b.type) { FilterType.PEAK -> "PK"; FilterType.LOW_SHELF -> "LS"; FilterType.HIGH_SHELF -> "HS"; else -> b.type.name }
            sb.append("<tr><td>${esc(b.id)}</td><td>$t</td><td>${"%.0f".format(java.util.Locale.ROOT, b.freqHz)}</td><td>${"%.1f".format(java.util.Locale.ROOT, b.gainDb)}</td><td>${"%.2f".format(java.util.Locale.ROOT, b.q)}</td></tr>")
        }
        return sb.append("</table>").toString()
    }

    private fun chart(orig: DoubleArray, simp: DoubleArray): String {
        val w = 880.0
        val h = 300.0
        val ml = 44.0
        val mr = 12.0
        val mt = 10.0
        val mb = 26.0
        val pw = w - ml - mr
        val ph = h - mt - mb
        val lo = floor((min(orig.min(), simp.min()) - 0.5) / 2) * 2
        val hi = ceil((max(orig.max(), simp.max()) + 0.5) / 2) * 2
        val freqs = Dsp.DISPLAY_GRID.freqs
        fun x(f: Double) = ml + pw * ln(f / 20.0) / ln(1000.0)
        fun y(d: Double) = mt + ph * (hi - d) / (hi - lo)
        fun fmt(v: Double) = "%.1f".format(java.util.Locale.ROOT, v)
        val sb = StringBuilder("<svg viewBox=\"0 0 ${w.toInt()} ${h.toInt()}\" xmlns=\"http://www.w3.org/2000/svg\" font-family=\"Helvetica,Arial,sans-serif\" font-size=\"11\">")
        sb.append("<rect width=\"$w\" height=\"$h\" fill=\"#14161a\"/>")
        val stepDb = if (hi - lo > 16) 4.0 else 2.0
        var d = ceil(lo / stepDb) * stepDb
        while (d <= hi + 1e-9) {
            sb.append("<line x1=\"$ml\" x2=\"${w - mr}\" y1=\"${fmt(y(d))}\" y2=\"${fmt(y(d))}\" stroke=\"${if (abs(d) < 1e-9) "#4a505a" else "#2a2e35"}\"/>")
            sb.append("<text x=\"${ml - 6}\" y=\"${fmt(y(d) + 4)}\" fill=\"#8d949e\" text-anchor=\"end\">${d.toInt()}</text>")
            d += stepDb
        }
        for ((f, label) in listOf(20.0 to "20", 50.0 to "50", 100.0 to "100", 200.0 to "200", 500.0 to "500", 1000.0 to "1k", 2000.0 to "2k", 5000.0 to "5k", 10000.0 to "10k", 20000.0 to "20k")) {
            sb.append("<line x1=\"${fmt(x(f))}\" x2=\"${fmt(x(f))}\" y1=\"$mt\" y2=\"${mt + ph}\" stroke=\"#2a2e35\"/>")
            sb.append("<text x=\"${fmt(x(f))}\" y=\"${h - 8}\" fill=\"#8d949e\" text-anchor=\"middle\">$label</text>")
        }
        sb.append("<text x=\"4\" y=\"12\" fill=\"#8d949e\">dB</text>")
        for ((curve, color, width) in listOf(Triple(orig, "#aeb4bd", 2.0), Triple(simp, "#F07A3A", 2.0))) {
            val pts = freqs.indices.joinToString(" ") { "${fmt(x(freqs[it]))},${fmt(y(curve[it]))}" }
            sb.append("<polyline points=\"$pts\" fill=\"none\" stroke=\"$color\" stroke-width=\"$width\" stroke-linejoin=\"round\"/>")
        }
        return sb.append("</svg>").toString()
    }

    private companion object {
        const val SEED = 20261207L
        val GROUP_INFO = mapOf(
            "hangout" to "The fixture hangout-10-filters.txt (5 of 10 filters at 0 dB).",
            "autoeq10" to "AutoEQ style: LOW SHELF 80-120 Hz (Q 0.7, -3..+8 dB), 8 PEAK 30 Hz - 12 kHz (-6..+6 dB, Q 0.5-4, about 30% placed 0.15-0.45 octave after the previous one), HIGH SHELF 8-12 kHz (Q 0.7, -6..+6 dB).",
            "peak10" to "squig.link style: 10 PEAK 20 Hz - 16 kHz, -6..+6 dB, Q 0.5-5.",
            "hard" to "10 narrow PEAK (Q 4-8), spread 40 Hz - 14 kHz, 2-6 dB boost or cut.",
            "extra11-12" to "AutoEQ style with 1 or 2 extra peaks: 3 profiles of 11 bands, 3 of 12.",
        )
    }
}
