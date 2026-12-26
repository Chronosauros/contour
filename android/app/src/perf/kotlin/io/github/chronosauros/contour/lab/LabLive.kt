package io.github.chronosauros.contour.lab

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Actions that take the DAC as it is now: no backup, no restore. Only [select] and [find] change the slot that plays. */
internal val LIVE_ACTIONS = setOf("look", "select", "find", "send", "settings", "setting")

private const val FIND_MS = 30_000L

@Serializable
internal data class LabSendBand(val type: FilterType, val freq: Double, val gain: Double = 0.0, val q: Double)

/** A null preamp is AUTO, as in a profile of the app. */
@Serializable
internal data class LabSendEq(val bands: List<LabSendBand>, val preamp: Double? = null)

internal class Sent(val result: SendResult?)

private class Refusal(val issues: List<String>, val activeSlot: Int? = null, val slotUnknown: Boolean = false) : Exception()

private fun refuse(reason: String): Nothing = throw Refusal(listOf(reason))

private class Live(val connected: HubState.Connected, val state: DacState, val spec: DeviceEditorSpec,
                   val caps: EffectiveCapabilities) {
    fun copy(state: DacState, caps: EffectiveCapabilities) = Live(connected, state, spec, caps)
}

/** [slot] played [eq] on the connection [epoch]. */
internal class Playing(val epoch: Long, val slot: SlotRef, val eq: DacState)

private fun DacState.soundsLike(other: DacState) = preampDb == other.preampDb && curve() == other.curve()
private fun DacState.curve() = bands.map { listOf(it.type, it.freqHz, it.gainDb, it.q, it.enabled) }

/** A DAC with USER slots that does not say which one plays. */
private fun DacState.unnumbered(record: DeviceRecord) = activeSlot == null && record.slots.user.isNotEmpty()

private fun LabSession.remember(epoch: Long, state: DacState?) {
    playing = state?.activeSlot?.takeIf { it.kind == SlotKind.USER }?.let { Playing(epoch, it, state) }
}

private suspend fun LabSession.connected(request: LabRequest): HubState.Connected {
    val next = hub.state.first { it is HubState.Connected || it is HubState.Error || it is HubState.Ambiguous }
    val connected = next as? HubState.Connected ?: refuse("no single readable DAC")
    if (connected.unit.recordId != request.recordId) refuse("another DAC is connected")
    // The app's last read may know the slot, also by the EQ of an earlier connection. A read that follows here may not.
    connected.dacState?.takeIf { it.activeSlot != null }?.let { remember(connected.epoch, it) }
    return connected
}

/** A fresh read of whatever plays. */
private suspend fun LabSession.current(connected: HubState.Connected): Live {
    val state = ReadFlow(hub).read(connected.epoch)
    val caps = hub.uiState.value.capabilities ?: refuse("no capabilities")
    val spec = app.editors.find(connected.unit.recordId, connected.unit.routeId, caps.readOnly)
        ?: refuse("no DAC page for this record")
    return Live(connected, state, spec, caps)
}

/** The DAC on the slot of [request], or a refusal that says what plays. */
private suspend fun LabSession.connect(request: LabRequest): Live {
    val record = app.catalog.record(request.recordId)
    val slot = request.target(record)
    val connected = connected(request)
    var live = current(connected)
    // The same EQ on the same connection is the slot this session knows. Selecting it again is the app's tap on it.
    val known = playing?.takeIf { it.epoch == connected.epoch && it.eq.soundsLike(live.state) }?.slot
    if (live.state.unnumbered(record) && known == slot && live.caps.canSelect) {
        tap(slot, connected)
        val read = live.state
        val selected = checkNotNull((hub.state.value as? HubState.Connected)?.dacState)
        // The answer to a selection holds the EQ only.
        live = live.copy(selected.copy(settings = read.settings, settingNotes = read.settingNotes), checkNotNull(hub.uiState.value.capabilities))
    }
    val active = live.state.activeSlot
    // The host of a DAC with several USER slots asks again with the one that plays.
    if (active != slot) throw Refusal(listOf("lab slot is not the active slot"), active?.index ?: known?.index,
        slotUnknown = live.state.unnumbered(record) && known == null)
    remember(connected.epoch, live.state)
    return live
}

/** The selection of a tap on a slot of the app: guarded, read back, no EQ is written. */
private suspend fun LabSession.tap(slot: SlotRef, connected: HubState.Connected): VerificationResult =
    hub.slots.selectSlot(slot, connected.epoch, explicitUserAction = true).also {
        remember(connected.epoch, (it as? VerificationResult.Verified)?.state)
    }

/** The same calls as the app: fit, plan, WriteGuard, pacing and read-back are the session's own. */
internal suspend fun LabSession.live(request: LabRequest): JsonObject {
    val started = app.clock.nowMs()
    fun reply(result: String, more: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("action", request.action)
        put("result", result)
        more()
        put("ms", app.clock.nowMs() - started)
    }
    fun refused(issues: List<String>, code: String? = null, activeSlot: Int? = null, slotUnknown: Boolean = false) = reply("refused") {
        put("verified", false)
        put("issues", JsonArray(issues.map(::JsonPrimitive)))
        code?.let { put("code", it) }
        activeSlot?.let { put("activeSlot", it) }
        if (slotUnknown) put("slotUnknown", true)
    }
    return try {
        when (request.action) {
            "look" -> look(request, ::reply)
            "select" -> select(request, ::reply)
            "find" -> find(request, ::reply)
            "send" -> send(request, connect(request), ::reply) { refused(it) }
            "settings" -> connect(request).let { live ->
                reply("ok") { put("rows", JsonArray(rows(live.spec, live.state, live.caps).map { it.json() })) }
            }
            else -> setting(request, connect(request), ::reply)
        }
    } catch (refusal: Refusal) {
        refused(refusal.issues, activeSlot = refusal.activeSlot, slotUnknown = refusal.slotUnknown)
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        // Only our own refusal text and enum names leave the phone, never another exception's text.
        if (error is WriteRefusedException) refused(listOfNotNull(error.message), error.code.name)
        else reply("error") {
            put("verified", false)
            put("failure", SessionFailure.from(error).code.name)
        }
    }
}

private fun JsonObjectBuilder.slot(key: String, slot: SlotRef?) = put(key, slot?.let {
    buildJsonObject {
        put("index", it.index)
        put("kind", it.kind.name)
    }
} ?: JsonNull)

/** What the DAC answers now, whatever slot plays and also when it does not say which. Nothing is selected or written. */
private suspend fun LabSession.look(
    request: LabRequest, reply: (String, JsonObjectBuilder.() -> Unit) -> JsonObject,
): JsonObject {
    val connected = connected(request)
    val live = current(connected)
    val state = live.state
    val known = playing?.takeIf { it.epoch == connected.epoch && it.eq.soundsLike(state) }?.slot
    return reply("ok") {
        slot("playing", state.activeSlot ?: known)
        put("slotUnknown", state.unnumbered(app.catalog.record(request.recordId)) && known == null)
        put("eq", state.eqJson())
        put("rows", JsonArray(rows(live.spec, state, live.caps).map { it.json() }))
    }
}

/** Puts the DAC on the USER slot of [request], as a tap on it does. A Moondrop gen 1 cable wakes on its preset 1 and keeps the choice in RAM. */
private suspend fun LabSession.select(
    request: LabRequest, reply: (String, JsonObjectBuilder.() -> Unit) -> JsonObject,
): JsonObject {
    val connected = connected(request)
    val before = current(connected)
    if (!before.caps.canSelect) refuse("this DAC has no slot to select")
    val verdict = tap(request.target(app.catalog.record(request.recordId)), connected)
    return moved(before.state, (hub.state.value as? HubState.Connected)?.dacState, name(verdict), reply) {
        outcome(verdict)
    }
}

/** The app's own search for the number of the slot that plays: it reads the USER slots and returns to the one with the EQ of the first read. */
private suspend fun LabSession.find(
    request: LabRequest, reply: (String, JsonObjectBuilder.() -> Unit) -> JsonObject,
): JsonObject {
    val connected = connected(request)
    val live = current(connected)
    val before = live.state
    if (!before.unnumbered(app.catalog.record(request.recordId))) refuse("the DAC says which slot plays")
    // The search selects slots, so a read-only USB identity gets none.
    if (!live.caps.canSelect) refuse("this DAC takes no selection here")
    val quiet = quiet ?: refuse("no slot search in this session")
    quiet.value = true
    val found = try {
        withTimeoutOrNull(FIND_MS) {
            hub.uiState.first { ui ->
                val now = ui.hub as? HubState.Connected
                now?.epoch != connected.epoch || now.dacState?.activeSlot != null && (ui.scan as? SlotScanState.Reading) == null
            }
        }
    } finally {
        quiet.value = false
    }
    val state = (found?.hub as? HubState.Connected)?.takeIf { it.epoch == connected.epoch }?.dacState
        ?: refuse("the slot that plays was not found")
    remember(connected.epoch, state)
    return moved(before, state, "verified", reply) { put("verified", true) }
}

private fun moved(before: DacState, after: DacState?, result: String, reply: (String, JsonObjectBuilder.() -> Unit) -> JsonObject,
                  more: JsonObjectBuilder.() -> Unit) = reply(result) {
    more()
    slot("from", before.activeSlot)
    slot("playing", after?.activeSlot)
    // False after a move to another bank, and when no bank held the EQ of the first read.
    put("sameEq", after != null && after.soundsLike(before))
}

private suspend fun SendResult.verdictOrNull(): VerificationResult? = when (this) {
    is SendResult.Rejected -> throw Refusal(issues)
    SendResult.SkippedIdentical -> null
    is SendResult.Completed -> verification
    is SendResult.AwaitingReturn -> awaitVerification()
}

/** Null is the session's SkippedIdentical: the DAC already held it and nothing was written. */
private fun JsonObjectBuilder.outcome(verdict: VerificationResult?) {
    put("verified", verdict == null || verdict is VerificationResult.Verified)
    put("written", verdict != null)
    when (verdict) {
        is VerificationResult.Mismatch -> put("problem", verdict.reason)
        is VerificationResult.NotConfirmed -> {
            put("problem", verdict.reason)
            put("kind", verdict.kind.name)
        }
        else -> Unit
    }
}

private fun name(verdict: VerificationResult?) = when (verdict) {
    null -> "identical"
    is VerificationResult.Verified -> "verified"
    is VerificationResult.Mismatch -> "mismatch"
    is VerificationResult.NotConfirmed -> "not_confirmed"
    VerificationResult.UnverifiedTempRam -> "unverified_ram"
}

private suspend fun LabSession.send(
    request: LabRequest, live: Live,
    reply: (String, JsonObjectBuilder.() -> Unit) -> JsonObject, refused: (List<String>) -> JsonObject,
): JsonObject {
    val eq = requireNotNull(request.eq)
    if (!live.caps.canWrite) refuse("lab slot is read-only")
    val profile = Profile("lab", "", bands = eq.bands.mapIndexed { i, b -> Band("lab-$i", b.type, b.freq, b.gain, b.q) },
        preampDb = eq.preamp, createdAt = 0, updatedAt = 0)
    // HOLD TO SEND fits the profile to the DAC first and says when it changed the bands.
    val out = DeviceFit.forSend(live.spec, profile)
    if (out is DeviceFit.Out.Refused) return refused(out.issues)
    val wire = out.profile.forDeviceWrite() ?: refuse("Non-finite profile")
    val slot = checkNotNull(live.state.activeSlot)
    val verdict = app.send.send(wire, slot, live.connected.epoch, explicitUserAction = true).verdictOrNull()
    val after = when (verdict) {
        null -> live.state
        is VerificationResult.Verified -> verdict.state
        is VerificationResult.Mismatch -> verdict.readBack
        else -> (hub.state.value as? HubState.Connected)?.dacState
    }
    (hub.state.value as? HubState.Connected)?.let { remember(it.epoch, after) }
    return reply(name(verdict)) {
        outcome(verdict)
        put("fit", when (out) {
            is DeviceFit.Out.AsIs -> "as_is"
            is DeviceFit.Out.EnabledOnly -> "enabled_only"
            else -> "simplified"
        })
        if (out !is DeviceFit.Out.AsIs) put("sent", Json.encodeToJsonElement(LabSendEq(
            wire.bands.map { LabSendBand(it.type, it.freqHz, it.gainDb, it.q) }, wire.preampDb)))
        after?.let { put("state", request.base().snapshot(unitKey(it.unit), it)) }
    }
}

private class Row(val spec: EditorSetting, val value: Int?, val note: String?, val max: Int,
                  val writable: Boolean, val quiet: Boolean, val needsSlot: Boolean = false) {
    fun accepts(v: Int) = when (spec.kind) {
        EditorKind.TOGGLE -> v == 0 || v == 1
        EditorKind.CHOICE -> v in spec.options.indices
        EditorKind.LEVEL, EditorKind.BALANCE -> v in low..max && (v - spec.min) % spec.step == 0
    }

    /** A balance row runs from -max to max, as the slider of the DAC page does. */
    private val low get() = if (spec.kind == EditorKind.BALANCE) -max else spec.min

    fun json() = buildJsonObject {
        put("id", spec.id)
        put("label", spec.label)
        put("kind", spec.kind.name)
        value?.let { put("value", it) }
        note?.let { put("note", it) }
        if (spec.options.isNotEmpty()) put("options", JsonArray(spec.options.map(::JsonPrimitive)))
        if (spec.kind == EditorKind.LEVEL || spec.kind == EditorKind.BALANCE) {
            put("min", low)
            put("max", max)
            put("step", spec.step)
            if (spec.unit.isNotEmpty()) put("unit", spec.unit)
        }
        put("writable", writable)
        if (quiet) put("quiet", true)
        // Writable once the DAC is on a slot whose number is known.
        if (needsSlot) put("needsSlot", true)
    }
}

/** The rows of the DAC page, filtered and enabled as SessionSettings does it for the app. */
private fun rows(spec: DeviceEditorSpec, state: DacState, caps: EffectiveCapabilities): List<Row> {
    val alternate = state.unit.routeId == "usb-hid-uac1"
    val values = spec.settings.mapNotNull { row -> state.settings[row.key]?.let { row.id to it } }.toMap()
    val listed = listOfNotNull(spec.takeIf { it.takesVolumeTrim }?.volumeRow()) + spec.settings
    val rows = listed.filter { row ->
        val value = values[row.id]
        if (row.id == EditorSetting.USB_MODE || row.id == "uac")
            return@filter value?.let(row.options::getOrNull) != null
        if (row.readOnly && spec.record.settings.none { it.id == row.key } && value == null &&
            state.settingNotes[row.key] == null) return@filter false
        when (row.id) {
            "game" -> alternate && values["usb-mode"] == 1
            "upsampling" -> !alternate && values["usb-mode"] != 1
            else -> true
        }
    }.map { row ->
        // MAX VOLUME is no session setting: the app applies it inside a send.
        val setting = caps.settings.singleOrNull { it.spec.id == row.key }
        val offered = row.id != EditorSetting.TRIM && row.writeEnabled && !row.readOnly
        Row(row, values[row.id], state.settingNotes[row.key], row.maxFor { values[it] },
            writable = offered && setting?.writable == true,
            quiet = row.quietWrite || setting?.quietAudioRequired == true,
            needsSlot = offered && !caps.readOnly && setting?.writable == false && setting.spec.storedWritable.value &&
                state.unnumbered(spec.record))
    }
    // Text-only readings (USB mode, firmware) are status rows of the page.
    val status = state.settingNotes.filterKeys { key -> rows.none { it.spec.key == key } }.map { (key, note) ->
        Row(EditorSetting(key, key, EditorKind.CHOICE, readOnly = true), state.settings[key], note, 0,
            writable = false, quiet = false)
    }
    return rows + status
}

private suspend fun LabSession.setting(
    request: LabRequest, live: Live, reply: (String, JsonObjectBuilder.() -> Unit) -> JsonObject,
): JsonObject {
    val id = requireNotNull(request.id)
    val value = requireNotNull(request.value)
    val rows = rows(live.spec, live.state, live.caps)
    val row = rows.singleOrNull { it.spec.id == id } ?: refuse("no such row on this DAC page")
    if (!row.writable) refuse("row is not writable")
    if (!row.accepts(value)) refuse("value outside the row's options or range")
    // The two questions the app asks before the write.
    val off = live.spec.switchesOff(id, value)?.takeIf { other -> rows.any { it.spec.id == other && it.value == 1 } }
    if (!request.confirmed && off != null) refuse("confirmation required: this switches off $off")
    if (!request.confirmed && row.spec.confirmRestart) refuse("confirmation required: the DAC restarts")
    suspend fun write() = Sent(hub.settings.write(row.spec.key, value, expectedEpoch = live.connected.epoch,
        explicitUserAction = true, quietAudioConfirmed = row.quiet))
    val sent = (if (row.quiet && !request.simulated) quietly { write() } else write())
        ?: refuse("the phone could not be made quiet, nothing sent")
    val verdict = checkNotNull(sent.result).verdictOrNull()
    // A fresh read, so coupled rows and the value the DAC holds now are what the DAC says.
    val after = (hub.state.value as? HubState.Connected)?.let { ReadFlow(hub).read(it.epoch) }
    return reply(name(verdict)) {
        outcome(verdict)
        put("id", id)
        put("value", value)
        after?.settings?.get(row.spec.key)?.let { put("readBack", it) }
        if (row.quiet && !request.simulated) put("mediaMutedForWrite", true)
    }
}
