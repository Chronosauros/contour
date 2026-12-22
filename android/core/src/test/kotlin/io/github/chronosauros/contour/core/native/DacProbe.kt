package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.WalkPlay
import io.github.chronosauros.contour.family.fiio.FiioProbe
import io.github.chronosauros.contour.family.fiio.FiioProbeSink

/**
 * The DAC probe (review builds only): reads everything Contour is allowed to read from whatever DAC is attached and writes it down, so
 * the settings a DAC really has can be found by toggling them in the vendor app between probes and diffing the logs. It never writes.
 * The lists below are the whole allow-list: a command that is not in them cannot be built.
 */
object ProbePlan {
    /** WalkPlay report 0x4B reads from devicePEQ. A silent Micro is a valid result. */
    val WALKPLAY_COMMANDS = listOf(0x11, 0x16, 0x19, 0x1B, 0x1D, 0x02)
    const val FIIO_SLOT = FiioProbe.FIIO_SLOT
    val FIIO_COMMANDS = FiioProbe.FIIO_COMMANDS
    val FIIO_FORBIDDEN = FiioProbe.FIIO_FORBIDDEN
    val FIIO_SEQUENCE = FiioProbe.FIIO_SEQUENCE
    fun fiioFrame(codec: FiioCodec, cmd: Int) = FiioProbe.fiioFrame(codec, cmd)
    fun fiioGapMs(config: FiioConfig) = FiioProbe.fiioGapMs(config)

    fun walkPlayRead(cmd: Int): ByteArray {
        require(cmd in WALKPLAY_COMMANDS) { "Not a probe command: 0x%02x".format(cmd) }
        return WalkPlay.report(WalkPlay.READ, cmd, WalkPlay.END)
    }

    /** A label safe in a file name and in a log line: letters, digits, dot, dash, underscore. */
    fun safeLabel(label: String): String = label.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60).ifEmpty { "probe" }
    fun deviceToken(name: String): String = name.trim().replace(Regex("\\s+"), "-")
}

/**
 * The probe's output: one line per request, `PROBE <label> <device> <layer> <cmd> TX <hex>`, then `... RX <hex>`, `... no reply` or
 * `... err <reason>`, and `PROBE <label> done <answered>/<sent> <ms>` at the end. [out] gets every line (logcat and the pull file).
 */
class ProbeReport(label: String, device: String, private val out: (String) -> Unit, private val nowMs: () -> Long = { 0L }) : FiioProbeSink {
    val label = ProbePlan.safeLabel(label)
    private val device = ProbePlan.deviceToken(device)
    private val start = nowMs()
    private class Count { var sent = 0; var answered = 0 }
    private val layers = LinkedHashMap<String, Count>()
    val sent: Int get() = layers.values.sumOf { it.sent }
    val answered: Int get() = layers.values.sumOf { it.answered }
    fun sent(layer: String) = layers[layer]?.sent ?: 0
    fun answered(layer: String) = layers[layer]?.answered ?: 0

    private fun line(rest: String) = out("PROBE $label $rest")
    private fun count(layer: String) = layers.getOrPut(layer) { Count() }

    /** A line that is not a request: what the probe found out or why it stopped. */
    override fun note(layer: String, text: String) = line("$device $layer $text")
    override fun tx(layer: String, cmd: String, hex: String) { count(layer).sent++; line("$device $layer $cmd TX $hex") }
    override fun rx(layer: String, cmd: String, hex: String) { count(layer).answered++; line("$device $layer $cmd RX $hex") }
    override fun noReply(layer: String, cmd: String) = line("$device $layer $cmd no reply")
    fun error(layer: String, cmd: String, reason: String) = line("$device $layer $cmd err ${reason.replace('\n', ' ')}")
    /** The whole probe could not run (no DAC, no permission, interface busy): one line, no counts. */
    fun stopped(text: String) = line(text)
    fun summary() = layers.forEach { (layer, c) -> line("summary $layer ${c.answered}/${c.sent}") }
    fun done() { summary(); line("done $answered/$sent ${nowMs() - start}") }
}
