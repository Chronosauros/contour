package io.github.chronosauros.contour.lab

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.ContourAppContainer
import io.github.chronosauros.contour.session.*
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** play and stop need no DAC target. The other actions fail in [target] without one. */
@Serializable
internal data class LabRequest(
    val action: String,
    val recordId: String = "",
    val labSlot: JsonPrimitive = JsonPrimitive(-1),
    val simulated: Boolean = false,
    val backup: JsonObject? = null,
    /** send */
    val eq: LabSendEq? = null,
    /** setting */
    val id: String? = null,
    val value: Int? = null,
    val confirmed: Boolean = false,
    /** play */
    val rate: Int? = null,
    val n: Int? = null,
    val k: List<Int>? = null,
    val peakDbfs: Double? = null,
    /** play: the tones one after another, each this long, instead of all together. */
    val stepMs: Int? = null,
) {
    /** The DAC and slot this request is about, without what one action adds. */
    fun base() = LabRequest("read", recordId, labSlot, simulated)

    fun target(record: DeviceRecord): SlotRef {
        require(action in setOf("read", "preflight", "write", "restore") || action in LIVE_ACTIONS)
        require((action in setOf("preflight", "write", "restore")) == (backup != null))
        require(recordId == record.id)
        // RecordV2Loader.projectSlots rejects any disagreement between declaredWritable
        // and user, and projects the single named Custom bank to logical index zero.
        val index = if (labSlot.isString) {
            require(labSlot.content == "Custom" && record.slots.user == setOf(0))
            0
        } else labSlot.int
        val slots = record.slots
        require(index >= 0 && index in slots.user && index !in slots.stock && index !in slots.bypass)
        return SlotRef(index, SlotKind.USER)
    }
}

@Serializable
private data class LabEq(
    val bands: List<Band>,
    val preampDb: Double?,
    val fingerprint: String,
    val settings: Map<String, Int>,
) {
    fun profile() = Profile("lab", "", bands = bands, preampDb = preampDb ?: 0.0, createdAt = 0, updatedAt = 0)
}

internal fun DacState.eqJson() = Json.encodeToJsonElement(eq())

private fun DacState.eq() = LabEq(bands, preampDb, fingerprint, settings.toSortedMap())

/** Freeze the exact profile, including the driver's comparison key. No raw unit identifiers. */
internal fun LabRequest.snapshot(key: String, state: DacState): JsonObject {
    val body = buildJsonObject {
        put("recordId", recordId)
        put("labSlot", labSlot)
        put("unitKey", key)
        put("simulated", simulated)
        put("eq", Json.encodeToJsonElement(state.eq()))
    }
    val bytes = body.toString().encodeToByteArray()
    return buildJsonObject {
        body.forEach { (k, v) -> put(k, v) }
        put("stateBase64", Base64.getEncoder().encodeToString(bytes))
        put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).toHexString())
    }
}

/** One host transaction, serialized by the perf activity. A lost session cannot resume a write. */
internal class LabSession(
    internal val app: ContourAppContainer,
    first: LabRequest,
    private val digest: (String) -> String,
    /** The app's quiet write around one setting. Null = the phone could not be made quiet, nothing was sent. */
    internal val quietly: suspend (suspend () -> Sent) -> Sent? = { it() },
    /** The container's own flow: true lets the app read the USER banks it has not seen, see [find]. */
    internal val quiet: MutableStateFlow<Boolean>? = null,
) {
    private val first = first.base()
    internal val hub = app.hub
    private val slot = first.target(app.catalog.record(first.recordId))
    /** The USER slot a live action last proved to play. A SnowSky DAC forgets to say it after any read of its bands. */
    internal var playing: Playing? = null
    // A serialless DAC gets only a session alias, never a guess based on VID/PID.
    private val alias = UUID.randomUUID().toString()
    private var epoch: Long? = null
    private var unit: UnitIdentity? = null
    private lateinit var key: String
    private var original: JsonObject? = null
    private var written: JsonObject? = null
    private var restored = false

    internal fun unitKey(unit: UnitIdentity) = when {
        first.simulated -> digest("sim:${first.recordId}")
        unit.serial != null -> digest("usb:${unit.serial}")
        else -> alias
    }

    fun targets(request: LabRequest) = request.base() == first

    /** Whether this session can take a live action for [request], on any slot of the DAC. A hub in error needs a new one. */
    fun serves(request: LabRequest) = request.recordId == first.recordId && request.simulated == first.simulated &&
        hub.state.value !is HubState.Error

    private fun connected() = hub.state.value as HubState.Connected

    private suspend fun read(cached: Boolean = false): DacState {
        val c = connected()
        check(c.epoch == epoch && c.unit == unit)
        val state = if (cached) checkNotNull(c.dacState) else ReadFlow(hub).read(c.epoch)
        // Never select a persistent preset or visit another slot as a side effect of read.
        check(state.unit == unit && state.activeSlot == slot)
        return state
    }

    private suspend fun send(profile: Profile) {
        val current = checkNotNull(epoch)
        check(hub.uiState.value.capabilities?.canWrite == true)
        val verdict = when (val result = app.send.send(profile, slot, current, explicitUserAction = true)) {
            is SendResult.Completed -> result.verification
            is SendResult.AwaitingReturn -> result.awaitVerification().also { epoch = current + 1 }
            else -> error("Lab send refused")
        }
        check(verdict is VerificationResult.Verified && verdict.state.unit == unit &&
            verdict.state.activeSlot == slot && connected().dacState == verdict.state)
    }

    suspend fun execute(request: LabRequest): JsonObject {
        if (request.action in LIVE_ACTIONS) {
            require(serves(request))
            request.target(app.catalog.record(request.recordId))
            // A live action may change the DAC or reconnect it: no earlier backup stays good for a write.
            epoch = null
            original = null
            written = null
            restored = false
            return live(request)
        }
        require(request.copy(action = "read", backup = null) == first)
        require(request.target(app.catalog.record(request.recordId)) == slot)
        if (epoch == null) {
            require(request.action == "read")
            val initial = hub.state.first {
                it is HubState.Connected || it is HubState.Error || it is HubState.Ambiguous
            } as HubState.Connected
            require(initial.unit.recordId == request.recordId)
            unit = initial.unit
            key = unitKey(initial.unit)
            epoch = initial.epoch
        }
        // Preflight must not even issue a GET. Write independently re-reads the live slot.
        val state = read(cached = request.action == "preflight")
        val before = request.snapshot(key, state)
        if (request.action == "read") {
            if (original == null) original = before
            return before
        }
        val backup = requireNotNull(request.backup)
        require(backup == original && !restored)
        val saved = Json.decodeFromJsonElement<LabEq>(backup.getValue("eq")).profile()
        if (request.action == "preflight" || request.action == "write") {
            require(before == backup && written == null)
            fun refused(reason: String) = buildJsonObject { put("error", reason) }
            if (hub.uiState.value.capabilities?.canWrite != true) return refused("lab slot is read-only")
            // A playback match alone cannot prove that restore can reproduce every register.
            if (!hub.matches(state, listOf(saved), checkNotNull(epoch), requireExact = true).single())
                return refused(if (state.settings["eq-switch"] == 0) "EQ OFF" else "backup cannot restore exact EQ")
            val floor = app.catalog.record(request.recordId).peq.stored.gainDb.value.min
            val index = saved.bands.indexOfFirst {
                it.enabled && it.type == FilterType.PEAK && it.gainDb - 1.0 >= floor
            }
            if (index < 0) return refused("no active PEAK can be lowered by 1 dB")
            if (request.action == "preflight") return before
            val band = saved.bands[index]
            val cut = band.copy(gainDb = band.gainDb - 1.0)
            send(saved.copy(bands = saved.bands.toMutableList().apply { set(index, cut) }))
        } else {
            require(request.action == "restore" && before == written)
            send(saved)
            restored = true
        }
        val after = read()
        val snapshot = request.snapshot(key, after)
        if (request.action == "write") {
            check(after.fingerprint != state.fingerprint && after.settings == state.settings &&
                after.preampDb == state.preampDb)
            written = snapshot
        } else check(snapshot == original)
        return snapshot
    }
}
