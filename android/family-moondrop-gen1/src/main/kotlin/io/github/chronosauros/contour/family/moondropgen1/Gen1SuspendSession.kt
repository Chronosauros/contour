package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.device.LinkTimeoutException
import io.github.chronosauros.contour.device.ReportKind
import io.github.chronosauros.contour.device.ReportLink
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec.BandWrite
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec.Frame
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec.Snapshot

data class Gen1Outcome(val verified: Boolean, val pending: Boolean, val reason: String?, val readback: Snapshot?)

/** The adapter owns SET_REPORT, the 12 ms reply wait and GET_REPORT(Input) within each request. */
class Gen1SuspendSession(
    val model: Gen1ModelSpec,
    private val link: ReportLink,
    private val guard: () -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    var lastPlanned: List<BandWrite>? = null
        private set
    var lastBefore: Snapshot? = null
        private set

    fun proveDescriptor() {
        val caps = link.capabilities
        require(caps.payloadSize(Gen1Codec.REPORT_ID, ReportKind.INPUT) == Gen1Codec.PAYLOAD_BYTES &&
            caps.payloadSize(Gen1Codec.REPORT_ID, ReportKind.OUTPUT) == Gen1Codec.PAYLOAD_BYTES
        ) { "The HID report descriptor does not declare the 62-byte report 1 of a Moondrop gen-1 cable" }
    }

    private fun requireWritable() {
        check(model.writeOn) { "${model.name} is read only" }
        check(link.capabilities.supportsGetInputReport) { "Cannot read back GET_REPORT(Input)" }
    }

    private suspend fun ask(frame: Frame, accepts: (ByteArray) -> Boolean): ByteArray {
        Gen1Codec.requireSendable(frame.payload)
        val reply = link.request(Gen1Codec.REPORT_ID, frame.payload, 200, accepts)
        require(accepts(reply)) { "Uncorrelated gen-1 reply" }
        return reply
    }

    private suspend fun query(frame: Frame, accepts: (ByteArray) -> Boolean): ByteArray {
        require(frame.kind != Gen1Codec.Kind.WRITE)
        for (attempt in 1..7) {
            try {
                return ask(frame, accepts)
            } catch (_: LinkTimeoutException) {
                link.pause(400)
            }
        }
        return ask(frame, accepts)
    }

    private suspend fun preset() = Gen1Codec.parsePreset(query(Gen1Codec.presetQuery(), Gen1Codec::isPresetReply))

    /** Even when a stock preset plays, the nine metadata replies describe Custom. */
    suspend fun read(): Snapshot {
        guard()
        proveDescriptor()
        val index = preset()
        val bands = List(model.bandCount) { i ->
            val n = i + 1
            Gen1Codec.parseBand(query(Gen1Codec.bandQuery(n)) { Gen1Codec.isBandReply(it, n) }, n)
        }
        guard()
        return Snapshot(model, index, bands)
    }

    private suspend fun runSteps(steps: List<Frame>) {
        for (frame in steps) {
            ask(frame, Gen1Codec::isWholeReply)
            link.pause(frame.delayAfterMs.toInt())
        }
    }

    internal suspend fun select(index: Int, explicitUserAction: Boolean) {
        requireWritable()
        require(explicitUserAction) { "Switching the preset requires an explicit user action" }
        require(index in model.presetLabels) { "Preset $index is not one of ${model.presetLabels.keys.sorted().joinToString(", ")}" }
        guard()
        proveDescriptor()
        runSteps(Gen1Codec.selectSteps(index, model.afterSelectMs))
    }

    /** RAM only. The caller compares the reported index with the requested one. */
    suspend fun selectPreset(index: Int, explicitUserAction: Boolean): Int {
        select(index, explicitUserAction)
        return preset().also { guard() }
    }

    suspend fun write(bands: List<Band>, explicitHold: Boolean): Gen1Outcome {
        requireWritable()
        guard()
        require(explicitHold) { "HOLD TO SEND required" }
        val issues = Gen1Codec.issues(model, bands)
        require(issues.isEmpty()) { issues.joinToString("; ") }
        return apply(Gen1Codec.plan(model, bands))
    }

    internal suspend fun apply(planned: List<BandWrite>): Gen1Outcome {
        requireWritable()
        val steps = Gen1Codec.writeSteps(model, planned)
        steps.forEach { Gen1Codec.requireSendable(it.payload) }
        lastPlanned = planned
        lastBefore = read()
        runSteps(steps)
        // No endpoint guard or additional traffic after the restarting commit.
        return Gen1Outcome(false, true, "Saved. The cable restarts - Contour reads it again when it is back.", null)
    }

    /** Returning to Custom mutates RAM, including on cables which boot on a stock preset. */
    suspend fun verifyAfterReturn(planned: List<BandWrite>): Gen1Outcome {
        requireWritable()
        require(planned.map { it.index } == (1..9).toList())
        select(model.customIndex, explicitUserAction = true)
        val back = read()
        log("Moondrop gen-1 write: cable found on preset ${lastBefore?.activeIndex ?: "?"}, after the restart and the select ${back.activeIndex}")
        val problems = Gen1Codec.mismatches(planned, back.activeIndex, back.bands, model.customIndex)
        guard()
        return Gen1Outcome(problems.isEmpty(), false, problems.joinToString("; ").ifEmpty { null }, back)
    }

    /** Only for an adapter which reopens the cable between requests (bench replay). */
    suspend fun writeAndVerify(bands: List<Band>, explicitHold: Boolean): Gen1Outcome {
        write(bands, explicitHold)
        return verifyAfterReturn(requireNotNull(lastPlanned))
    }
}
