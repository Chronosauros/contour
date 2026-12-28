package io.github.chronosauros.contour.model

import android.content.Context
import androidx.compose.runtime.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.ContourAppContainer
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.text
import io.github.chronosauros.contour.usb.TestWatch
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

enum class Link { NO_DAC, NEEDS_PERMISSION, CONNECTED }

/** Process-owned Compose projection. The hub, including its scope and journal, outlives every screen. */
class AppSession internal constructor(
    internal val app: ContourAppContainer,
    internal val model: AppModel,
    internal val scope: CoroutineScope,
    context: Context? = null,
    val isSimulated: Boolean = false,
    internal val planner: CoroutineDispatcher = Dispatchers.Default,
) {
    internal val hub get() = app.hub
    internal val profiles = SessionProfiles(hub, context?.getSharedPreferences("slot_records", 0), isSimulated, planner)
    internal val trims = VolumeTrims(context.takeUnless { isSimulated })
    internal val actions = SessionActions(this, context)
    val settings = SessionSettings(this, context)
    val reset = ResetActions(this)
    val sender = Sender(model, this, scope)
    val editor = DacEditor(model, this)
    val follower = SlotFollower(this)

    var state by mutableStateOf(hub.uiState.value)
        private set
    val caps get() = state.capabilities
    val connected get() = state.hub as? HubState.Connected
    val connectionEpoch get() = connected?.epoch ?: -1L
    var snapshot by mutableStateOf<DacRead?>(null)
        private set
    var protocol by mutableStateOf(model.editors.default)
        private set
    var record by mutableStateOf<DeviceRecord?>(null)
        private set
    var addedDac by mutableStateOf<AddedDac?>(null)
        private set
    var onPermission: ((AttachedEndpoint) -> Unit)? = null
        set(value) {
            field = value
            requestReplugPermission()
        }
    private val requested = mutableSetOf<PhysicalEndpointId>()

    internal fun requestReplugPermission() {
        val ask = onPermission ?: return
        val e = permission ?: return
        if (e.transport != TransportKind.USB_HID || e.id in requested) return
        val wait = state.hub as? HubState.AwaitingReturn
        // Android may withhold the product name until the grant. Limit automatic
        // requests to the planned USB identities. The hub still verifies the return.
        val expected = wait != null && wait.departure.returnsAs.any {
            it.recordId == wait.unit.recordId && (e.vid to e.pid) in it.usbIds
        }
        val pending = app.pendingAdded(e)
        if (expected || pending != null && (verifyingSave && pending == addedDac ||
                TestWatch.awaitsReplug(TestWatch.Id(pending.vid, pending.pid, pending.name)))) {
            requested.add(e.id)
            ask(e)
        }
    }
    var picking by mutableStateOf(false)
        private set
    private var pendingInspection: PhysicalEndpointId? = null
    var inspected by mutableStateOf<DacState?>(null)
        private set
    var interruptedSend by mutableStateOf<UiText?>(null)
        private set
    var interruptedReadAgain by mutableStateOf(false)
        private set
    fun dismissInterruptedSend() {
        interruptedSend = null
        interruptedReadAgain = false
    }

    internal fun interrupted(reason: UiText, revision: Long) {
        interruptedSend = reason
        interruptedReadAgain = snapshot != null && state.readRevision > revision
    }

    private var refusedName by mutableStateOf<String?>(null)
    val bluetoothRefusedName get() = refusedName?.takeIf {
        state.hub == HubState.Disconnected || state.hub is HubState.Error
    }
    val permission get() = (state.hub as? HubState.NeedsPermission)?.endpoint ?:
        (state.hub as? HubState.AwaitingReturn)?.needsPermission
    val verifyingSave get() = state.hub is HubState.AwaitingReturn
    val tapToConnect get() = bluetoothRefusedName != null || permission != null || state.hub is HubState.Ambiguous || state.hub is HubState.Error
    val link get() = when {
        tapToConnect -> Link.NEEDS_PERMISSION
        state.hub == HubState.Disconnected -> Link.NO_DAC
        else -> Link.CONNECTED
    }
    val viaBluetooth get() = connected?.unit?.routeId == "bt-rfcomm" || permission?.transport == TransportKind.BT_RFCOMM
    val connecting get() = state.hub is HubState.Connecting
    /** The DAC plays a bank it will leave again, so it is not safe to unplug yet. */
    val scanning get() = state.busy == BusyKind.SCAN || (state.scan as? SlotScanState.Reading)?.away == true
    private val following get() = follower.wanted != null
    val transferring get() = connecting || following || state.busy in setOf(BusyKind.SELECT, BusyKind.RENAME, BusyKind.READ, BusyKind.VERIFY)
    /** A transfer that writes no EQ or name: the connect read, READ and a slot switch. The read-back of a write is still part of that write. */
    val reading get() = (connecting || following || state.busy == BusyKind.READ || state.busy == BusyKind.SELECT) &&
        sender.sendingId == null && !settings.pending && !reset.running
    val busy get() = state.busy != null || connecting || verifyingSave || settings.pending ||
        actions.active || reset.running || sender.sendingId != null || sender.abBusy || following
    /** Another slot can be tapped while the DAC still follows the last tap, and while it reads on its own. */
    val canTapSlot get() = if (following) (state.busy == null || state.busy == BusyKind.SELECT) && !verifyingSave &&
        !settings.pending && !actions.active && !reset.running && sender.sendingId == null && !sender.abBusy else !busy
    val error get() = if (bluetoothRefusedName == null) state.failure?.text(abDeviceName) else null
    internal val abDeviceName get() = record?.name?.takeUnless {
        snapshot?.bands?.any { b -> b.enabled && b.type.isPass } == true
    }
    val requiresWatch get() = caps?.requiresTesterWatch == true
    val abBypassed get() = (state.ab as? AbState.Active)?.playingB == true
    val slotPicker get() = caps?.canSelect == true && pickerSlots.size > 1
    // Rename and remember a destination only in USER slots. A tap can also show a factory preset.
    private val userSlots get() = caps?.slots?.user?.sorted().orEmpty()
    private val presetSlots get() = caps?.selectablePresets.orEmpty()
    val pickerSlots get() = (presetSlots + userSlots).sorted()
    val slotLabels get() = caps?.slots?.labels.orEmpty()
    // Some banks retain the manufacturer's own names on the wire and use ledger labels in Tune.
    val localNames get() = caps?.slots?.namesMode != NamesMode.APP && snapshot?.raw?.localNameKey != null
    val slotNames get() = localNames || caps?.slots?.namesMode == NamesMode.DEVICE
    internal fun bankKey(s: DacRead): String? {
        val unit = s.raw.unit
        val identity = if (unit.serial == null) "" else app.usb?.endpoints
            ?.singleOrNull { it.serial == unit.serial }?.localUnitKey ?: return null
        return "${if (isSimulated) "sim:" else ""}${unit.recordId}:${unit.routeId}:$identity"
    }

    val playingSlot get() = snapshot?.raw?.activeSlot?.takeIf { it.kind == SlotKind.USER }?.index
    val playingPreset get() = snapshot?.raw?.activeSlot?.takeIf { it.kind == SlotKind.STOCK }?.index
        ?.takeIf { it in presetSlots }
    // The preset this connection found playing. Only that one keeps the remembered destination, shown by the pill.
    // A preset tapped here, or reached later, takes the pill and gives HOLD TO SEND none (CHOOSE A SLOT, as in 1.9.12).
    private var foundPreset by mutableStateOf<Int?>(null)
    private var awaitsFirstPreset = false
    internal fun leaveFoundPreset() { foundPreset = null }
    private fun destinationKey(s: DacRead): String? =
        if (slotPicker && !s.raw.unit.serial.isNullOrBlank()) bankKey(s) else null

    internal fun rememberDestination(s: DacRead) {
        val slot = playingSlot?.takeIf { it in userSlots } ?: return
        if (snapshot === s && !s.raw.slotInferred) destinationKey(s)?.let { profiles.rememberDestination(it, slot) }
    }

    private fun rememberedDestination(s: DacRead): Int? {
        val c = caps ?: return null
        if (c.readOnly || !c.slots.isStock(s.raw.activeSlot) || s.raw.slotInferred) return null
        if (c.settings.any { it.spec.id == EditorSetting.UPSAMPLING } &&
            s.raw.settings[EditorSetting.UPSAMPLING] != 0) return null
        val route = s.target.record.transports.singleOrNull { it.kind == TransportKind.USB_HID } ?: return null
        if ("write" in route.platformLimits["android"].orEmpty()) return null
        return destinationKey(s)?.let(profiles::destination)?.takeIf {
            it in c.slots.user && it !in c.slots.stock && it !in c.slots.bypass
        }
    }

    val chosenSlot get() = if (!slotPicker) null
        else follower.wanted ?: slotPill(playingSlot, playingPreset, foundPreset) { snapshot?.let(::rememberedDestination) }
    val destinationActive get() = playingSlot != null && snapshot != null
    private val customSlot get() = caps?.takeIf { it.canSelect && !it.readOnly }
        ?.slots?.customDestination(snapshot?.raw?.activeSlot)
    val readOnly get() = caps?.readOnly == true || (destinationActive && caps?.canWrite == false) ||
        (snapshot != null && !destinationActive && !slotPicker && customSlot == null)
    val nameLength get() = protocol.nameLength
    val localSlotTitle get() = if (localNames) playingSlot?.let(::slotName) else null
    val presetLabel get() = snapshot?.raw?.settings?.get("preset")?.let { index ->
        slotLabels[index] ?: settings.rows.firstOrNull { it.id == "preset" }?.options?.getOrNull(index)
    }?.uppercase()
    val alternateBank get() = connected?.unit?.routeId == "usb-hid-uac1"
    // The pill can sit on a preset. A preset is never where EQ goes.
    fun destinationSlot() = (playingSlot ?: chosenSlot ?: customSlot)?.takeUnless { it in presetSlots }
    fun canRenameSlot(slot: Int) = caps?.canRename == true && slot in userSlots && nameLength > 0
    fun slotName(slot: Int): String? {
        val raw = snapshot?.raw
        val stored = ledger?.takeIf { it.recordId == raw?.unit?.recordId && it.routeId == raw.unit.routeId }
        val stamp = stored?.fingerprints?.get(slot)
        val valid = raw?.activeSlot?.index != slot || stamp == null ||
            stamp == raw.fingerprint || stamp == raw.localNameKey
        return raw?.slotNames?.get(slot)?.takeIf { it.isNotBlank() }
            ?: stored?.names?.get(slot)?.takeIf { valid } ?: slotLabels[slot]
    }
    fun holds(slot: Int, profile: Profile) =
        // A slot the DAC just reached was recorded with this very read, so its memory answers until the comparison does.
        if (slot != (playingSlot ?: playingPreset) || snapshot?.let { profiles.compared(it, profile) } == false)
            profiles.bankHolds(slot, profile)
        else sender.isOnDac(profile)
    /** What [slot] held when this phone last read it on this DAC. */
    internal fun remembered(slot: Int) = profiles.bank(slot)
    /** The slot whose EQ is on its way: read in the background, or tapped before anything was known about it. */
    val loadingSlot get() = (state.scan as? SlotScanState.Reading)?.slot
        ?: follower.wanted?.takeIf { it in userSlots && remembered(it) == null }
    /** The connection whose slot names have made their entrance. They do it once, when a DAC was just plugged in. */
    internal var slotsSeen = -1L
    /** The curve [slot] is known to hold, for the moment it arrives. */
    fun slotBands(slot: Int): List<Band>? =
        (if (slot == playingSlot) snapshot else remembered(slot))?.bands
    internal val libraryProfiles get() = model.profiles.flatMap { listOf(it, model.savedProfile(it)) }
    fun sendIssues(profile: Profile) = caps?.uac2Control?.let {
        listOf("${protocol.caps.name} takes an EQ only in UAC 2.0: set UAC version to UAC 2.0 in $it")
    } ?: DeviceFit.blockIssues(protocol, profile)
    fun blockLabel(issues: List<String>) = UiText.Core(DeviceFit.blockLabel(issues))
    private var ledger by mutableStateOf<SlotLedger?>(null)
    private var lastEpoch: Long? = null
    private var lastReadTarget: DeviceEditorSpec? = null
    private var firstRead: DacRead? = null
    private var comparison: Job? = null
    private var bankComparison: Job? = null

    init {
        app.usb?.onPermissionDenied = { id ->
            if (pendingInspection == id) pendingInspection = null
        }
        app.bt?.let { host -> scope.launch { host.refusedDeviceName.collect { refusedName = it } } }
        scope.launch { hub.uiState.collect { present(it) } }
        scope.launch {
            snapshotFlow { libraryProfiles to model.loading }
                .collectLatest { (_, loading) -> if (!loading) compare() }
        }
    }

    /** Called after an operation too, since its receipt can arrive before the Main collector. */
    internal fun present(next: SessionUiState = hub.uiState.value) {
        val prior = state
        state = next
        sender.waitForPerson(permission != null)
        val h = next.hub
        if (h !is HubState.Ambiguous) closePicker()
        if (h !is HubState.Ambiguous || (prior.hub as? HubState.Ambiguous)?.endpoints != h.endpoints)
            inspected = null
        pendingInspection?.let { id ->
            val endpoint = (h as? HubState.Ambiguous)?.endpoints?.singleOrNull { it.id == id }
            if (endpoint == null) pendingInspection = null
            else if (endpoint.permitted) inspect(endpoint)
        }
        val unit = when (h) {
            is HubState.Connected -> h.unit
            is HubState.Connecting -> h.unit
            is HubState.AwaitingReturn -> h.unit
            else -> null
        }
        val id = unit?.recordId ?: permission?.let(::entry)?.id
        val restricted = next.capabilities?.readOnly ?: (permission?.uac2Audio == false)
        val spec = id?.let { app.editors.find(it, unit?.routeId ?: "usb-hid", restricted) }
        if (spec == null) protocol = model.editors.default
        else if (protocol.record != spec.record || protocol.routeId != spec.routeId) protocol = spec
        record = spec?.record
        addedDac = record?.let { app.addedDac(it.id) }
        model.protocol = protocol
        if (record != null) model.importTarget = protocol
        val newConnection = h is HubState.Connected && lastEpoch != h.epoch
        if (h is HubState.Connected && newConnection) {
            lastEpoch = h.epoch
            awaitsFirstPreset = true
            requested.clear()
            ledger = runCatching { app.stores.ledger.read(h.unit.recordId, h.unit.routeId) }.getOrNull()
            h.reconciled?.let {
                if (it is VerificationResult.Verified) dismissInterruptedSend()
                else interrupted(it.text(), prior.readRevision)
            }
        }
        (next.scan as? SlotScanState.Complete)?.ledger?.let { ledger = it }
        if (h is HubState.Ambiguous && prior.hub != h)
            h.reconciled?.let { interrupted(it.text(), next.readRevision) }
        if (prior.ab is AbState.Active && (h !is HubState.Connected || newConnection))
            model.abRestoreFailure = UiText.res(R.string.reason_dac_detached)
        val raw = connected?.dacState
        val trim = trims.of(protocol)
        val before = snapshot
        val banks = profiles.remember(next.slotMemory, protocol, trim)
        // The collector can show a send's read-back before the send has noted it, so a changed note is a new read too.
        val underCut = raw != null && profiles.underCut(raw, protocol, trim)
        if (raw != before?.raw || raw != null && (before?.trim != trim || before?.underCut != underCut || newConnection)) {
            snapshot = raw?.let { DacRead(it, protocol, trim, underCut) }
            val s = snapshot
            if (s != null) {
                if (before != null && !newConnection) profiles.carry(before, s)
                val changedBank = lastReadTarget?.let {
                    it.record.id == s.target.record.id && it.routeId != s.target.routeId
                } == true
                lastReadTarget = s.target
                if (awaitsFirstPreset) foundPreset = playingPreset
                else if (playingPreset != foundPreset) foundPreset = null
                awaitsFirstPreset = false
                if ((newConnection || before == null || firstRead === before) && sender.sendingId == null &&
                    (!settings.pending || changedBank) && !reset.running)
                    firstRead = s
                if (s.raw.settings["preset"] != before?.raw?.settings?.get("preset")) {
                    sender.presetRead()
                    if (sender.sendingId == null) firstRead = s
                }
                settings.read(s)
                compare()
            } else {
                firstRead = null
                ledger = null
                settings.clear()
            }
        } else if (banks) compare()
        if (snapshot == null) interruptedReadAgain = false
        else if (interruptedSend != null && next.readRevision > prior.readRevision) interruptedReadAgain = true
        reset.observe(next)
        actions.watch(next)
        requestReplugPermission()
    }

    internal fun compare(force: Boolean = false) {
        val s = snapshot ?: return
        val epoch = connectionEpoch
        comparison?.cancel()
        // Beside the comparison with the DAC, which waits while the DAC is on its way to another slot.
        bankComparison?.cancel()
        bankComparison = scope.launch {
            if (!model.loading && !model.loadError) runCatching { profiles.compareBanks(epoch, libraryProfiles) }
                .onFailure { currentCoroutineContext().ensureActive() }
        }
        comparison = scope.launch {
            if (model.loading) snapshotFlow { model.loading }.first { !it }
            if (model.loadError || snapshot !== s) return@launch
            try {
                profiles.compare(s, epoch, libraryProfiles, force)
                if (firstRead === s && snapshot === s && hub.state.value == connected) {
                    firstRead = null
                    editor.connected(s)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (snapshot === s && connected == hub.state.value) model.notice = Notice(SessionFailure.from(e).code.text())
            }
        }
    }

    internal fun entry(e: AttachedEndpoint): CatalogEntry? {
        val resolver = DeviceResolver(app.catalog)
        return if (e.transport == TransportKind.BT_RFCOMM)
            (resolver.resolveBluetooth(e.name, e.sdpUuid, app.channel) as? BtResolution.Matched)?.entry
        else (hub.overlay.resolveUsb(e) as? UsbResolution.Matched)?.entry
    }

    fun connect(): Boolean {
        permission?.let { onPermission?.invoke(it); return true }
        if (state.hub is HubState.Ambiguous) { picking = true; return true }
        if (busy) return false
        if (connected != null) read() else {
            app.usb?.refresh()
            app.bt?.retry()
            refusedName = app.bt?.refusedDeviceName?.value
        }
        return true
    }

    fun closePicker() {
        picking = false
        pendingInspection = null
    }

    fun inspect(endpoint: AttachedEndpoint) {
        val selection = state.hub as? HubState.Ambiguous ?: return
        if (!picking || endpoint !in selection.endpoints) return
        pendingInspection = null
        if (!endpoint.permitted) {
            val ask = onPermission ?: return
            if (endpoint.transport == TransportKind.USB_HID) pendingInspection = endpoint.id
            ask(endpoint)
            return
        }
        actions.run {
            inspected = null
            val read = hub.readSelected(endpoint.id, selection.epoch)
            if ((hub.state.value as? HubState.Ambiguous)?.endpoints == selection.endpoints) inspected = read
        }
    }

    fun read() {
        val epoch = connectionEpoch
        if (epoch >= 0 && !busy && !abBypassed) actions.run { ReadFlow(hub).read(epoch) }
    }

    fun renameSlot(slot: Int, name: String) {
        if (!canRenameSlot(slot) || busy || abBypassed || name.isBlank() ||
            name != sanitizedSlotName(name, nameLength)) return
        val epoch = connectionEpoch
        actions.run {
            val result = hub.slots.rename(SlotRef(slot, SlotKind.USER), name, epoch, explicitUserAction = true)
            if (result !is VerificationResult.Verified) model.notice = Notice(hub.uiState.value.failure?.text() ?: result.text())
        }
    }
}

internal fun sanitizedSlotName(text: String, length: Int) =
    Families.sanitizeSlotName(text, length)

/** The pill: the USER slot playing, else a preset tapped or reached after connect, else the remembered USER
 * destination, else the preset playing. */
internal fun slotPill(playing: Int?, preset: Int?, found: Int?, remembered: () -> Int?): Int? =
    playing ?: preset?.takeIf { it != found } ?: remembered() ?: preset

// HOLD can select the sole USER bank without claiming that it is already playing.
internal fun SlotSpec.customDestination(active: SlotRef?): Int? =
    if (isStock(active) || active?.kind == SlotKind.BYPASS && active.index in bypass) user.singleOrNull()
    else null
