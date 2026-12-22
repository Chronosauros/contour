package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.FiioGaiaSuspendSession
import io.github.chronosauros.contour.family.fiio.GaiaProtocolFailure
import io.github.chronosauros.contour.family.fiio.GaiaStatusFailure

typealias GaiaActive = io.github.chronosauros.contour.family.fiio.GaiaActive

class FiioGaiaSession(target: TestDac, port: GaiaPort, nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    val target = if (target === TestDac.RETRO_NANO) TestDac.RETRO_NANO_BT else target
    private val session = FiioGaiaSuspendSession(
        requireNotNull(this.target.fiio) { "Not a FiiO DAC" }, GaiaPortPacketLink(port, nowMs), port::log, port::guard,
    ) { profile ->
        val issues = this.target.issues(profile)
        require(issues.isEmpty()) { issues.joinToString("; ") }
    }

    private fun <T> run(block: suspend FiioGaiaSuspendSession.() -> T) = runNative {
        try {
            session.block()
        } catch (e: LinkTimeoutException) {
            throw GaiaTimeoutException(e.message.orEmpty())
        } catch (e: GaiaStatusFailure) {
            throw GaiaStatusException(e.message.orEmpty(), e.status)
        } catch (e: GaiaProtocolFailure) {
            throw GaiaProtocolException(e.message.orEmpty())
        }
    }

    internal fun send(frame: GaiaFrame) = run { send(frame) }
    fun readActive() = run { readActive() }
    fun read() = run { read().native() }
    fun readSlot(slot: Int) = run { readSlot(slot).native() }
    fun selectSlot(slot: Int) = run { selectSlot(slot) }
    fun write(profile: Profile, explicitHold: Boolean, targetSlot: Int? = null,
              onProgress: ((done: Int, total: Int) -> Unit)? = null) =
        run { write(profile, explicitHold, targetSlot, onProgress).native() }
}
