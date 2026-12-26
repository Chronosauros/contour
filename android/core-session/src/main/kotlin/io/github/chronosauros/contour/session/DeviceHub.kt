package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val SAVING = setOf(BusyKind.SEND, BusyKind.SETTING, BusyKind.RENAME, BusyKind.SELECT, BusyKind.RESET)

/** One application hub. Ordered bus snapshots never wait for transport pauses. */
class DeviceHub(
    private val catalog: DeviceCatalog,
    private val channel: ReleaseChannel,
    internal val platform: String,
    private val opener: LinkOpener,
    private val clock: Clock,
    store: JournalStore,
    scope: CoroutineScope,
    ledgerStore: LedgerStore = MemoryLedgerStore(),
    backupStore: BackupStore = MemoryBackupStore(),
    abOptInStore: AbOptInStore = MemoryAbOptInStore(),
    private val additionalWatch: (AttachedEndpoint) -> Boolean = { false },
    /** True while nothing plays on the host. Without it the first read is complete and nothing is read in the background. */
    quiet: StateFlow<Boolean>? = null,
    ramNotes: RamNoteStore = MemoryRamNoteStore(),
) {
    internal val runner = SessionRunner(scope)
    private val selection = EndpointSelection(catalog, channel)
    private val session = SessionLifecycle()
    val state = session.display.asStateFlow()
    internal val ui = SessionPresentation()
    val uiState = ui.state
    val settings = SettingsQueue(this)
    val slots = SlotScanFlow(this, ledgerStore)
    internal val background = quiet?.let { BackgroundReads(this, it) }
    val ab = AbFlow(this, abOptInStore)
    val reset = ResetFlow(this, backupStore)
    val probe = ProbeFlow(this, catalog, channel, opener)
    val testerWatch = TesterWatchFlow(this)
    internal val journal = PendingWriteJournal(store, clock)
    private var endpoints = emptyList<AttachedEndpoint>()
    internal val ram = RamNotes(ramNotes)
    /** The connected DAC's RAM may hold B or a part of it, so what was read from it must not be sent to be saved. */
    val unsavedRam get() = session.connected?.guard?.unsavedRam != null

    internal val connection get() = session.connected
    internal fun attached(endpoint: AttachedEndpoint) = endpoint in endpoints

    private fun display(next: HubState, fresh: Boolean = true) {
        val read = (next as? HubState.Connected)?.dacState
        val caps = read?.let {
            val c = checkNotNull(session.connected)
            val effective = EffectiveCapabilities.of(c, it, channel, platform, reset, ram.preampUnsure(c, it))
            if (additionalWatch(c.candidate.endpoint)) effective.copy(requiresTesterWatch = true) else effective
        }
        val code = when (next) {
            is HubState.Ambiguous -> FailureCode.AMBIGUOUS
            is HubState.NeedsPermission -> FailureCode.PERMISSION_REQUIRED
            is HubState.AwaitingReturn -> next.needsPermission?.let { FailureCode.PERMISSION_REQUIRED }
            else -> null
        }
        settings.changed(next)
        session.display.value = next
        ui.value = ui.value.copy(hub = next, capabilities = caps,
            readRevision = ui.value.readRevision + if (read == null || !fresh) 0 else 1,
            failure = code?.let { SessionFailure(it) } ?: ui.value.failure)
        if (next is HubState.Ambiguous && next.reconciled != null)
            ui.value = ui.value.copy(verification = next.reconciled)
    }

    val overlay get() = selection.overlay.value
    suspend fun onEndpointsChanged(endpoints: List<AttachedEndpoint>, devices: RuntimeDeviceOverlay? = null) {
        val snapshot = endpoints.toList()
        runner.observe {
            if (devices != null) {
                require(devices.catalog === catalog && devices.channel == channel)
                selection.overlay.value = devices
            }
            ram.observe(this.endpoints, snapshot)
            this.endpoints = snapshot
            session.observe(snapshot)
            val next = selection.choose(snapshot)
            probe.observe(snapshot, next)
            testerWatch.observe(next, snapshot)
            update()
        }
    }

    suspend fun close() = runner.observe {
        endpoints = emptyList()
        ram.close()
        probe.observe(emptyList(), Selection.None)
        testerWatch.invalidate()
        abandon("Session closed")
        disconnect()
        display(HubState.Disconnected)
    }

    internal suspend fun <T> run(
        expectedEpoch: Long, kind: BusyKind = BusyKind.READ, operation: suspend (Connection) -> T,
    ): T {
        val approved = (state.value as? HubState.Connected)?.dacState
        return try { runner.run(expectedEpoch) {
            val active = session.connected ?: stale()
            if (session.pending != null || state.value !is HubState.Connected) stale()
            ui.during(kind) {
                // A DAC saves all of its RAM with one frame, so nothing that may save leaves while B is in it.
                val ab = ui.value.ab
                if (ab is AbState.Active && ab.mode == AbMode.RAM && ab.playingB && kind in SAVING) {
                    refuse(WriteRefusalCode.FINGERPRINT_MISMATCH)
                }
                if (kind == BusyKind.RESET && active.guard.session.reset != null &&
                    !Families.resetPolicy(active.binding.device, channel).offered) {
                    refuse(WriteRefusalCode.PLATFORM_BLOCKED)
                }
                if (kind in setOf(BusyKind.RESET, BusyKind.AB, BusyKind.SELECT, BusyKind.RENAME, BusyKind.SCAN)) {
                    if (approved?.activeSlot != active.current?.activeSlot) refuse(WriteRefusalCode.SLOT_MISMATCH)
                    if (approved?.fingerprint != active.current?.fingerprint) refuse(WriteRefusalCode.FINGERPRINT_MISMATCH)
                }
                operation(active)
            }
        } } finally { background?.wake() }
    }

    /** Plan against the driver's exact last read. planWrite can retain a pending plan,
     * so even a display-only comparison must take the same mutex as a send. */
    suspend fun matches(read: DacState, profiles: List<io.github.chronosauros.contour.core.Profile>,
                        expectedEpoch: Long, requireExact: Boolean = false): List<Boolean> = runner.plan(expectedEpoch) {
        val c = session.connected ?: stale()
        val current = c.current ?: stale()
        if (!current.sameEq(read) || session.pending != null) stale()
        val slot = current.activeSlot
        val preset = !requireExact && current.playback != null && c.binding.device.record.slots.isStock(slot)
        if (slot == null || slot.kind != SlotKind.USER && !preset) return@plan profiles.map { false }
        profiles.map { p ->
            try {
                if (requireExact) c.guard.session.matchesRegisters(p, slot, current)
                else c.guard.session.matchesPlayback(p, slot, current)
            } catch (_: IllegalArgumentException) { false }
        }
    }

    internal fun token(
        connection: Connection, expected: ExpectedState, explicitUserAction: Boolean,
    ): ActionToken {
        if (!explicitUserAction) throw WriteRefusedException(WriteRefusalCode.PLATFORM_BLOCKED, "Gesture required")
        if (connection !== session.connected || session.pending != null) stale()
        runner.checkEpoch(connection.epoch)
        return ActionToken(connection.epoch, connection.unit, expected.slot, expected.fingerprint)
    }

    internal fun publish(connection: Connection, state: DacState?, recovered: VerificationResult? = null) {
        if (connection !== session.connected) stale()
        runner.checkEpoch(connection.epoch)
        check(state == null || state.unit == connection.unit)
        if (state != null) ram.read(connection, state)
        reset.changed(connection, state)
        ab.changed(connection, state)
        connection.current = state
        display(HubState.Connected(connection.epoch, connection.unit, state, recovered))
        if (recovered != null) ui.verdict(recovered, BusyKind.READ)
    }

    /** The same read with more known about it: no verdict and no new revision. */
    internal fun complete(connection: Connection, state: DacState) {
        if (connection !== session.connected) stale()
        runner.checkEpoch(connection.epoch)
        connection.current = state
        display((session.display.value as HubState.Connected).copy(dacState = state), fresh = false)
    }

    /** Nothing a person started is running, waiting or half done. */
    internal fun idle(connection: Connection) = connection === session.connected && session.pending == null &&
        with(ui.value) {
            hub is HubState.Connected && busy == null && ab == AbState.Idle &&
                (reset == ResetState.Idle || reset == ResetState.Invalidated) &&
                testerWatch !is TesterWatchState.AwaitingReplugCheck
        }

    internal fun forgetRead(connection: Connection) {
        if (connection === session.connected && session.pending == null) publish(connection, null)
    }

    private fun disconnect() {
        if (session.target == null) return
        session.release()
        reset.disconnected()
        ab.disconnected()
        ui.value = ui.value.copy(scan = SlotScanState.Idle, slotMemory = emptyMap(), verification = null)
        background?.disconnected()
        runner.retire(Departure.Unplanned)
    }

    /** A user can inspect one physical unit in an ambiguous snapshot. This short-lived
     * session never becomes connected, issues no tokens and cannot confirm a previous write. */
    suspend fun readSelected(id: PhysicalEndpointId, expectedEpoch: Long): DacState = runner.run(expectedEpoch) {
        val choices = state.value as? HubState.Ambiguous ?: stale()
        val endpoint = choices.endpoints.singleOrNull { it.id == id && it.permitted } ?: stale()
        val next = selection.choose(listOf(endpoint)) as? Candidate ?: stale()
        session.opening(next)
        try {
            val bound = next.bind(overlay)
            val read = createConnection(next, expectedEpoch, bound).guard.session.readState()
            currentCoroutineContext().ensureActive()
            check(read.unit == bound.unit)
            read.copy(readOnly = true)
        } finally {
            if (session.target === next) {
                session.release()
                runner.release()
                display(choices.copy(epoch = runner.epoch))
            }
        }
    }

    private fun update() {
        val wait = session.pending
        if (wait != null && observeReturn(wait)) return
        val next = selection.choose(endpoints)
        val previous = state.value
        if (next is Selection.Ambiguous && previous is HubState.Ambiguous && next.endpoints == previous.endpoints)
            return
        if (next == session.target && previous !is HubState.Ambiguous) return
        disconnect()
        when (next) {
            Selection.None -> display(HubState.Disconnected)
            is Selection.Permission -> display(HubState.NeedsPermission(next.endpoint))
            is Selection.Ambiguous -> display(HubState.Ambiguous(
                runner.epoch, next.endpoints, journal.ambiguousReturn()))
            is Candidate -> when {
                next.endpoint.id == session.needsUnplug -> display(HubState.Error(runner.epoch))
                !next.endpoint.permitted -> display(HubState.NeedsPermission(next.endpoint))
                else -> open(next)
            }
        }
    }

    private suspend fun createConnection(next: Candidate, epoch: Long, binding: Families.Binding): Connection {
        val link = runner.open(opener, next.endpoint)
        val wait = session.pending
        val saved = if (wait?.reset != null && wait.confirmed == next.endpoint.id && wait.sawMissing)
            ({ reset.savedCopy(next) }) else null
        val unit = binding.unit
        val record = binding.device.record
        val guard = WriteGuard(Families[next.entry.family], binding.device, link, epoch, unit,
            next.route, platform, next.usb, savedReset = saved,
            registerDeparture = { expectReturn(epoch, it) }, carriedRam = ram.owed(record, unit, next.endpoint),
            owing = { a, b -> ram.owing(unit, next.endpoint, a, b) },
            writing = { ram.writing(record, unit, next.endpoint) })
        return Connection(epoch, next, binding, guard)
    }

    private fun open(next: Candidate, bound: Families.Binding? = null) {
        val epoch = runner.epoch
        val wait = session.pending
        session.opening(next)
        runner.launch {
            try {
                runner.run(epoch) {
                    val binding = bound ?: next.bind(overlay)
                    display(HubState.Connecting(epoch, binding.unit))
                    val connection = createConnection(next, epoch, binding)
                    session.opened(connection)
                    if (wait == null) coldRead(connection) else verifyReturn(wait, connection)
                    slots.connected(connection)
                    background?.connected(connection)
                }
            } catch (failure: Exception) {
                if (epoch == runner.epoch) {
                    val silentUnit = session.connected?.unit?.takeIf {
                        failure is LinkTimeoutException || failure is TimeoutCancellationException
                    }
                    val verdict = if (wait != null && wait.reset == null && silentUnit != null) {
                        VerificationResult.NotConfirmed("No reply after return", NotConfirmedKind.SILENT)
                            .also { settle(wait, it) }
                    } else {
                        abandon("Return could not be verified")
                        null
                    }
                    disconnect()
                    testerWatch.invalidate()
                    display(HubState.Error(epoch))
                    val recovered = if (wait == null && silentUnit != null)
                        journal.silentColdRead(silentUnit, next.endpoint) else verdict
                    ui.value = ui.value.copy(verification = recovered, failure = SessionFailure.from(failure, BusyKind.READ))
                }
                if (failure is CancellationException) throw failure
            }
        }
    }

    private suspend fun coldRead(connection: Connection) = ui.during(BusyKind.READ) {
        val read = ReadFlow(this).read(connection, cold = true)
        testerWatch.coldRead(connection, read)
    }

    private suspend fun verifyReturn(wait: PendingReturn, connection: Connection) {
        check(!wait.expired(clock.nowMs()))
        val resetFlow = wait.reset
        if (resetFlow != null) {
            val read = ui.during(BusyKind.VERIFY) { resetFlow.compare(wait, connection) }
            publishReturn(wait, connection, read)
            settle(wait, result = null)
            return
        }
        val verdict = ui.during(BusyKind.VERIFY) { VerifyAfterReturnFlow.verify(wait, connection) }
        publishReturn(wait, connection, verdict.readBack())
        if (verdict is VerificationResult.Verified)
            testerWatch.verified(connection, verdict.state, wait.previous.setting, wait.previous)
        settle(wait, verdict)
    }

    private suspend fun publishReturn(wait: PendingReturn, connection: Connection, read: DacState?) {
        currentCoroutineContext().ensureActive()
        check(wait === session.pending && !wait.expired(clock.nowMs()))
        publish(connection, read)
    }

    /** Runs synchronously inside WriteGuard before its first persistent frame. */
    internal fun expectReturn(epoch: Long, departure: Departure.Planned, reset: ResetFlow? = null,
                              manual: Boolean = false) {
        runner.checkEpoch(epoch)
        val active = session.connected ?: stale()
        val ignored = endpoints.filter { it.transport == TransportKind.BT_RFCOMM }.map { it.id }.toSet()
        val wait = PendingReturn(active, departure, clock.nowMs(), ignored, reset, manual)
        session.expect(wait)
        ui.value = ui.value.copy(verification = null, scan = SlotScanState.Idle)
        awaiting(wait)
        // The system chooser can cover the manual prompt. Time the read from confirmation.
        if (!manual) startTimer(wait)
    }

    private fun startTimer(wait: PendingReturn) {
        wait.timer = runner.launch {
            delay(wait.departure.withinMs - (clock.nowMs() - wait.startedAtMs))
            if (session.pending === wait) {
                settle(wait, wait.timeout(state.value))
                ui.value = ui.value.copy(failure = SessionFailure(FailureCode.TIMEOUT, BusyKind.VERIFY))
                disconnect()
                update()
            }
        }
    }

    /** The detach and even the next attach can arrive inside the terminal transfer.
     * Defer opening until the previous guard has frozen its verification continuation. */
    internal fun transmitted(connection: Connection, plan: WritePlan.Ready?): Deferred<VerificationResult> {
        val wait = session.pending ?: stale()
        wait.markTransmitted(connection, plan)
        if (wait.reset == null) reset.disconnected()
        ab.disconnected()
        session.departed(wait)
        runner.retire(wait.departure)
        update()
        return wait.result
    }

    /** A rejection also runs normal discovery on the complete snapshot. */
    private fun observeReturn(wait: PendingReturn): Boolean {
        val snapshot = wait.snapshot(endpoints, selection, session.target)
        val observedAt = clock.nowMs()
        when (val decision = wait.decide(snapshot, observedAt)) {
            ReturnDecision.Unchanged -> Unit
            is ReturnDecision.Await -> {
                if (decision.missing) wait.missing()
                awaiting(wait)
            }
            is ReturnDecision.NeedsPermission -> awaiting(wait, decision.endpoint)
            ReturnDecision.ReturnedDuringTx -> wait.returned()
            is ReturnDecision.Verify -> {
                val id = decision.candidate.endpoint.id
                if (wait.manual && wait.confirmed != id) {
                    awaiting(wait, replug = id)
                } else {
                    wait.returned()
                    open(decision.candidate, decision.binding)
                }
            }
            is ReturnDecision.Reject -> {
                // A failed match can cross the deadline. Removal skips matching and samples time once.
                val rejectedAt = if (snapshot.recordPresent) clock.nowMs() else observedAt
                if (wait.expired(rejectedAt)) settle(wait, wait.timeout(state.value))
                else abandon(decision.reason)
                disconnect()
                return false
            }
        }
        return true
    }

    suspend fun confirmResetReturn(epoch: Long, id: PhysicalEndpointId?) = runner.observe {
        val wait = session.pending ?: return@observe
        if (!wait.manual || wait.previous.epoch != epoch || !wait.transmitted || session.target != null) return@observe
        if (id == null) {
            abandon("Stopped waiting for reset")
        } else {
            if ((state.value as? HubState.AwaitingReturn)?.replug != id) return@observe
            wait.confirm(id, clock.nowMs())
            startTimer(wait)
        }
        update()
    }

    private fun awaiting(wait: PendingReturn, endpoint: AttachedEndpoint? = null, replug: PhysicalEndpointId? = null) {
        display(HubState.AwaitingReturn(wait.previous.epoch, wait.previous.unit, wait.departure, endpoint, replug))
    }

    internal fun failedWrite(connection: Connection) {
        if (session.pending?.previous === connection) {
            abandon("Write did not complete")
            session.release()
            runner.release()
            display(HubState.Error(connection.epoch))
        } else if (connection.receipt == null) {
            journal.finish()
            if (connection.guard.lastReadTarget == null) forgetRead(connection)
        }
    }

    private fun abandon(reason: String) {
        session.pending?.let { settle(it, VerificationResult.NotConfirmed(reason)) }
    }

    private fun settle(wait: PendingReturn, result: VerificationResult?) {
        session.settled(wait)
        wait.timer?.cancel()
        if (result == null) {
            // A successful reset comparison produces a change list and keeps the restore cycle.
            check(wait.reset != null)
            wait.result.cancel()
            return
        }
        if (wait.reset != null) reset.disconnected()
        ui.verdict(result, BusyKind.VERIFY, wait.plan?.slot?.index)
        try {
            journal.finish()
        } finally {
            wait.result.complete(result)
        }
    }
}
