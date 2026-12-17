package io.github.chronosauros.contour.core.oracle

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.*
import io.github.chronosauros.contour.family.fiio.FiioGaiaSuspendSession

internal const val RETRO = "snowsky-retro-nano"
internal val firmwares = listOf("fw63", "fw67")

/** Two complete USER2 reads. Firmware 6.3 sent eleven unsolicited frames after the final reply. */
internal fun recordedRead(firmware: String): Operation {
    val log = GaiaFixtures.load("retro-nano-$firmware-session.txt")
    val events = when (firmware) {
        "fw63" -> GaiaFixtures.between(log, "read state", "after USB restore")
        "fw67" -> GaiaFixtures.between(log, "final state B=1")
        else -> error(firmware)
    }
    val unit = GaiaReplayPort(events)
    val trace = GaiaTrace()
    val raw = oracleRun { trace.session(unit).read().raw }
    check(unit.unconsumedTx == 0 && unit.unreleasedRx == (if (firmware == "fw63") 11 else 0))
    check(raw.activeSlot == 161 && raw.count == 10 && raw.preampTenths == (if (firmware == "fw63") -19 else 0))
    check(trace.frames.map { it.hex } == events.filter { it.kind == "TX" }.map { it.text.lowercase() })
    return Operation("bt-gaia/read-$firmware", trace.frames)
}

internal fun gaiaWrite(profile: Profile): Operation {
    val trace = GaiaTrace()
    val unit = GaiaFakeUnit()
    val session = trace.session(unit)
    val result = oracleRun { session.write(profile, explicitHold = true, targetSlot = 161) }
    check(result.verified && unit.unreadAtWrite == 0) { "GAIA: ${result.reason}" }
    return Operation("bt-gaia/write-${profile.id}", trace.frames)
}

private class GaiaTrace {
    val frames = mutableListOf<Tx>()
    fun session(unit: GaiaPort): FiioGaiaSuspendSession {
        val port = object : GaiaPort by unit {
            override fun write(bytes: ByteArray) {
                frames += Tx(bytes)
                unit.write(bytes)
            }

            override fun pause(ms: Long) {
                val last = frames.last()
                frames[frames.lastIndex] = last.copy(delayAfterMs = last.delayAfterMs + ms)
                unit.pause(ms)
            }
        }
        val endpoint = CatalogCase.get(RETRO, routeId = "bt-rfcomm")
        val link = GaiaPortPacketLink(port) { 0L }
        return FiioGaiaSuspendSession(requireNotNull(endpoint.fiio), link, port::log, port::guard) {
            val issues = endpoint.editor.issues(it)
            require(issues.isEmpty()) { issues.joinToString("; ") }
        }
    }
}
