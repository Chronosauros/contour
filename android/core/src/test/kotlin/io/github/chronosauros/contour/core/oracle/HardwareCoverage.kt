package io.github.chronosauros.contour.core.oracle

import io.github.chronosauros.contour.core.ProvenLogReplayTest
import io.github.chronosauros.contour.core.ProvenLogReplayTest.Outcome
import java.io.File

private val folders = mapOf(
    "ad1" to "kiwi-ears-ad1",
    "allegro-mini" to "kiwi-ears-allegro-mini",
    "chu2-dsp" to "moondrop-chu-ii-dsp",
    "dawn-pro-2" to "moondrop-dawn-pro-2",
    "echo-a" to "moondrop-echo-a",
    "ember-01" to "aful-ember-01",
    "fosi-audio-ds3" to "fosi-audio-ds3",
    "ja11" to "fiio-ja11",
    "jiezi" to "fiio-jiezi",
    "jm12" to "jcally-jm12",
    "k13-r2r" to "fiio-k13-r2r",
    "ka15" to "fiio-ka15",
    "max" to "crinear-protocol-max",
    "melody" to "snowsky-melody",
    "micro" to "crinear-protocol-micro",
    "moondrop-dusk" to "moondrop-dusk",
    "retro-nano" to RETRO,
    "space-2" to "tanchjim-space-ii",
    "tiny-a" to "snowsky-tiny-a",
    "trn" to "trn-black-pearl",
)

private fun staleCells(file: File): Set<String> {
    val pattern = Regex("""- ([^/\s]+/[^:\s]+): \S.*""")
    val cells = file.readLines().filter { it.trimStart().startsWith("-") }.map {
        requireNotNull(pattern.matchEntire(it)) { "Invalid STALE.md entry: $it" }.groupValues[1]
    }
    check(cells.distinct().size == cells.size) { "Duplicate STALE.md entry" }
    return cells.toSet()
}

// Limit each exception to its documented first divergence. A new difference in a stale cell is a failure.
private fun knownChange(cell: String, diff: Outcome.Differs): Boolean {
    // Runs 2026-12-24-crinear-protocol-max and 2026-12-24-tanchjim-space-ii: the send opens with the register at -80, where the recorded one opened with band 1.
    if (cell.startsWith("max/") || cell.startsWith("space-2/eq-")) return diff.sent == "4b 01 03 02 00 b0" && diff.expected.startsWith("4b 01 09 18 00 00 ")
    val old = diff.expected.split(' ')
    val new = diff.sent.split(' ')
    if (old.size != new.size) return false
    val changed = old.indices.filter { old[it] != new[it] }.map { "$it:${old[it]}->${new[it]}" }
    return when (cell) {
        "allegro-mini/eq-full" -> diff.index == 15 && changed == listOf("9:e8->f4", "10:03->01")
        "dawn-pro-2/eq-hs", "dawn-pro-2/eq-ls" -> diff.index == 12 && changed == listOf("30:b6->01", "31:00->01")
        else -> false
    }
}

internal fun hardwareCoverage() {
    val resources = root.resolve("android/core/src/test/resources")
    val bench = resources.resolve("bench/proven")
    val actual = requireNotNull(bench.listFiles()).filter { it.isDirectory }.map { it.name }.toSet()
    check(actual == folders.keys) { "FAIL unknown folders ${actual - folders.keys}, missing ${folders.keys - actual}" }
    check(folders.values.all { it in ids } && folders.values.distinct().size == folders.size)
    val stale = staleCells(bench.resolve("STALE.md"))
    val cells = ProvenLogReplayTest().replayCells()
    val sources = bench.walkTopDown().filter { it.isFile && it.extension == "log" }
        .map { it.relativeTo(bench).invariantSeparatorsPath.removeSuffix(".log") }.toSet()
    check(sources == cells.keys) { "FAIL source logs and replay inputs differ" }
    check(stale.all { it in cells }) { "FAIL STALE.md without recording: ${stale - cells.keys}" }

    val errors = mutableListOf<String>()
    val staleRows = mutableListOf<String>()
    val report = ids.associateWith { "MISSING" }.toMutableMap()
    for ((folder, id) in folders) {
        val logs = cells.filterKeys { it.startsWith("$folder/") }
        val before = errors.size
        var passed = 0
        for ((cell, result) in logs) {
            when (result) {
                is Outcome.Match -> if (cell in stale) errors += "$cell matches again, remove from STALE.md" else passed++
                is Outcome.Failed -> errors += "$cell ${result.message}"
                is Outcome.Differs -> if (cell in stale && knownChange(cell, result)) {
                    staleRows += "$cell ($id) frame ${result.index}"
                } else {
                    errors += "$id/${cell.substringAfter('/')} frame ${result.index}: expected ${result.expected} actual ${result.sent}"
                }
            }
        }
        if (logs.isEmpty()) errors += "$id has an empty recording folder"
        report[id] = when {
            errors.size != before -> "FAIL"
            passed > 0 -> "PASS"
            else -> "STALE"
        }
    }
    val bt = "$RETRO/bt-gaia"
    val files = requireNotNull(resources.resolve("gaia").listFiles()).filter { it.extension == "txt" }.map { it.name }
    val expected = firmwares.map { "retro-nano-$it-session.txt" }
    if (files.sorted() != expected) errors += "$bt unexpected recording set: ${files.sorted()}"
    for (fw in firmwares) {
        runCatching { recordedRead(fw) }.onFailure { errors += "$bt/$fw ${it.message}" }
    }
    report[bt] = if (errors.any { it.startsWith(bt) }) "FAIL" else "PASS"

    println("Hardware recordings (PASS requires a matching replay, STALE counts individual cells)")
    report.toSortedMap().forEach { (id, status) -> println("$status $id") }
    staleRows.sorted().forEach { println("STALE $it") }
    errors.sorted().forEach { println("FAIL $it") }
    val counts = report.values.groupingBy { it }.eachCount()
    println("PASS=${counts["PASS"] ?: 0} FAIL=${counts["FAIL"] ?: 0} MISSING=${counts["MISSING"] ?: 0} STALE=${staleRows.size}")
    println("USB cells=${cells.size} GAIA reads=${firmwares.size}")
    check(errors.isEmpty()) { errors.joinToString("\n") }
}
